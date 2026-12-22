"""
ClipSync - image conversion through the Windows Imaging Component (WIC).

The clipboard speaks two image formats that matter: "PNG", which browsers and screenshot tools put
there, and CF_DIB, which every image-aware Windows program reads. A received picture is offered as a
DIB, and as a PNG too when it is one or has transparency, which a program that reads a DIB may not look
for. A picture copied as a bare DIB is sent on as PNG. WIC is part of Windows and decodes PNG,
JPEG, GIF, BMP and (where the codec is installed, as on Windows 11) WebP, so it does both jobs with
nothing to ship.

COM through ctypes: each interface is a pointer to a table of function pointers, called by index.
The indices below are the method order in wincodec.h, counted after IUnknown's three methods.

Two rules carried over from how these conversions behaved before, because the receiving programs
are used to them: an image with no transparent pixel becomes a 24-bit DIB and PNG, and one with
transparency a 32-bit DIB with straight (not premultiplied) alpha, so a JPEG never grows an alpha
channel on the way through.
"""
from ctypes import wintypes as wt
import ctypes
import struct
import uuid


_ole32 = ctypes.WinDLL('ole32')
_kernel32 = ctypes.WinDLL('kernel32')

_ole32.CoInitializeEx.restype = ctypes.c_long            # S_FALSE and RPC_E_CHANGED_MODE are not errors here
_ole32.CoInitializeEx.argtypes = [ctypes.c_void_p, wt.DWORD]
_ole32.CoUninitialize.restype = None
_ole32.CoCreateInstance.restype = ctypes.HRESULT
_ole32.CoCreateInstance.argtypes = [ctypes.c_void_p, ctypes.c_void_p, wt.DWORD, ctypes.c_void_p, ctypes.c_void_p]
_ole32.CreateStreamOnHGlobal.restype = ctypes.HRESULT
_ole32.CreateStreamOnHGlobal.argtypes = [ctypes.c_void_p, wt.BOOL, ctypes.c_void_p]
_ole32.GetHGlobalFromStream.restype = ctypes.HRESULT
_ole32.GetHGlobalFromStream.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
_kernel32.GlobalLock.restype = ctypes.c_void_p
_kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
_kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]


class _GUID(ctypes.Structure):
    _fields_ = [('data', ctypes.c_ubyte * 16)]


def _guid(text: str) -> _GUID:
    return _GUID.from_buffer_copy(uuid.UUID(text).bytes_le)


_CLSID_FACTORY = _guid('cacaf262-9370-4615-a13b-9f5539da4c0a')      # CLSID_WICImagingFactory
_IID_FACTORY = _guid('ec5ec8a9-c395-4314-9c77-54d7a935ff70')        # IID_IWICImagingFactory
_CONTAINER_PNG = _guid('1b7cfaf4-713f-473c-bbcd-6137425faeaf')      # GUID_ContainerFormatPng
_FORMAT_BGRA = _guid('6fddc324-4e03-4bfe-b185-3d77768dc90f')        # GUID_WICPixelFormat32bppBGRA
_FORMAT_BGR = _guid('6fddc324-4e03-4bfe-b185-3d77768dc90c')         # GUID_WICPixelFormat24bppBGR

# A larger picture is not decoded for the clipboard. At this size it takes about two seconds and half a
# gigabyte, for a picture that most often is pasted as a file or not at all.
_MOST_PIXELS = 40_000_000

_COINIT_MULTITHREADED = 0
_CLSCTX_INPROC_SERVER = 1
_DECODE_ON_DEMAND = 0                       # WICDecodeMetadataCacheOnDemand
_ENCODER_NO_CACHE = 2                       # WICBitmapEncoderNoCache
_FLIP_VERTICAL = 0x10                       # WICBitmapTransformFlipVertical
_CACHE_ON_LOAD = 2                          # WICBitmapCacheOnLoad
_SEEK_END = 2

# Method indices, after QueryInterface, AddRef and Release.
_RELEASE = 2
_FACTORY_CREATE_DECODER_FROM_STREAM = 4
_FACTORY_CREATE_ENCODER = 8
_FACTORY_CREATE_FORMAT_CONVERTER = 10
_FACTORY_CREATE_FLIP_ROTATOR = 13
_FACTORY_CREATE_BITMAP_FROM_SOURCE = 18
_FACTORY_CREATE_STREAM = 14
_STREAM_SEEK = 5                            # IStream::Seek
_WICSTREAM_INIT_FROM_MEMORY = 16
_DECODER_GET_FRAME = 13
_SOURCE_GET_SIZE = 3
_SOURCE_COPY_PIXELS = 7
_TRANSFORM_INITIALIZE = 8                   # IWICFormatConverter and IWICBitmapFlipRotator alike
_ENCODER_INITIALIZE = 3
_ENCODER_CREATE_NEW_FRAME = 10
_ENCODER_COMMIT = 11
_FRAME_INITIALIZE = 3
_FRAME_WRITE_SOURCE = 11
_FRAME_COMMIT = 12

_P = ctypes.c_void_p
_U = ctypes.c_uint


def _call(obj, index, *argtypes):
    """Method `index` of COM object `obj`, ready to call without the object argument."""
    table = ctypes.cast(obj, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p)))[0]
    fn = ctypes.WINFUNCTYPE(ctypes.HRESULT, ctypes.c_void_p, *argtypes)(table[index])
    return lambda *args: fn(obj, *args)


_release_proto = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)


class _Session:
    """
    COM for the length of one conversion, and every interface it creates released at the end.

    Initialised here rather than once per process because the conversions run on several threads, the
    one that reads the clipboard and those that write a picture to it. A thread that already has COM in
    the other threading model answers RPC_E_CHANGED_MODE, which is fine: WIC works in either, and only a
    successful initialisation is balanced by CoUninitialize.
    """

    def __enter__(self):
        self._uninit = _ole32.CoInitializeEx(None, _COINIT_MULTITHREADED) >= 0
        self._held = []
        self._buffers = []
        try:
            self.factory = self.make(lambda out: _ole32.CoCreateInstance(
                ctypes.byref(_CLSID_FACTORY), None, _CLSCTX_INPROC_SERVER, ctypes.byref(_IID_FACTORY), out))
        except BaseException:
            self.__exit__(None, None, None)
            raise
        return self

    def __exit__(self, *_):
        for obj in reversed(self._held):
            if obj.value:
                table = ctypes.cast(obj, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p)))[0]
                _release_proto(table[_RELEASE])(obj)
        self._held.clear()
        if self._uninit:
            _ole32.CoUninitialize()

    def make(self, create) -> ctypes.c_void_p:
        """An interface pointer filled in by `create(out)`, released with the session."""
        obj = ctypes.c_void_p()
        self._held.append(obj)
        create(ctypes.byref(obj))
        return obj

    def decode(self, data: bytes, most: int = None):
        """
        The first frame of an encoded image, decoded once into memory. OSError when it has more than `most`
        pixels.

        Every conversion reads from that copy rather than from the decoder, because a decoder is not
        obliged to give the same pixels twice: the WebP one returns the right pixels on the first
        read of a frame and garbage on the next, and each conversion here reads the image twice.
        """
        buf = ctypes.create_string_buffer(data, len(data))
        self._buffers.append(buf)           # the stream reads from it until the session ends
        stream = self.make(_call(self.factory, _FACTORY_CREATE_STREAM, _P))
        _call(stream, _WICSTREAM_INIT_FROM_MEMORY, _P, wt.DWORD)(buf, len(data))
        create = _call(self.factory, _FACTORY_CREATE_DECODER_FROM_STREAM, _P, _P, ctypes.c_int, _P)
        decoder = self.make(lambda out: create(
            stream, None, _DECODE_ON_DEMAND, out))
        frame = self.make(lambda out: _call(decoder, _DECODER_GET_FRAME, _U, _P)(0, out))
        w, h = self.size(frame)
        if most is not None and w * h > most:
            raise OSError(f'{w} x {h} pixels, more than is decoded for the clipboard')
        return self.make(lambda out: _call(self.factory, _FACTORY_CREATE_BITMAP_FROM_SOURCE, _P, ctypes.c_int, _P)(
            frame, _CACHE_ON_LOAD, out))

    def convert(self, source, pixel_format: _GUID):
        conv = self.make(_call(self.factory, _FACTORY_CREATE_FORMAT_CONVERTER, _P))
        _call(conv, _TRANSFORM_INITIALIZE, _P, _P, ctypes.c_int, _P, ctypes.c_double, ctypes.c_int)(
            source, ctypes.byref(pixel_format), 0, None, 0.0, 0)
        return conv

    def flipped(self, source):
        flip = self.make(_call(self.factory, _FACTORY_CREATE_FLIP_ROTATOR, _P))
        _call(flip, _TRANSFORM_INITIALIZE, _P, ctypes.c_int)(source, _FLIP_VERTICAL)
        return flip

    @staticmethod
    def size(source):
        w, h = _U(), _U()
        _call(source, _SOURCE_GET_SIZE, _P, _P)(ctypes.byref(w), ctypes.byref(h))
        return w.value, h.value

    @staticmethod
    def pixels(source, stride: int, height: int, header: bytes = b'') -> bytes:
        """The pixels of `source`, behind `header`, which is in the same buffer because a second copy of a
        large picture is not cheap."""
        buf = ctypes.create_string_buffer(len(header) + stride * height)
        buf[:len(header)] = header
        _call(source, _SOURCE_COPY_PIXELS, _P, _U, _U, _P)(
            None, stride, stride * height, ctypes.byref(buf, len(header)))
        return buf.raw

    def png(self, source) -> bytes:
        stream = self.make(lambda out: _ole32.CreateStreamOnHGlobal(None, True, out))
        encoder = self.make(lambda out: _call(self.factory, _FACTORY_CREATE_ENCODER, _P, _P, _P)(
            ctypes.byref(_CONTAINER_PNG), None, out))
        _call(encoder, _ENCODER_INITIALIZE, _P, ctypes.c_int)(stream, _ENCODER_NO_CACHE)
        frame, options = ctypes.c_void_p(), ctypes.c_void_p()
        self._held += [frame, options]
        _call(encoder, _ENCODER_CREATE_NEW_FRAME, _P, _P)(ctypes.byref(frame), ctypes.byref(options))
        _call(frame, _FRAME_INITIALIZE, _P)(options)
        _call(frame, _FRAME_WRITE_SOURCE, _P, _P)(source, None)
        _call(frame, _FRAME_COMMIT)()
        _call(encoder, _ENCODER_COMMIT)()
        size = ctypes.c_ulonglong()
        _call(stream, _STREAM_SEEK, ctypes.c_longlong, wt.DWORD, _P)(0, _SEEK_END, ctypes.byref(size))
        handle = ctypes.c_void_p()
        _ole32.GetHGlobalFromStream(stream, ctypes.byref(handle))
        p = _kernel32.GlobalLock(handle)
        try:
            return ctypes.string_at(p, size.value)
        finally:
            _kernel32.GlobalUnlock(handle)


def _is_opaque(s: _Session, frame) -> bool:
    w, h = s.size(frame)
    return s.pixels(s.convert(frame, _FORMAT_BGRA), w * 4, h)[3::4].count(255) == w * h


def _png(s: _Session, frame, opaque: bool) -> bytes:
    return s.png(s.convert(frame, _FORMAT_BGR if opaque else _FORMAT_BGRA))


def _dib(s: _Session, frame, opaque: bool) -> bytes:
    w, h = s.size(frame)
    bits = 24 if opaque else 32
    stride = (w * bits // 8 + 3) & ~3         # rows are padded to four bytes
    header = struct.pack('<IiiHHIIiiII', 40, w, h, 1, bits, 0, stride * h, 0, 0, 0, 0)
    # A DIB with a positive height stores its rows bottom-up, hence the flip.
    return s.pixels(s.flipped(s.convert(frame, _FORMAT_BGR if opaque else _FORMAT_BGRA)), stride, h, header)


def bmp_to_png(bmp: bytes) -> bytes:
    """A BMP file, such as a clipboard DIB with its file header restored, encoded as PNG."""
    with _Session() as s:
        frame = s.decode(bmp)
        return _png(s, frame, _is_opaque(s, frame))


def png_and_dib(data: bytes, is_png: bool):
    """
    (PNG or None, CF_DIB contents) for an encoded image of any format WIC reads. The PNG is `data` itself
    when it already is one, so a received PNG reaches the clipboard byte for byte, and None for another
    picture without transparency, of which the DIB says everything. OSError for one that WIC does not read
    or that is too large to decode for this.
    """
    with _Session() as s:
        frame = s.decode(data, _MOST_PIXELS)
        opaque = _is_opaque(s, frame)
        png = data if is_png else None if opaque else _png(s, frame, opaque)
        return png, _dib(s, frame, opaque)

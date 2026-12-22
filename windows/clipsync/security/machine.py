"""
ClipSync - what tells this PC from every other one.
"""
import ctypes
import functools
import logging
import platform
import struct
import uuid
import winreg

log = logging.getLogger('clipsync')

_RSMB = 0x52534D42              # 'RSMB', the raw SMBIOS table, for GetSystemFirmwareTable
_SYSTEM_INFORMATION = 1         # the SMBIOS structure that holds the UUID of the system board
_UUID_AT = 8


def _board_uuid() -> str:
    """The UUID of the system board, or "" where the firmware gives none. Read from the firmware's table
    and not from WMI, which holds the same value and takes a PowerShell, about a second, to ask."""
    read = ctypes.WinDLL('kernel32').GetSystemFirmwareTable
    size = read(_RSMB, 0, None, 0)
    if not size:
        return ''
    buf = ctypes.create_string_buffer(size)
    got = read(_RSMB, 0, buf, size)
    raw = buf.raw[:got]
    if len(raw) < 8:
        return ''
    table = raw[8:8 + struct.unpack_from('<I', raw, 4)[0]]
    at = 0
    while at + 4 <= len(table):
        kind, length = table[at], table[at + 1]
        if kind == _SYSTEM_INFORMATION and length >= _UUID_AT + 16:
            return str(uuid.UUID(bytes_le=table[at + _UUID_AT:at + _UUID_AT + 16]))
        # Each structure is followed by its strings, and those by an empty one.
        end = table.find(b'\0\0', at + length)
        if end < 0:
            break
        at = end + 2
    return ''


def _machine_guid() -> str:
    """The id Windows made when it was installed, or "" when it cannot be read."""
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r'SOFTWARE\Microsoft\Cryptography', 0,
                            winreg.KEY_READ | winreg.KEY_WOW64_64KEY) as key:
            return str(winreg.QueryValueEx(key, 'MachineGuid')[0]).strip().lower()
    except OSError:
        return ''


@functools.cache
def machine_id() -> str:
    """
    A text that is the same on every start of this PC and another on every other PC.

    Of the board and of the installation, because either alone can repeat: a disk image carries the
    installation's id to the PCs it is written to, and some boards leave the factory with one UUID for
    all. It is no secret, because every program on this PC can read both.
    """
    read = {'board': _board_uuid(), 'installation': _machine_guid()}
    ids = [i for i in read.values() if i]
    if len(ids) == 1:
        # Said, because a start on which one of them fails gives this PC another `device`.
        log.warning('identity: this PC gives no id of its %s', next(k for k, i in read.items() if not i))
    if not ids:
        # Better than nothing, which would be the same on every PC that gives neither.
        log.warning('identity: this PC gives no id of its own, so its name stands in for one')
        ids = [platform.node(), platform.processor()]
    return '|'.join(ids)

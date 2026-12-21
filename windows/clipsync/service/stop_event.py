"""
ClipSync - asking the service to leave.

The service waits on this event, says goodbye to its peers and exits; whoever wants it gone (the
settings window, install.ps1, uninstall.ps1) sets the event first and ends the process by force only
when it has not left shortly afterwards. A forced end runs no code in the service, so its peers
would learn of it from a timeout.
"""
from ctypes import wintypes as wt
import ctypes


# `Global\`, because the installer may be elevated from another account's session, and only one service
# runs on a PC, so one name is enough.
STOP_EVENT = 'Global\\ClipSyncStop'
# Full access for SYSTEM, Administrators and the account that created the event. Without a descriptor
# an event gets the default one of its creator's token, which is sure to name only that account and
# SYSTEM. That covers the same user's settings window and elevated scripts, but not an administrator
# who typed a password over a standard user's shoulder, which is how install.ps1 is meant to be run
# there. No integrity label is needed: an unlabelled object counts as medium, which is the level the
# least privileged caller, the settings window, runs at.
_STOP_EVENT_SDDL = 'D:(A;;GA;;;SY)(A;;GA;;;BA)(A;;GA;;;OW)'

_EVENT_MODIFY_STATE = 0x0002
_INFINITE = 0xFFFFFFFF


class _SecurityAttributes(ctypes.Structure):
    _fields_ = [('nLength', wt.DWORD), ('lpSecurityDescriptor', wt.LPVOID), ('bInheritHandle', wt.BOOL)]


_kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
_kernel32.CreateEventW.restype = wt.HANDLE
_kernel32.CreateEventW.argtypes = [ctypes.POINTER(_SecurityAttributes), wt.BOOL, wt.BOOL, wt.LPCWSTR]
_kernel32.OpenEventW.restype = wt.HANDLE
_kernel32.OpenEventW.argtypes = [wt.DWORD, wt.BOOL, wt.LPCWSTR]
_kernel32.SetEvent.argtypes = [wt.HANDLE]
_kernel32.ResetEvent.argtypes = [wt.HANDLE]
_kernel32.CloseHandle.argtypes = [wt.HANDLE]
_kernel32.LocalFree.argtypes = [wt.LPVOID]
_kernel32.WaitForSingleObject.restype = wt.DWORD
_kernel32.WaitForSingleObject.argtypes = [wt.HANDLE, wt.DWORD]


def create_stop_event():
    """
    Create STOP_EVENT, for the service. Returns its handle, to pass to wait_handle and to keep for the
    life of the process, because the scripts take the name being gone as the service being gone. None
    when Windows refuses, in which case the service can only be ended by force.
    """
    convert = ctypes.WinDLL('advapi32').ConvertStringSecurityDescriptorToSecurityDescriptorW
    convert.argtypes = [wt.LPCWSTR, wt.DWORD, ctypes.POINTER(wt.LPVOID), wt.LPVOID]
    descriptor = wt.LPVOID()
    if not convert(_STOP_EVENT_SDDL, 1, ctypes.byref(descriptor), None):    # 1 = SDDL_REVISION_1
        return None
    try:
        attributes = _SecurityAttributes(ctypes.sizeof(_SecurityAttributes), descriptor, False)
        handle = _kernel32.CreateEventW(ctypes.byref(attributes), True, False, STOP_EVENT)
    finally:
        _kernel32.LocalFree(descriptor)
    if handle:
        # The name can outlive the service that was asked to leave for as long as somebody else holds
        # it open, and then this is that same event, still set.
        _kernel32.ResetEvent(handle)
    return handle


def wait_handle(handle, timeout_s: float | None = None) -> bool:
    """Block until `handle`, an event or a process, is signalled. False when `timeout_s` runs out
    first (None waits for ever), and at once when `handle` is None."""
    timeout = _INFINITE if timeout_s is None else max(0, int(timeout_s * 1000))
    return bool(handle) and _kernel32.WaitForSingleObject(handle, timeout) == 0      # WAIT_OBJECT_0


def signal_stop() -> bool:
    """Ask the running service to leave. False when it cannot be asked: none is running, or it has no
    such event, or this account may not set it."""
    handle = _kernel32.OpenEventW(_EVENT_MODIFY_STATE, False, STOP_EVENT)
    if not handle:
        return False
    try:
        return bool(_kernel32.SetEvent(handle))
    finally:
        _kernel32.CloseHandle(handle)

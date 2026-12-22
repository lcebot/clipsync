"""
ClipSync - putting saved settings in use: the firewall rules when the port moves, and the service's
restart.
"""
import ctypes
from ctypes import wintypes as wt
import json
import os
import re
import subprocess
import sys
import time

from clipsync.config.paths import PACKAGED, PROGRAM_DIR, SERVICE_FLAG, STATE_PATH, install_state
from clipsync.service.stop_event import signal_stop, wait_handle


# Keeps a console window from flashing up when the caller runs without a console.
_NO_WINDOW = getattr(subprocess, 'CREATE_NO_WINDOW', 0)


def _run_quietly(args):
    """A short-lived console command, with no window and no exception on a non-zero exit."""
    return subprocess.run(args, capture_output=True, text=True, creationflags=_NO_WINDOW)


def _run_powershell(script: str, variables=None):
    """
    Run a PowerShell snippet, passing values into it through the environment.

    Nothing here interpolates a path or a number into the script text, and that is the whole reason
    this function exists. ClipSync lives wherever the user unpacked it, and a folder called `it's
    here`, or one holding a `$`, a backtick or a `"`, is pasted straight into a shell that reads all
    four of those. `$env:NAME` is the one form PowerShell does not re-parse.
    """
    env = dict(os.environ)
    env.update(variables or {})
    return subprocess.run(['powershell', '-NoProfile', '-NonInteractive', '-Command', script],
                          capture_output=True, text=True, creationflags=_NO_WINDOW, env=env)


# The rule names carry the port, exactly as install.ps1 writes them, so this renames as well as
# re-ports: a rule called "ClipSync TCP 47521" that allows 47600 is a lie the next person to read the
# firewall list has no way to catch. Exit code 2 means the rules are not there at all, the usual
# reason being that install.ps1 was never run.
#
# One call does both. -NewDisplayName and -LocalPort sit in the same parameter set (ByDisplayName) in
# Set-NetFirewallRule's published syntax, so renaming and re-porting need neither two passes nor the
# `Get-NetFirewallRule | Set-NetFirewallPortFilter` detour
# (https://learn.microsoft.com/en-us/powershell/module/netsecurity/set-netfirewallrule). The port
# filter is a separate object only for *querying*: that cmdlet's own text says a port "can be queried
# for this condition, modified by using the [filter] object, or both", and modification through
# Set-NetFirewallRule is the documented path, and the one taken here.
#
# The Get-NetFirewallRule guard above each Set is not belt-and-braces. Asking Set-NetFirewallRule for
# a DisplayName that does not exist is an error, and with $ErrorActionPreference = 'Stop' it would
# abort the loop on the first missing rule instead of reporting "none of them are there" as exit 2,
# which is the answer the caller actually turns into a sentence.
_FIREWALL_SCRIPT = (
    # 'Stop' first, because the interesting failure here, access denied since this window is not
    # elevated, is a NON-terminating PowerShell error: without this the cmdlet prints it, the
    # script carries on and exits 0, and the caller, reading the exit code, reports a firewall rule
    # moved that was not.
    '$ErrorActionPreference = \'Stop\'; '
    '$old = [int]$env:CLIPSYNC_OLD_PORT;$new = [int]$env:CLIPSYNC_NEW_PORT; '
    '$span = [int]$env:CLIPSYNC_PAIR_SPAN; $done = 0; '
    'foreach ($r in @('
    '@{ From = "ClipSync TCP $old"; To = "ClipSync TCP $new"; Port = "$new" }, '
    '@{ From = "ClipSync pairing $($old + 1)-$($old + $span)"; '
    'To = "ClipSync pairing $($new + 1)-$($new + $span)"; '
    'Port = "$($new + 1)-$($new + $span)" })) { '
    'if (-not (Get-NetFirewallRule -DisplayName $r.From -ErrorAction SilentlyContinue)) { continue } '
    'Set-NetFirewallRule -DisplayName $r.From -NewDisplayName $r.To -LocalPort $r.Port; '
    '$done++ } '
    'if ($done -eq 0) { exit 2 }'
)


def _rename_recorded_rules(old_port: int, new_port: int, span: int):
    """
    Keep install-state.json naming the rules that now exist.

    uninstall.ps1 removes rules by the names recorded here and nothing else; that precision is the
    point of the state file, so a rename it does not hear about leaves a rule behind forever.
    Best-effort: a state file that is missing or unreadable belongs to install.ps1, and this window
    is not the place to start repairing it.
    """
    renames = {'ClipSync TCP %d' % old_port: 'ClipSync TCP %d' % new_port,
               'ClipSync pairing %d-%d' % (old_port + 1, old_port + span):
               'ClipSync pairing %d-%d' % (new_port + 1, new_port + span)}
    try:
        state = install_state()
        state['rules'] = [renames.get(name, name) for name in state.get('rules') or []]
        # Whole or not at all, because the uninstaller has no other record of what to remove.
        with open(STATE_PATH + '.tmp', 'w', encoding='utf-8') as f:
            json.dump(state, f, indent=2)
        os.replace(STATE_PATH + '.tmp', STATE_PATH)
    except (OSError, ValueError, AttributeError, TypeError):
        pass


def ruled_port():
    """The port the firewall rules of this installation name, or None when none is recorded."""
    try:
        names = [str(name) for name in install_state().get('rules') or []]
    except (OSError, ValueError):
        return None
    ports = [m.group(1) for m in (re.fullmatch(r'ClipSync TCP ([0-9]+)', name) for name in names) if m]
    return int(ports[0]) if ports else None


def move_firewall(old_port: int, new_port: int) -> str:
    """
    Follow a port change in the inbound rules install.ps1 created.

    Without this the service listens on the new port and the firewall still allows the old one, which
    is the worst shape a networking bug takes: everything starts, nothing logs, and the PC is simply
    unreachable from every device that is not on the LAN already.

    :return: "" when the rules were moved, otherwise a line for the user. Changing firewall rules
             needs administrator rights and this window does not have them (the scheduled task runs
             Limited), so "access denied" is an expected answer, not a bug, and the answer to it is
             install.ps1, which elevates and rebuilds the rules from config.json.
    """
    # The span the provider searches and the span install.ps1 opened are one number, so it is taken
    # from the module that owns it rather than written down a third time. Imported here and not at
    # the top: clipsync.network.pairing loads OpenSSL through clipsync.security.aead, and a PC where
    # that fails must still be able to open this window and fix its settings.
    try:
        from clipsync.network.pairing import PAIR_PORT_SPAN
    except (ImportError, OSError):
        return 'the pairing module could not be loaded, so the rules were left alone'
    result = _run_powershell(_FIREWALL_SCRIPT, {
        'CLIPSYNC_OLD_PORT': str(old_port), 'CLIPSYNC_NEW_PORT': str(new_port),
        'CLIPSYNC_PAIR_SPAN': str(PAIR_PORT_SPAN)})
    if result.returncode == 2:
        return 'no ClipSync firewall rules were found for port %d' % old_port
    if result.returncode != 0:
        return (result.stderr or result.stdout).strip() or 'Set-NetFirewallRule failed'
    _rename_recorded_rules(old_port, new_port, PAIR_PORT_SPAN)
    return ''


_TASK_NAME = 'ClipSync'          # the scheduled task install.ps1 registers
_DETACHED = getattr(subprocess, 'DETACHED_PROCESS', 0) | getattr(subprocess, 'CREATE_NEW_PROCESS_GROUP', 0)
_LAUNCHER = os.path.join(PROGRAM_DIR, 'launcher.py')

_SYNCHRONIZE = 0x00100000
_ERROR_INVALID_PARAMETER = 87
_kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
_kernel32.OpenProcess.restype = wt.HANDLE
_kernel32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
_kernel32.CloseHandle.argtypes = [wt.HANDLE]


def _own_executable() -> str:
    """
    The full, long path of the running executable, ClipSync.exe when packaged.

    Not sys.executable, which Nuitka points at a python.exe beside the program that does not exist,
    and not sys.argv[0], which arrives in 8.3 form. Either one would match no process, so a restart
    would start the new service before the old one let go of its mutex. GetModuleFileNameW(NULL) is
    the image this process was loaded from, and realpath turns it into the long form that
    Win32_Process.ExecutablePath reports.
    """
    buf = ctypes.create_unicode_buffer(32768)
    _kernel32.GetModuleFileNameW(None, buf, len(buf))
    return os.path.realpath(buf.value)


def _task_exists() -> bool:
    return _run_quietly(['schtasks', '/Query', '/TN', _TASK_NAME]).returncode == 0


def _pythonw() -> str:
    """pythonw.exe beside whichever interpreter is running this, falling back to python.exe."""
    folder = os.path.dirname(sys.executable)
    for name in ('pythonw.exe', 'python.exe'):
        path = os.path.join(folder, name)
        if os.path.exists(path):
            return path
    return sys.executable


def _service_command() -> list:
    """
    How to start the service that belongs to THIS copy, detached so it outlives this window.

    Packaged, that is this same ClipSync.exe started with SERVICE_FLAG. From source the
    service is launcher.py under this window's own Python.
    """
    if PACKAGED:
        return [_own_executable(), SERVICE_FLAG]
    return [_pythonw(), _LAUNCHER, SERVICE_FLAG]


def _service_pids() -> list:
    """
    The pids of any service process running THIS copy, matched by full path rather than by image
    name, so a second ClipSync unpacked elsewhere on the PC is never touched.

    Packaged, the image path has to be this very ClipSync.exe; from source, the process has to be a
    Python whose command line names this copy's launcher.py. Either way the command line has to carry
    SERVICE_FLAG, which is what tells the service apart from this window, started the same way.
    Literal Contains and -eq rather than -like, because a folder name may hold [ ] ? or * which -like
    reads as a pattern; lowercased on both sides because a command line keeps whatever casing it was
    launched with, which is not necessarily this window's.
    """
    if PACKAGED:
        script = ('$exe = $env:CLIPSYNC_EXE.ToLower(); $flag = $env:CLIPSYNC_FLAG.ToLower(); '
                  'Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -and '
                  '$_.ExecutablePath.ToLower() -eq $exe -and $_.CommandLine -and '
                  '$_.CommandLine.ToLower().Contains($flag) } | ForEach-Object { $_.ProcessId }')
        variables = {'CLIPSYNC_EXE': _own_executable(), 'CLIPSYNC_FLAG': SERVICE_FLAG}
    else:
        script = ('$s = $env:CLIPSYNC_SCRIPT.ToLower(); $flag = $env:CLIPSYNC_FLAG.ToLower(); '
                  'Get-CimInstance Win32_Process -Filter "Name = \'python.exe\' OR Name = \'pythonw.exe\'" | '
                  'Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($s) -and '
                  '$_.CommandLine.ToLower().Contains($flag) } | '
                  'ForEach-Object { $_.ProcessId }')
        variables = {'CLIPSYNC_SCRIPT': _LAUNCHER, 'CLIPSYNC_FLAG': SERVICE_FLAG}
    result = _run_powershell(script, variables)
    pids = []
    for line in (result.stdout or '').splitlines():
        line = line.strip()
        if line.isdigit() and int(line) != os.getpid():
            pids.append(int(line))
    return pids


_STOP_GRACE_S = 3.0
_STOP_FORCED_S = 5.0


def _pid_free(pid: int) -> bool:
    """Whether no process has this pid: Windows names that error apart from a denied access."""
    handle = _kernel32.OpenProcess(_SYNCHRONIZE, False, pid)
    if handle:
        _kernel32.CloseHandle(handle)
        return False
    return ctypes.get_last_error() == _ERROR_INVALID_PARAMETER


def _wait_gone(processes: dict, timeout: float) -> bool:
    """
    Block until every process in `processes`, a pid to handle map, has exited, or `timeout` seconds
    have passed. A handle is None for a process this account may not open, such as another user's when
    this window runs as an administrator; whether the pid still exists is all that can be asked then.
    """
    deadline = time.monotonic() + timeout
    for pid, handle in processes.items():
        if handle:
            if not wait_handle(handle, deadline - time.monotonic()):
                return False
            continue
        while not _pid_free(pid):
            if time.monotonic() >= deadline:
                return False
            time.sleep(0.1)
    return True


def _stop_service(has_task: bool):
    """
    End the service that belongs to this copy, and return once its process has exited.

    **The wait is not tidiness, it is the restart working at all.** The service holds a named mutex for
    as long as it lives, and a new instance checks that mutex first, so one started while the old one
    is still shutting down exits at once with "another ClipSync service is already running".

    The service is asked first, so that it says goodbye to its peers. The forced end is for one that
    does not answer or does not know the event. `schtasks /End` and `taskkill` return before the
    process has exited, which is what the waits after them are for. When even that times out the
    caller starts the new instance anyway: the mutex is what stops a duplicate.
    """
    # Opened while the processes are known to be the service, because an open handle also keeps
    # Windows from giving the pid to another process, which taskkill would then hit.
    running = {pid: _kernel32.OpenProcess(_SYNCHRONIZE, False, pid) for pid in _service_pids()}
    try:
        # Asked only when this copy's service is running: the event is the same for every copy.
        gone = not running or (signal_stop() and _wait_gone(running, _STOP_GRACE_S))
        if has_task:
            # Also after the service has left on its own. Task Scheduler may still count that instance
            # as running, and it ignores a /Run that comes while it does.
            _run_quietly(['schtasks', '/End', '/TN', _TASK_NAME])
            gone = gone or _wait_gone(running, _STOP_FORCED_S)
        if not gone:
            for pid in running:
                _run_quietly(['taskkill', '/F', '/PID', str(pid)])
            _wait_gone(running, _STOP_FORCED_S)
    finally:
        for handle in running.values():
            if handle:
                _kernel32.CloseHandle(handle)


def restart_service() -> bool:
    """
    Restart the running service. True when that went through the scheduled task, False when there
    is no task and the process was restarted directly, which the caller reports differently.

    Two paths, because the service may or may not have been installed. Either way only the processes
    of this copy, found by their full path (see _service_pids), are ended by force: killing
    every ClipSync.exe or pythonw.exe on the machine to restart one of them is not acceptable.

    Takes seconds, so not for tk's thread.
    """
    has_task = _task_exists()
    _stop_service(has_task)
    if has_task:
        result = _run_quietly(['schtasks', '/Run', '/TN', _TASK_NAME])
        if result.returncode != 0:
            raise RuntimeError((result.stderr or result.stdout).strip() or 'schtasks /Run failed')
    else:
        subprocess.Popen(_service_command(), cwd=PROGRAM_DIR, creationflags=_DETACHED, close_fds=True)
    return has_task

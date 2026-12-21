"""
ClipSync - Windows settings window.

Everything config.json holds, editable without a text editor, with the same sections and the same
rules as the Android Settings page. This window is why config.json needs no comments in it. The
packaged ClipSync.exe opens it when started without arguments; from source, run it from this folder:

    python configurator.py

tkinter, so there is nothing to install: it ships with Python on Windows. Built from ttk's themed
widgets, on the 'vista' theme where it exists, so it follows the PC's own visual style. This is a
settings dialog someone comes back to, so a consistent, native look earns its keep here.

**No rule is written here.** Defaults, parsing and every check_* come from clipsync_config, which the
service imports too. A settings window that disagreed with the service about what is valid would be
worse than no settings window: it would write files the service then refuses to start on.

Apply writes the file and restarts the service. There is no hot reload: watching the file would be a
thread running forever for an event that happens twice a year, and a restart is both simpler and
honest about what it does, because the service re-reads everything, so there is no half-applied state
to reason about.
"""
import ctypes
from ctypes import wintypes as wt
import json
import os
import re
import socket
import subprocess
import sys
import threading
import time
import tkinter as tk
import tkinter.font as tkfont
from tkinter import messagebox, ttk

# The service and everything it imports live in app/, out of the way: this window is the supported
# way to change any of it, and a folder full of .py files beside a shortcut invites editing the one
# thing that must not be hand-edited.  Nothing else needs a path fix, because clipsync_config derives
# config.json and clipsync.log from its OWN location, so they moved with it.
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "app"))

import clipsync_config as cfgmod   # noqa: E402
import ui_text   # noqa: E402
from ui_text import t   # noqa: E402

TASK_NAME = "ClipSync"          # the scheduled task install.ps1 registers
PAD = 6
# The page width, in multiples of the body type size.
PAGE_EMS = 40


# ----------------------------------------------------------------------------- look and feel
def _dark_mode() -> bool:
    """Whether Windows is set to dark mode for apps, the same switch every other app follows."""
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                            r"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize") as key:
            return winreg.QueryValueEx(key, "AppsUseLightTheme")[0] == 0
    except OSError:
        return False


# Semantic colours, keyed to what the colour MEANS, so the main form and the pairing dialogs share
# one style per meaning. The light set is Material's, matching the Android app; the dark set is its
# dark counterpart, readable on Sun Valley's dark background.
_COLOURS = {
    False: {"muted": "#49454f", "error": "#b3261e", "success": "#1a5e20", "placeholder": "#79747e"},
    True: {"muted": "#cac4d0", "error": "#f2b8b5", "success": "#a5d6a7", "placeholder": "#938f99"},
}


def _apply_theme(root) -> ttk.Style:
    """
    Sun Valley (sv-ttk), the Windows 11 look for ttk, in the light or dark variant Windows is set to,
    with a dark title bar to match when dark. The typeface is the one Windows uses for the display
    language: Segoe UI, or Microsoft YaHei UI for Chinese, whose CJK glyphs Segoe UI lacks.
    """
    import sv_ttk
    dark = _dark_mode()
    sv_ttk.set_theme("dark" if dark else "light", root)
    # Sun Valley lays its colours on in a <<ThemeChanged>> handler, so they exist only once the
    # event loop has run; the canvas below reads the background from the style.
    root.update()
    family = "Microsoft YaHei UI" if ui_text.CHINESE else "Segoe UI"
    # Sun Valley sizes its fonts in pixels, which Tk does not scale, so on a 125% display its 14 px
    # body text would be drawn at 14 physical pixels, a fifth smaller than every other app's.
    scale = root.winfo_fpixels("1i") / 96
    for name in tkfont.names(root):
        if name.startswith(("SunValley", "Tk")) and name != "TkFixedFont":
            font = tkfont.nametofont(name, root)
            size = font.cget("size")
            font.configure(family=family, size=-round(-size * scale) if size < 0 else size)
    # Entries draw in TkTextFont rather than a style font; typed values match the text around them.
    tkfont.nametofont("TkTextFont", root).configure(size=tkfont.nametofont("SunValleyBodyFont", root).cget("size"))
    style = ttk.Style(root)
    colours = _COLOURS[dark]
    style.configure("Muted.TLabel", foreground=colours["muted"])
    style.configure("Error.TLabel", foreground=colours["error"])
    style.configure("Success.TLabel", foreground=colours["success"])
    style.configure("Placeholder.TLabel", foreground=colours["placeholder"])
    style.configure("Section.TLabel", font="SunValleySubtitleFont")
    # A switch with no text of its own, named by the label beside it. Without the padding the theme
    # gives a switch for its text, its right edge lines up with the entries and buttons above it.
    style.configure("Bare.Switch.TCheckbutton", padding=0)
    root.update_idletasks()
    _title_bar(root, dark)
    return style


def _title_bar(win, dark: bool):
    """Dark title bar for a dark window. DWMWA_USE_IMMERSIVE_DARK_MODE is 20 on Windows 11 and on
    Windows 10 from 20H1; an older build ignores it, which leaves the light bar it already had."""
    if not dark:
        return
    try:
        hwnd = ctypes.windll.user32.GetParent(win.winfo_id())
        value = ctypes.c_int(1)
        ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(value), ctypes.sizeof(value))
    except (AttributeError, OSError):
        pass


# subprocess flags that keep a console window from flashing up when this runs without a console
_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)
_DETACHED = getattr(subprocess, "DETACHED_PROCESS", 0) | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)

PACKAGED = cfgmod.PACKAGED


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
    ctypes.windll.kernel32.GetModuleFileNameW(None, buf, len(buf))
    return os.path.realpath(buf.value)


# ----------------------------------------------------------------------------- restarting the service
def _run(args):
    """A short-lived console command, with no window and no exception on a non-zero exit."""
    return subprocess.run(args, capture_output=True, text=True, creationflags=_NO_WINDOW)


def _powershell(script: str, variables=None):
    """
    Run a PowerShell snippet, passing values into it through the environment.

    Nothing here interpolates a path or a number into the script text, and that is the whole reason
    this function exists. ClipSync lives wherever the user unpacked it, and a folder called `it's
    here`, or one holding a `$`, a backtick or a `"`, is pasted straight into a shell that reads all
    four of those. `$env:NAME` is the one form PowerShell does not re-parse.
    """
    env = dict(os.environ)
    env.update(variables or {})
    return subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script],
                          capture_output=True, text=True, creationflags=_NO_WINDOW, env=env)


def _task_exists() -> bool:
    return _run(["schtasks", "/Query", "/TN", TASK_NAME]).returncode == 0


def _pythonw() -> str:
    """pythonw.exe beside whichever interpreter is running this, falling back to python.exe."""
    folder = os.path.dirname(sys.executable)
    for name in ("pythonw.exe", "python.exe"):
        path = os.path.join(folder, name)
        if os.path.exists(path):
            return path
    return sys.executable


def _service_command() -> list:
    """
    How to start the service that belongs to THIS copy, detached so it outlives this window.

    Nuitka defines `__compiled__` in every module it compiles, so its presence is the packaged
    build, where the service is this same ClipSync.exe started with SERVICE_FLAG. From source the
    service is clipsync.py under this window's own Python.
    """
    if PACKAGED:
        return [_own_executable(), cfgmod.SERVICE_FLAG]
    return [_pythonw(), os.path.join(cfgmod.CODE_DIR, "clipsync.py")]


def _service_pids() -> list:
    """
    The pids of any service process running THIS copy, matched by full path rather than by image
    name, so a second ClipSync unpacked elsewhere on the PC is never touched.

    Packaged, the image path has to be this very ClipSync.exe and the command line has to carry
    SERVICE_FLAG, which is what tells the service apart from this window, an exe of the same name.
    From source, the process has to be a Python whose command line names this copy's clipsync.py.
    Literal Contains and -eq rather than -like, because a folder name may hold [ ] ? or * which -like
    reads as a pattern; lowercased on both sides because a command line keeps whatever casing it was
    launched with, which is not necessarily this window's.
    """
    if PACKAGED:
        script = ("$exe = $env:CLIPSYNC_EXE.ToLower(); $flag = $env:CLIPSYNC_FLAG.ToLower(); "
                  "Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -and "
                  "$_.ExecutablePath.ToLower() -eq $exe -and $_.CommandLine -and "
                  "$_.CommandLine.ToLower().Contains($flag) } | ForEach-Object { $_.ProcessId }")
        variables = {"CLIPSYNC_EXE": _own_executable(), "CLIPSYNC_FLAG": cfgmod.SERVICE_FLAG}
    else:
        script = ("$s = $env:CLIPSYNC_SCRIPT.ToLower(); "
                  "Get-CimInstance Win32_Process -Filter \"Name = 'python.exe' OR Name = 'pythonw.exe'\" | "
                  "Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($s) } | "
                  "ForEach-Object { $_.ProcessId }")
        variables = {"CLIPSYNC_SCRIPT": os.path.join(cfgmod.CODE_DIR, "clipsync.py")}
    result = _powershell(script, variables)
    pids = []
    for line in (result.stdout or "").splitlines():
        line = line.strip()
        if line.isdigit() and int(line) != os.getpid():
            pids.append(int(line))
    return pids


def _wait_gone(timeout: float = 8.0) -> bool:
    """
    Block until the old service process has actually exited.

    **This is not tidiness, it is the restart working at all.** `schtasks /End` asks the task to
    stop and returns immediately; `Stop-Process` returns once the signal is delivered, not once the
    process is gone. The service holds a named mutex for as long as it lives, and the new instance
    checks that mutex on the first line of main(), so starting the replacement while the old one is
    still shutting down fails it immediately with "another ClipSync service is already running; this
    one is exiting", for no reason a single well-timed Apply should ever hit.

    Returns False on timeout, and the caller starts the new instance anyway: a stuck old process is
    a worse problem than a duplicate, and the mutex check is what stops the duplicate regardless.
    """
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not _service_pids():
            return True
        time.sleep(0.25)
    return not _service_pids()


def restart_service() -> bool:
    """
    Restart the running service. True when that went through the scheduled task, False when there
    is no task and the process was restarted directly, which the caller reports differently.

    Two paths, because the service may or may not have been installed. `schtasks /End` on a task
    that is not running is not an error worth reporting, so its exit code is ignored; `/Run` is the
    one that has to work. Without the task, the process is found by its full path (see
    {@link _service_pids}): killing every ClipSync.exe or pythonw.exe on the machine to restart one of
    them is not acceptable.

    Both paths wait for the old process to go before starting the new one; see {@link _wait_gone};
    without that the new instance finds the old one's mutex and exits, and Apply has to be pressed
    twice.
    """
    if _task_exists():
        _run(["schtasks", "/End", "/TN", TASK_NAME])
        _wait_gone()
        result = _run(["schtasks", "/Run", "/TN", TASK_NAME])
        if result.returncode != 0:
            raise RuntimeError((result.stderr or result.stdout).strip() or "schtasks /Run failed")
        return True

    for pid in _service_pids():
        _run(["taskkill", "/F", "/PID", str(pid)])
    _wait_gone()
    subprocess.Popen(_service_command(), cwd=cfgmod.CODE_DIR, creationflags=_DETACHED, close_fds=True)
    return False


# ----------------------------------------------------------------------------- config.json's ACL
# config.json holds the PSK in clear, and a file created under %LOCALAPPDATA% or Program Files
# inherits an ACL that lets every account on the PC read it. SYSTEM is kept because services and
# backup software expect it, and Administrators because an administrator can take ownership anyway and
# pretending otherwise only makes the file hard to repair. So are the account the service runs as,
# which cannot start without reading this, and the account running this window, which has to read
# it back. They are one account except when this window runs elevated as another administrator, so
# the service's account comes from install-state.json, where install.ps1 records it as `for_user`.
#
# It runs after every write and not only at install time, and that is a documented consequence of
# how `write_config` saves: it writes config.json.tmp *in the same directory* and calls os.replace.
# The tmp file is a NEW file, so at creation it picks up that directory's inheritable ACEs; the
# rename then carries them over untouched, because on NTFS "when you move a file or folder, the ACL
# is also moved and is not changed in any way"
# (https://learn.microsoft.com/en-us/troubleshoot/windows-client/windows-security/permissions-on-copying-moving-files).
# So the hardened descriptor does not survive an Apply, because it was never on the file that ends up
# in place, and hardening once at install time would last exactly until the first save. Necessary,
# and sufficient: the window between the rename and this call is the only moment config.json is
# readable, and it is the same window install.ps1 leaves open too.
# (This is also why it cannot live in clipsync_config.write_config: that module is imported by the
# service and is required to be free of side effects beyond the write itself.)
#
# icacls rather than Get-Acl/Set-Acl, run directly rather than through PowerShell. Three reasons,
# and the first is the one that matters here:
#
#   * This window does NOT run elevated, and Set-Acl "changes the values in the item's security
#     descriptor to match the values in the AclObject parameter", the whole descriptor Get-Acl
#     returned, owner included. Writing an owner is a privileged operation that this process has no
#     business attempting and no need for. icacls "displays or modifies discretionary access control
#     lists (DACLs)" and nothing else, and changing a DACL needs only WRITE_DAC, which the file's
#     owner, this user who created it, always has.
#     (https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.security/set-acl ,
#      https://learn.microsoft.com/en-us/windows-server/administration/windows-commands/icacls)
#   * No PowerShell means no `-Command` string to build, which is the hazard _powershell() exists to
#     work around. subprocess passes argv, so a path holding a quote, a `$` or a backtick is a path.
#   * SIDs, not 'NT AUTHORITY\SYSTEM' and 'BUILTIN\Administrators'. Those are English names that have
#     to be looked up; S-1-5-18 (SYSTEM) and S-1-5-32-544 (Administrators) are the same on every
#     installation in every language. icacls documents the form: "SIDs may be in either numerical or
#     friendly name form. If you use a numerical form, affix the wildcard character * to the
#     beginning of the SID."
#
# /inheritancelevel:r is "disables inheritance and removes only inherited ACEs"; /grant:r replaces
# any explicit ACE for that principal instead of adding to it. Together they are the whole of what
# a Get-Acl / SetAccessRuleProtection / RemoveAccessRule / AddAccessRule sequence would do.
_SID_SYSTEM = "*S-1-5-18"
_SID_ADMINISTRATORS = "*S-1-5-32-544"


def _current_account() -> str:
    """This user as DOMAIN\\user, which is what icacls wants and what the SID lookup will resolve.

    %USERDOMAIN% is the computer name on a workgroup PC and the domain on a joined one, the same
    two cases WindowsIdentity.Name covers, which is the form install.ps1 passes as -ForUser. The
    fallback to a bare %USERNAME% is for the case where the variable is missing: icacls resolves an
    unqualified name against the local machine, which is right far more often than it is wrong.
    """
    user = os.environ.get("USERNAME", "")
    domain = os.environ.get("USERDOMAIN") or os.environ.get("COMPUTERNAME")
    return "{}\\{}".format(domain, user) if domain and user else user


def _install_state() -> dict:
    """
    install-state.json as install.ps1 and this window keep it.

    utf-8-sig, not utf-8, and this is a necessity rather than a precaution. install.ps1 writes this
    file with `Set-Content -Encoding UTF8`, and in Windows PowerShell 5.1, the PowerShell that ships
    with Windows and the one a double-clicked .ps1 gets, "any Unicode encoding, except UTF7, always
    creates a BOM"; `utf8NoBOM` does not exist before PowerShell 6
    (https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_character_encoding).
    So the first character is U+FEFF, which plain utf-8 would hand to json.load as a syntax error.
    utf-8-sig reads the file with or without the mark; writes stay plain utf-8, which both
    PowerShell scripts read back happily.

    :raises OSError: when the file is missing or unreadable
    :raises ValueError: when it does not hold a JSON object
    """
    with open(cfgmod.STATE_PATH, "r", encoding="utf-8-sig") as f:
        state = json.load(f)
    if not isinstance(state, dict):
        raise ValueError("install-state.json does not hold an object")
    return state


def protect_config() -> str:
    """
    Lock config.json down to SYSTEM, Administrators, this user and the user the service runs as.

    :return: "" when it worked, otherwise the reason. Never raises and never fails an Apply: a
             readable config.json is a working config.json, and refusing to save settings because
             an ACL could not be tightened would trade a real problem for a theoretical one. The
             caller says so in the status line instead.
    """
    if not os.path.exists(cfgmod.CONFIG_PATH):
        return "config.json is not there"
    me = _current_account()
    if not me:
        return "cannot tell which account this is"
    accounts = [me]
    try:
        owner = str(_install_state().get("for_user") or "")
    except (OSError, ValueError):
        owner = ""                  # not installed by install.ps1: the service runs as this user
    if owner and owner.lower() != me.lower():
        accounts.append(owner)
    def grant(names):
        args = ["icacls", cfgmod.CONFIG_PATH, "/inheritancelevel:r",
                "/grant:r", _SID_SYSTEM + ":(F)", "/grant:r", _SID_ADMINISTRATORS + ":(F)"]
        for account in names:
            args += ["/grant:r", account + ":(F)"]
        return _run(args)
    result = grant(accounts)
    if result.returncode != 0:
        # icacls writes its failures to stderr and still prints a summary on stdout, so both are
        # worth looking at before giving up on a message.
        reason = (result.stderr or result.stdout).strip() or "icacls failed"
        # A recorded account that has since been renamed or removed fails the whole call, which
        # would leave the file readable by everyone; this account alone still locks it down.
        if len(accounts) > 1:
            grant([me])
        return reason
    return ""


# ----------------------------------------------------------------------------- firewall, when the port moves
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
    # moved that was not. (The ACL path needs no equivalent line because it does not go through
    # PowerShell at all; see protect_config.)
    "$ErrorActionPreference = 'Stop'; "
    "$old = [int]$env:CLIPSYNC_OLD_PORT;$new = [int]$env:CLIPSYNC_NEW_PORT; "
    "$span = [int]$env:CLIPSYNC_PAIR_SPAN; $done = 0; "
    "foreach ($r in @("
    "@{ From = \"ClipSync TCP $old\"; To = \"ClipSync TCP $new\"; Port = \"$new\" }, "
    "@{ From = \"ClipSync pairing $($old + 1)-$($old + $span)\"; "
    "To = \"ClipSync pairing $($new + 1)-$($new + $span)\"; "
    "Port = \"$($new + 1)-$($new + $span)\" })) { "
    "if (-not (Get-NetFirewallRule -DisplayName $r.From -ErrorAction SilentlyContinue)) { continue } "
    "Set-NetFirewallRule -DisplayName $r.From -NewDisplayName $r.To -LocalPort $r.Port; "
    "$done++ } "
    "if ($done -eq 0) { exit 2 }"
)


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
    # the top: clipsync_pair loads OpenSSL through clipsync_aead, and a PC where that fails must still
    # be able to open this window and fix its settings.
    try:
        from clipsync_pair import PAIR_PORT_SPAN
    except (ImportError, OSError):
        return "the pairing module could not be loaded, so the rules were left alone"
    result = _powershell(_FIREWALL_SCRIPT, {
        "CLIPSYNC_OLD_PORT": str(old_port), "CLIPSYNC_NEW_PORT": str(new_port),
        "CLIPSYNC_PAIR_SPAN": str(PAIR_PORT_SPAN)})
    if result.returncode == 2:
        return "no ClipSync firewall rules were found for port %d" % old_port
    if result.returncode != 0:
        return (result.stderr or result.stdout).strip() or "Set-NetFirewallRule failed"
    _rename_recorded_rules(old_port, new_port, PAIR_PORT_SPAN)
    return ""


def _rename_recorded_rules(old_port: int, new_port: int, span: int):
    """
    Keep install-state.json naming the rules that now exist.

    uninstall.ps1 removes rules by the names recorded here and nothing else; that precision is the
    point of the state file, so a rename it does not hear about leaves a rule behind forever.
    Best-effort: a state file that is missing or unreadable belongs to install.ps1, and this window
    is not the place to start repairing it.
    """
    renames = {"ClipSync TCP %d" % old_port: "ClipSync TCP %d" % new_port,
               "ClipSync pairing %d-%d" % (old_port + 1, old_port + span):
                   "ClipSync pairing %d-%d" % (new_port + 1, new_port + span)}
    try:
        state = _install_state()
        state["rules"] = [renames.get(name, name) for name in state.get("rules") or []]
        with open(cfgmod.STATE_PATH, "w", encoding="utf-8") as f:
            json.dump(state, f, indent=2)
    except (OSError, ValueError, AttributeError, TypeError):
        pass


# ----------------------------------------------------------------------------- small widgets
class Rows:
    """
    One section's settings, laid out the way the Windows Settings app reads: each row has its name,
    with one line of small print under it, on the left, and its control on the right. Every name then
    starts on one edge and every control ends on the other, whatever the length of the text; an entry
    too long for the right side gets the full width on the line below its name.

    A thin rule separates rows, so a row's small print is plainly its own and not the next row's.
    Text wraps to the room the row has left beside its control, which changes with the window, so
    the wrap width is worked out again whenever the rows are resized.
    """

    def __init__(self, parent, row):
        self.frame = ttk.Frame(parent)
        self.frame.grid(row=row, column=0, sticky="ew")
        self.frame.columnconfigure(0, weight=1)
        self.row = 0
        self.texts = []         # (grid row, labels) for the left side of each row
        self.controls = {}      # grid row: the control beside those labels
        self.spans = []         # labels as wide as the rows
        self.frame.bind("<Configure>", self._wrap)

    def _wrap(self, event):
        for row, labels in self.texts:
            control = self.controls.get(row)
            room = event.width - (control.winfo_reqwidth() + PAD * 4 if control else 0)
            for label in labels:
                label.configure(wraplength=max(room, 1))
        for label in self.spans:
            label.configure(wraplength=max(event.width, 1))

    def next(self, rows=1) -> int:
        self.rule = None
        if self.row:
            self.rule = ttk.Separator(self.frame)
            self.rule.grid(row=self.row, column=0, columnspan=2, sticky="ew")
            self.row += 1
        row = self.row
        self.row += rows
        return row

    def text(self, row, title, help=None, below=False):
        """The left side of a row: its name, and a note line that holds the help text or a problem.
        `below` says the row continues on the next grid line, which then owns the bottom padding."""
        box = ttk.Frame(self.frame)
        box.grid(row=row, column=0, sticky="w", pady=(PAD * 2, PAD if below else PAD * 2))
        name = ttk.Label(box, text=title, justify="left")
        name.pack(anchor="w")
        note = ttk.Label(box, text="", style="Muted.TLabel", justify="left")
        self.texts.append((row, (name, note)))
        if help:
            note.configure(text=help)
            note.pack(anchor="w")
        return name, note

    def control(self, row, widget):
        # In the same cell as the text rather than a column of its own: a shared column would be as
        # wide as the widest control on the page, and every row's text would wrap short of it. The
        # wrap width keeps the text clear of this row's own control instead.
        widget.grid(row=row, column=0, columnspan=2, sticky="e")
        self.controls[row] = widget
        return widget

    def span(self, label):
        self.spans.append(label)
        return label

    def wide(self, row, widget, pady=(0, PAD * 2)):
        widget.grid(row=row, column=0, columnspan=2, sticky="ew", pady=pady)
        return widget


class Field:
    """
    A setting typed into an entry. The note under its name is the problem when there is one and the
    help text otherwise, as on the Android page, so a field never shows two lines of small print.

    Numbers get a short entry at the control edge, right-aligned as numbers are; text gets the full
    width below the name. `placeholder` is greyed text at the end of an empty entry, for the fields
    where empty is itself a value (no limit, forever, no delay). `extras` builds controls that sit at
    the control edge of a full-width field's name row.
    """

    def __init__(self, rows, title, *, help=None, placeholder=None, numeric=False,
                 secret=False, extras=None):
        self.var = tk.StringVar()
        self.help = help
        row = rows.next(1 if numeric else 2)
        self.label, self.note = rows.text(row, title, help, below=not numeric)
        self.entry = ttk.Entry(rows.frame, textvariable=self.var, show="•" if secret else "",
                               width=12 if numeric else 20, justify="right" if numeric else "left")
        if numeric:
            rows.control(row, self.entry)
        else:
            rows.wide(row + 1, self.entry)
            if extras is not None:
                rows.control(row, extras(rows.frame))
        self.placeholder = None
        if placeholder:
            # Inside the entry, at its end, and only while it is empty. A click on the greyed text
            # lands in the entry rather than on a label that would swallow it.
            self.placeholder = ttk.Label(self.entry, text=placeholder, style="Placeholder.TLabel",
                                         background=_entry_background(self.entry))
            self.placeholder.bind("<Button-1>", lambda _e: self.entry.focus_set())
            self.var.trace_add("write", lambda *_: self._placeholder())
        self.show(None)

    def _placeholder(self):
        if self.var.get():
            self.placeholder.place_forget()
        else:
            self.placeholder.place(relx=1.0, rely=0.5, x=-10, anchor="e")

    def show(self, problem) -> bool:
        text = problem or self.help
        self.note.configure(text=text or "", style="Error.TLabel" if problem else "Muted.TLabel")
        if text:
            self.note.pack(anchor="w")
        else:
            self.note.pack_forget()
        return problem is None

    def get(self) -> str:
        return self.var.get().strip()

    def set(self, value):
        self.var.set("" if value is None else str(value))
        if self.placeholder is not None:
            self._placeholder()


def _entry_background(entry) -> str:
    """
    The colour inside an entry, for text laid over it. Sun Valley draws its entries from images, so
    the style has no field colour to look up; these are the two colours its images are filled with.
    """
    dark = ttk.Style(entry).theme_use().endswith("dark")
    return "#292929" if dark else "#fdfdfd"


class AddressRow:
    """One address, with its own remove button and its own error line, because the list is edited one
    entry at a time and an error belongs to the entry that caused it."""

    def __init__(self, parent, value, on_change, on_remove):
        self.frame = ttk.Frame(parent)
        self.var = tk.StringVar(value=value)
        self.var.trace_add("write", lambda *_: on_change())
        self.entry = ttk.Entry(self.frame, textvariable=self.var)
        self.entry.grid(row=0, column=0, sticky="ew")
        self.button = ttk.Button(self.frame, text=t("peer_remove"), command=lambda: on_remove(self))
        self.button.grid(row=0, column=1, padx=(PAD, 0))
        self.error = ttk.Label(self.frame, text="", style="Error.TLabel", justify="left")
        self.frame.bind("<Configure>", lambda e: self.error.configure(wraplength=max(e.width, 1)))
        self.error.grid(row=1, column=0, columnspan=2, sticky="w")
        self.error.grid_remove()
        self.frame.columnconfigure(0, weight=1)

    def show(self, problem) -> bool:
        self.error.configure(text=problem or "")
        (self.error.grid if problem else self.error.grid_remove)()
        return problem is None

    def get(self) -> str:
        return self.var.get().strip()

    def destroy(self):
        self.frame.destroy()


class AddressList:
    """
    A list of addresses with add, per-row remove and per-row errors: the peer list and the
    own-addresses list, which are the same widget used twice.

    They accept exactly the same things and must not drift into accepting different ones, which is
    why the differences are parameters. `keeps_one` is the one that shapes the widget: the peer list
    always keeps a row, because that row is where "enter an address" has to be said while Direct
    connection is on; the own list may be emptied completely, the same as on Android.
    """

    def __init__(self, parent, *, keeps_one: bool, on_change, button_parent=None):
        self.keeps_one = keeps_one
        self.on_change = on_change
        self.rows = []
        self.box = ttk.Frame(parent)
        self.box.columnconfigure(0, weight=1)
        self.add_button = ttk.Button(button_parent or parent, text=t("peer_add"),
                                     command=lambda: self.add("", True))
        self.enabled = True

    def add(self, value="", focus=False):
        row = AddressRow(self.box, value, self.on_change, self.remove)
        row.frame.grid(row=len(self.rows), column=0, sticky="ew", pady=(0, PAD))
        self.rows.append(row)
        if focus:
            row.entry.focus_set()
        self._refresh()
        self.on_change()

    def remove(self, row):
        if self.keeps_one and len(self.rows) <= 1:      # the button is disabled, but be certain
            return
        row.destroy()
        self.rows.remove(row)
        self._regrid()
        self._refresh()
        self.on_change()

    def set_values(self, values):
        for row in list(self.rows):
            row.destroy()
        self.rows.clear()
        values = list(values)
        for value in values or ([""] if self.keeps_one else []):
            self.add(value)
        self._refresh()

    def values(self):
        """Blank rows dropped: a blank is either an error the user is looking at or a lone row
        standing in for an empty list, and neither belongs in the file."""
        return [v for v in (row.get() for row in self.rows) if v]

    def set_enabled(self, enabled: bool):
        self.enabled = enabled
        if not enabled:
            # Blank rows go when the list goes out of use, keeping one. Filled ones stay: preserving
            # them is the entire point of having a switch rather than deleting the list.
            for row in list(self.rows):
                if not row.get() and len(self.rows) > 1:
                    row.destroy()
                    self.rows.remove(row)
            self._regrid()
        self._refresh()

    def validate(self, *, own=frozenset(), empty_message=None) -> bool:
        """
        Per row, with a repeat reported on the second one; the first is not wrong, and marking both
        would leave no clue which to change.

        `own` is this device's declared addresses; an entry matching one is refused here rather than
        dialled. `empty_message` is what a blank row says when the list may not be empty.
        """
        if not self.enabled:
            for row in self.rows:
                row.show(None)
            return True
        ok = True
        seen = []
        for row in self.rows:
            value = row.get()
            if not value:
                problem = empty_message
            else:
                problem = _problem(cfgmod.check_peer(value))
                normal = cfgmod.normalise_peer(value)
                if problem is None and normal in seen:
                    problem = t("peer_duplicate")
                elif problem is None and normal in own:
                    problem = t("peer_is_self")
                if problem is None:
                    seen.append(normal)
            ok &= row.show(problem)
        return ok

    def _regrid(self):
        for i, row in enumerate(self.rows):
            row.frame.grid_configure(row=i)

    def _refresh(self):
        removable = len(self.rows) > 1 or not self.keeps_one
        for row in self.rows:
            row.entry.configure(state="normal" if self.enabled else "disabled")
            row.button.configure(state="normal" if self.enabled and removable else "disabled")
        self.add_button.configure(state="normal" if self.enabled else "disabled")


# ----------------------------------------------------------------------------- the window
# The fields whose empty value means "none": nothing kept forever, no size cap, no delay. The file
# stores 0 for that, which is what the service reads; the window shows it as an empty field with a
# greyed word, the same as the Android page. Any number typed has to be at least 1.
_BLANK_IS_ZERO = {"keep_hours": 8760, "keep_max_mb": 1024 * 1024, "start_delay": 3600}

# Byte counts in the file, KB or MB in the window; the same trade the app makes.
_UNITS = {"max_bytes": 1024, "max_file_bytes": 1024 * 1024, "max_file_bytes_local": 1024 * 1024}


class App:
    """Not a Frame subclass: every widget below is a child of the toplevel, and an unmapped frame in
    the middle would only be one more thing for a dialog to take as its parent."""

    def __init__(self, master, style=None):
        self.root = master
        self.style = style or ttk.Style(master)
        master.title(t("win_title"))
        self.saved = None
        # The key as the file held it when the form last matched the file; see _key_patch.
        self.loaded_psk = ""

        # The bar is packed first, before the scrollable body, so that a window shorter than the
        # form squeezes the form and not the bar. The packer hands out space in declaration order,
        # and the expanding child is the one that should absorb the loss.
        # The page is as wide as a number of lines of body text, not a share of the screen, so the
        # gap between a setting's name and its control stays one glance wide whatever the display.
        # A wider window leaves the page at that width, against the left edge.
        size = tkfont.nametofont("SunValleyBodyFont", master).cget("size")
        em = -size if size < 0 else master.winfo_fpixels("%dp" % size)
        self.page_width = int(em * PAGE_EMS)
        bar = ttk.Frame(master)
        bar.pack(fill="x", side="bottom")
        ttk.Separator(master).pack(fill="x", side="bottom")
        inner = ttk.Frame(bar)
        inner.pack(fill="x")

        outer = ttk.Frame(master)
        outer.pack(fill="both", expand=True)

        # A canvas, because the form is taller than a small laptop screen and tkinter has no
        # scrolling container of its own. Its background is the theme's, so no border of tk's own
        # grey shows around the themed body inside it.
        self.canvas = canvas = tk.Canvas(outer, highlightthickness=0,
                                         background=self.style.lookup(".", "background"))
        scroll = ttk.Scrollbar(outer, orient="vertical", command=canvas.yview)
        body = ttk.Frame(canvas, padding=(PAD * 2, PAD, PAD * 2, PAD * 2))
        body.bind("<Configure>", lambda e: canvas.configure(scrollregion=canvas.bbox("all")))
        window = canvas.create_window((0, 0), window=body, anchor="nw")
        canvas.bind("<Configure>",
                    lambda e: canvas.itemconfigure(window, width=min(e.width, self.page_width)))
        # The bar's Apply ends where the page's controls end, past neither the page nor the scrollbar.
        bar.bind("<Configure>", lambda e: inner.pack_configure(
            padx=(0, e.width - min(e.width - scroll.winfo_width(), self.page_width))))
        self.scroll = scroll
        canvas.configure(yscrollcommand=scroll.set)
        canvas.pack(side="left", fill="both", expand=True)
        scroll.pack(side="right", fill="y")
        # One line per event, not a magnitude computed from event.delta: a physical wheel reports
        # delta in multiples of 120, but Windows delivers a touchpad's two-finger scroll as the same
        # <MouseWheel> event with much smaller deltas, several times a second, and "-delta // 120"
        # floors most of those to zero. Reading only the sign and moving one unit per event scrolls
        # correctly for both, and the touchpad's own event rate is what makes it feel continuous.
        canvas.bind_all("<MouseWheel>",
                        lambda e: canvas.yview_scroll(-1 if e.delta > 0 else 1, "units"))

        # The bar shows the outcome of the last action until something changes, and from then on
        # what Android's bar shows: that there are unapplied changes, with Revert and Apply beside
        # it. Its widgets exist before _build, because the lists fire on_change as soon as they
        # have a row, and that reaches revalidate.
        self.status = ttk.Label(inner, text="")
        self.unapplied = ttk.Frame(inner)
        ttk.Label(self.unapplied, text=t("settings_unapplied")).pack(side="left")
        self.apply_button = ttk.Button(self.unapplied, text=t("action_apply"), style="Accent.TButton",
                                       command=self.apply)
        self.apply_button.pack(side="right")
        ttk.Button(self.unapplied, text=t("action_revert"), command=self.revert
                   ).pack(side="right", padx=(0, PAD))
        self.status.pack(side="left", fill="x", padx=PAD * 2, pady=PAD * 2)

        self._build(body)
        self.load()

    # ------------------------------------------------------------------ layout
    # The page is a column of sections, each a heading over its Rows. Headings, names and the status
    # bar share the left edge; every control, button and short entry ends on the right edge.
    def _section(self, body, title) -> Rows:
        top = PAD * 5 if self._row else 0
        ttk.Label(body, text=title, style="Section.TLabel").grid(
            row=self._row, column=0, sticky="w", pady=(top, PAD // 2))
        rows = Rows(body, self._row + 1)
        self._row += 2
        return rows

    def _switch(self, rows, title, variable, command, help=None):
        """A switch at the control edge, named on the left; the name toggles it too, as a label for a
        switch does in Windows."""
        row = rows.next()
        name, _ = rows.text(row, title, help)
        switch = rows.control(row, ttk.Checkbutton(rows.frame, variable=variable, command=command,
                                                   style="Bare.Switch.TCheckbutton"))
        name.bind("<Button-1>", lambda _e: switch.invoke())
        return row

    def _build(self, body):
        body.columnconfigure(0, weight=1)
        self._row = 0

        # --- Quick pair: the two ways a key moves between devices, first, as on Android.
        quick = self._section(body, t("section_quick_pair"))
        row = quick.next()
        quick.text(row, t("pair_summary"))
        buttons = ttk.Frame(quick.frame)
        ttk.Button(buttons, text=t("first_run_join_existing"), command=self.pair
                   ).pack(side="left", padx=(0, PAD))
        ttk.Button(buttons, text=t("pair_button"), style="Accent.TButton", command=self.share
                   ).pack(side="left")
        quick.control(row, buttons)

        # --- Sync service
        sync = self._section(body, t("section_sync_service"))
        self.port = Field(sync, t("setting_port"), numeric=True)
        self.psk_shown = tk.BooleanVar(value=False)

        def key_tools(parent):
            box = ttk.Frame(parent)
            ttk.Checkbutton(box, text=t("psk_show"), variable=self.psk_shown, command=self._toggle_psk
                            ).pack(side="left", padx=(0, PAD * 3))
            ttk.Button(box, text=t("psk_generate"), command=self.new_psk).pack(side="left")
            return box

        self.psk = Field(sync, t("setting_key"), secret=True, extras=key_tools)
        self.start_delay = Field(sync, t("start_delay"), help=t("start_delay_help"),
                                 placeholder=t("start_delay_none"), numeric=True)
        # A single switch is the whole of the rotation UI on both platforms, and it controls less
        # than it looks like: rotation runs regardless once a successor exists, because a key set on
        # one device can rotate while the other has this off. The flag only decides whether this
        # device *initiates* a new cycle, never whether it finishes one a peer started.
        self.psk_rotate = tk.BooleanVar(value=True)
        self._switch(sync, t("psk_rotate"), self.psk_rotate, self._rotate_toggled)

        # --- Connecting devices: the two ways to find another device, and the one problem they share.
        conn = self._section(body, t("section_connect_devices"))
        # This PC advertises and does not browse, which is enough: only one of two nodes has to do
        # the finding, and Android browses. The switch turns the whole of it on or off.
        self.discovery = tk.BooleanVar(value=True)
        self._switch(conn, t("switch_discovery"), self.discovery, self.revalidate)
        self.direct = tk.BooleanVar(value=False)
        row = self._switch(conn, t("switch_direct"), self.direct, self._direct_toggled,
                           help=t("direct_help"))
        # Everything the switch governs sits below it and folds away with it, the way the Android
        # page collapses it: the addresses to dial, then this device's own addresses. The peer list
        # is checked against the own list, which is why the two sit together.
        conn.row += 1
        peers = conn.wide(row + 1, ttk.Frame(conn.frame))
        peers.columnconfigure(0, weight=1)
        self.peer_list = AddressList(peers, keeps_one=True, on_change=self.revalidate)
        self.peer_list.box.grid(row=0, column=0, sticky="ew")
        self.peer_list.add_button.grid(row=1, column=0, sticky="e", pady=(PAD, 0))
        row = conn.next(2)
        name, _ = conn.text(row, t("section_own"), t("own_help"), below=True)
        own = conn.wide(row + 1, ttk.Frame(conn.frame))
        own.columnconfigure(0, weight=1)
        self.own_list = AddressList(own, keeps_one=False, on_change=self.revalidate)
        self.own_list.box.grid(row=0, column=0, sticky="ew")
        self.own_list.add_button.grid(row=1, column=0, sticky="e")
        self.direct_widgets = (peers, conn.rule, name.master, own)
        self.paths_error = conn.span(ttk.Label(conn.frame, text=t("paths_none"),
                                               style="Error.TLabel", justify="left"))
        self.paths_error.grid(row=conn.row, column=0, columnspan=2, sticky="w", pady=(0, PAD * 2))
        conn.row += 1
        self.paths_error.grid_remove()

        # --- Transfer limits, with declining relay requests, as on Android.
        lim = self._section(body, t("section_limits"))
        self.max_bytes = Field(lim, t("setting_text_kb"), numeric=True)
        self.max_file = Field(lim, t("setting_file_mb"), numeric=True)
        self.max_file_local = Field(lim, t("setting_file_mb_local"), numeric=True)
        # The power-saving control, and it matters on a PC too: "the LAN's relay" is whichever node
        # the priority order puts first, and a PC on mains wins that every time. Declining makes the
        # service declare `persistent: false` and refuse any request that arrives regardless.
        self.relay_opt_out = tk.BooleanVar(value=False)
        self._switch(lim, t("switch_relay_opt_out"), self.relay_opt_out, self.revalidate,
                     help=t("relay_opt_out_help"))

        # --- Receiving files
        rec = self._section(body, t("section_files"))
        self.files_dir = Field(rec, t("setting_path"), help=t("path_help"))
        self.keep_hours = Field(rec, t("setting_keep_hours"), help=t("setting_keep_hours_help"),
                                placeholder=t("keep_hours_none"), numeric=True)
        self.keep_max_mb = Field(rec, t("setting_keep_mb"), help=t("setting_keep_mb_help"),
                                 placeholder=t("keep_mb_none"), numeric=True)

        self.fields = {
            "port": self.port, "psk": self.psk,
            "max_bytes": self.max_bytes, "max_file_bytes": self.max_file,
            "max_file_bytes_local": self.max_file_local, "files_dir": self.files_dir,
            "keep_hours": self.keep_hours, "keep_max_mb": self.keep_max_mb,
            "start_delay": self.start_delay,
        }
        for field in self.fields.values():
            field.var.trace_add("write", self.revalidate)

    def _toggle_psk(self):
        self.psk.entry.configure(show="" if self.psk_shown.get() else "•")

    def _rotate_toggled(self):
        if self.psk_rotate.get():
            messagebox.showinfo(t("psk_rotate_title"), t("settings_psk_rotate_body"), parent=self.root)
        self.revalidate()

    def _direct_toggled(self):
        on = self.direct.get()
        self.peer_list.set_enabled(on)
        self.own_list.set_enabled(on)
        for widget in self.direct_widgets:
            (widget.grid if on else widget.grid_remove)()
        self.revalidate()

    # ------------------------------------------------------------------ load / collect / validate
    def load(self):
        fresh = not os.path.exists(cfgmod.CONFIG_PATH)
        try:
            raw = cfgmod.read_config()
        except (ValueError, OSError) as e:
            messagebox.showerror(t("read_failed_title"),
                                 t("read_failed_body", os.path.basename(cfgmod.CONFIG_PATH), e),
                                 parent=self.root)
            raw = dict(cfgmod.DEFAULTS)

        self.port.set(raw["port"])
        self.psk.set(raw["psk"])
        self.loaded_psk = _key_text(self.psk.get())
        self.psk_rotate.set(cfgmod.as_bool(raw.get("psk_rotate", True)))
        self.discovery.set(cfgmod.as_bool(raw["discovery"]))
        self.direct.set(cfgmod.as_bool(raw["direct"]))
        for key, unit in _UNITS.items():
            self.fields[key].set(_to_unit(raw[key], unit))
        self.files_dir.set(raw["files_dir"])
        for key in _BLANK_IS_ZERO:
            self.fields[key].set("" if str(raw[key]).strip() == "0" else raw[key])
        self.relay_opt_out.set(cfgmod.as_bool(raw.get("relay_opt_out", False)))
        self.own_list.set_values(cfgmod.as_list(raw["own_addresses"]))
        self.peer_list.set_values(cfgmod.as_list(raw["peers"]))
        # The same call the checkbox makes, so a file loaded with direct off opens with the list
        # already collapsed.
        self._direct_toggled()
        self.saved = self._form()
        self._show_status(t("no_config_yet") if fresh else "")
        self.revalidate()

    def _form(self) -> dict:
        """What is on screen, as typed, for telling an edited form from the saved one."""
        return {
            **{key: field.get() for key, field in self.fields.items()},
            "psk_rotate": bool(self.psk_rotate.get()), "discovery": bool(self.discovery.get()),
            "direct": bool(self.direct.get()), "relay_opt_out": bool(self.relay_opt_out.get()),
            "peers": tuple(self.peer_list.values()), "own_addresses": tuple(self.own_list.values()),
        }

    def collect(self) -> dict:
        """
        The values in the types config.json stores them as. Numbers that do not parse are left as the
        string the user typed rather than coerced or dropped, so that validation reports them, and a
        field cannot be fixed if Apply has already silently replaced it with 0.
        """
        d = {
            "port": _int(self.port.get()),
            "psk": self.psk.get().lower(),
            "psk_rotate": bool(self.psk_rotate.get()),
            "files_dir": self.files_dir.get(),
            "discovery": bool(self.discovery.get()),
            "direct": bool(self.direct.get()),
            "peers": self.peer_list.values(),
            "own_addresses": self.own_list.values(),
            "relay_opt_out": bool(self.relay_opt_out.get()),
        }
        for key, unit in _UNITS.items():
            d[key] = _int(_from_unit(self.fields[key].get(), unit))
        for key in _BLANK_IS_ZERO:
            d[key] = _int(self.fields[key].get() or "0")
        return d

    def _key_patch(self, psk: str) -> dict:
        """
        The key fields a write carries: nothing when `psk` is the key this form loaded, so that
        write_config's merge keeps whatever the file holds. The service rotates the key on its own
        while this window is open, and writing the loaded key back would revert the device to a key
        its peers are retiring.

        A key typed, generated or paired here that the file does not hold yet is a NEW key, so its
        clock starts now; without this, a fresh key written over an old activation time would be
        pre-retired within minutes.
        """
        psk = _key_text(psk)
        if psk == self.loaded_psk:
            return {}
        try:
            current = _key_text(cfgmod.read_config().get("psk", ""))
        except (ValueError, OSError):
            current = ""
        if psk == current:
            return {"psk": psk}
        return {"psk": psk, "psk_since": int(time.time() * 1000), "psk_next": "", "psk_old": [],
                "psk_retire": 0, "psk_agreed": 0}

    def _reload_key(self):
        """Show the key the file holds: when the field was left alone a write omitted it, and the
        file may hold a key the service rotated to since the form loaded. The key shown is the
        saved one, so it does not count as an unapplied edit."""
        try:
            self.psk.set(cfgmod.read_config().get("psk", ""))
        except (ValueError, OSError):
            return
        self.loaded_psk = _key_text(self.psk.get())
        if self.saved is not None:
            self.saved["psk"] = self.psk.get()

    def revalidate(self, *_):
        if self.saved is None:              # still building: the lists fire this as rows appear
            return True
        raw = self.collect()
        problems = cfgmod.check_all(raw, discovery=self.discovery.get(), direct=self.direct.get())
        for key, high in _BLANK_IS_ZERO.items():
            text = self.fields[key].get()
            problems[key] = None if not text else cfgmod.check_range(text, 1, high)
        # The LAN limit is at least the internet one, as on Android: a device on the LAN is never the
        # one a copy is too large for while one on the internet can take it, which is what the
        # share sheet's "Copy on LAN" choice relies on.
        internet, lan = raw.get("max_file_bytes"), raw.get("max_file_bytes_local")
        if (not problems.get("max_file_bytes") and not problems.get("max_file_bytes_local")
                and isinstance(internet, int) and isinstance(lan, int) and lan < internet):
            problems["max_file_bytes_local"] = t("problem_lan_below_internet",
                                                 "%d MB" % (internet // (1024 * 1024)))

        ok = True
        for key, field in self.fields.items():
            ok &= field.show(_problem(problems.get(key), _UNITS.get(key, 1)))

        # The own list first: the peer list is checked against it, so it has to be current.
        own = {cfgmod.normalise_peer(v) for v in self.own_list.values()}
        ok &= self.own_list.validate()
        ok &= self.peer_list.validate(
            own=own,
            empty_message=t("peer_empty_last", t("switch_direct")) if len(self.peer_list.rows) == 1
            else t("peer_empty"))

        none = not self.discovery.get() and not self.direct.get()
        (self.paths_error.grid if none else self.paths_error.grid_remove)()
        ok &= not none

        self.apply_button.configure(state="normal" if ok else "disabled")
        self._show_unapplied(self._form() != self.saved)
        return ok

    def _show_unapplied(self, dirty: bool):
        if dirty and not self.unapplied.winfo_ismapped():
            self.status.pack_forget()
            self.unapplied.pack(side="left", fill="x", expand=True, padx=PAD * 2, pady=PAD * 2)
        elif not dirty and self.unapplied.winfo_ismapped():
            self.unapplied.pack_forget()
            self.status.pack(side="left", fill="x", padx=PAD * 2, pady=PAD * 2)

    def _show_status(self, text):
        self.status.configure(text=text)

    # ------------------------------------------------------------------ actions
    def revert(self):
        self.load()

    def new_psk(self):
        """A fresh key. Asked about first when one is already there: it invalidates every other
        device at once, and a mis-click that costs re-pairing the household is not something to
        discover afterwards."""
        if cfgmod.check_psk(self.psk.get()) is None and not self._confirm(
                self.root, t("psk_replace_title"), t("settings_psk_replace_body"),
                t("psk_replace_ok"), t("pair_cancel")):
            return
        self.psk.set(os.urandom(32).hex())
        self.psk_shown.set(True)
        self._toggle_psk()

    def apply(self):
        if not self.revalidate():
            return
        values = self.collect()
        values.update(self._key_patch(values.pop("psk")))
        if self._save(values):
            self.saved = self._form()
            self.revalidate()

    def _save(self, values: dict, done_text=None) -> bool:
        """
        Write `values` over the file, move the firewall rules if the port changed, restart the
        service, and report it in the bar. `done_text` replaces the usual "saved and applied".
        False when nothing was written.
        """
        # Read before the write, because after it there is nothing left to compare against: the
        # firewall rules name the OLD port and that name is the only handle on them.
        old_port = self._saved_port()
        try:
            # write_config merges its argument over the file rather than replacing it, so the key
            # rotation state this form cannot show is preserved by the function itself.
            cfgmod.write_config(values)
        except (OSError, ValueError) as e:
            # ValueError as well as OSError: write_config reads the existing file first, so a
            # config.json that is not valid JSON stops the save rather than being silently replaced.
            messagebox.showerror(t("win_title"), t("snack_save_failed", e), parent=self.root)
            return False
        self._reload_key()
        acl = protect_config()

        new_port = values.get("port", old_port)
        if old_port is not None and isinstance(new_port, int) and new_port != old_port:
            problem = move_firewall(old_port, new_port)
            if problem:
                messagebox.showwarning(t("firewall_title"), t("firewall_body", old_port, new_port, problem),
                                       parent=self.root)
        try:
            had_task = restart_service()
        except Exception as e:                      # noqa: BLE001 - the save already succeeded
            messagebox.showwarning(t("restart_failed_title"), t("restart_failed_body", e), parent=self.root)
            self._show_status(t("restart_failed_title"))
            return True
        text = done_text or t("snack_applied" if had_task else "applied_no_task")
        # The ACL is reported in the bar and not in a dialog: it is worth a line, and not worth an OK
        # button in front of a save that worked.
        self._show_status(text + ("" if not acl else "\n" + t("acl_failed", acl)))
        return True

    def _saved_key(self) -> str:
        """The valid key the file on disk holds, or "" when it holds none."""
        try:
            psk = _key_text(cfgmod.read_config().get("psk", ""))
        except (ValueError, OSError):
            return ""
        return psk if cfgmod.check_psk(psk) is None else ""

    def _saved_port(self):
        """The port in the file on disk, or None if it cannot be read, which is not an error here:
        a first Apply has no old port, and nothing that follows from one applies."""
        try:
            value = cfgmod.read_config().get("port")
            return int(str(value).strip())
        except (ValueError, TypeError, OSError, AttributeError):
            return None

    def _busy(self, note):
        """
        Say what this window is about to block on, and get that onto the screen before it does.

        The update() is the whole point: tk repaints from its event loop, and the next thing the
        caller does is stop returning to it for several seconds. Without a flush the note would be
        drawn once the wait it describes had finished. None puts back what the bar said before.
        """
        if note is None:
            self._show_status(getattr(self, "_status_was", ""))
            self.root.config(cursor="")
            return
        self._status_was = self.status.cget("text")
        self._show_status(note)
        self.root.config(cursor="watch")
        self.root.update()

    def pair(self):
        """
        Take the key from a device that offers it, and put it to use at once, as Android does.

        Three things here block, and tkinter has one thread, so each says what it is in the bar
        before it starts: the four-second browse, the key derivation, and the wait while somebody at
        the other device decides whether to send the key, which can take ASK_TIMEOUT. A frozen
        window with no explanation is the one outcome where the user's reasonable next move is to
        kill the process mid-pairing.
        """
        if cfgmod.check_psk(self.psk.get()) is None and not self._confirm(
                self.root, t("replace_pc_key_title"), t("replace_pc_key_body"),
                t("psk_replace_ok"), t("pair_cancel")):
            return
        try:
            import clipsync_pair
        except (ImportError, OSError) as e:         # pragma: no cover - a broken install
            messagebox.showerror(t("pair_join_title"), t("pair_cannot_open", e), parent=self.root)
            return

        while True:
            self._busy(t("pair_searching"))
            try:
                found = clipsync_pair.find()
            except RuntimeError as e:
                messagebox.showerror(t("pair_join_title"), t("pair_cannot_open", e), parent=self.root)
                return
            finally:
                self._busy(None)
            if found:
                break
            if not messagebox.askretrycancel(t("pair_join_title"), t("pair_none_found"), parent=self.root):
                return

        picked = self._join_dialog(found, clipsync_pair.CODE_DIGITS)
        if picked is None:
            return
        name, addrs, salt, code = picked

        self._busy(t("pair_checking"))
        try:
            answer = clipsync_pair.join(addrs, salt, code, socket.gethostname().split(".")[0])
        except Exception as e:                      # noqa: BLE001 - every failure is the user's to read
            messagebox.showerror(t("pair_join_title"), _pair_failure(e), parent=self.root)
            return
        finally:
            self._busy(None)

        bad = cfgmod.check_psk(answer.get("psk", ""))
        if bad is not None:
            messagebox.showerror(t("pair_join_title"), _problem(bad) or bad, parent=self.root)
            return
        # Saved straight away, like Android.
        patch = {"psk": answer["psk"].strip().lower()}
        # The port comes with the key, and is taken only if it is one: a provider that sends nonsense
        # must not be able to point this PC at a port nothing is listening on.
        shared = str(answer.get("port", "")).strip()
        if shared and cfgmod.check_port(shared) is None:
            patch["port"] = int(shared)
        self._adopt_key(patch, t("pair_join_done", answer.get("device", name)))

    def _adopt_key(self, patch: dict, done_text) -> bool:
        """
        Save a key that pairing brought in or made, with discovery on and, when the key is new, a
        fresh rotation clock, and show it on the form as saved. Only the fields pairing owns are
        written: any other edit on the form stays unapplied, for the user to apply or revert.

        The key is NOT revealed: nobody needs to read it, and a key on screen is a shoulder and a
        screen recording away from being given away.
        """
        psk = patch.pop("psk")
        patch = {**patch, "discovery": True, **self._key_patch(psk)}
        if not self._save(patch, done_text):
            return False
        self.discovery.set(True)
        if "port" in patch:
            self.port.set(patch["port"])
        for key in ("discovery", "port"):       # _save's reload has set the key
            self.saved[key] = self._form()[key]
        self.revalidate()
        return True

    def _join_dialog(self, found, digits):
        """
        Which device, when more than one offers, and the code it shows, in one window as on Android.
        Returns (name, addresses, salt, code), or None if cancelled.

        The count of digits has to be exact before anything is sent: the code is the whole
        authentication, and a field that accepted one digit short would spend one of the provider's
        five attempts on a typo this can catch. The other device shows the code grouped, as
        "123 456 789", so every space is taken back out before counting; nothing downstream ever sees
        the grouping, because a key derived from the spaced string would fail as a wrong code.
        """
        win = self._dialog(t("pair_join_title"))
        out = {"value": None}
        row = 0
        box = None
        if len(found) > 1:
            ttk.Label(win, text=t("pair_pick")).grid(row=row, column=0, sticky="w", padx=PAD * 2,
                                                     pady=(PAD * 2, 0))
            # ttk has no listbox; a Treeview showing only its tree column is one, drawn in the
            # theme's own selection colour.
            box = ttk.Treeview(win, columns=(), show="tree", height=min(6, len(found)), selectmode="browse",
                               style=_flat_tree_style(win))
            box.column("#0", width=340, stretch=True)
            for i, (name, _, _) in enumerate(found):
                box.insert("", "end", iid=str(i), text=name)
            box.selection_set("0")
            box.grid(row=row + 1, column=0, sticky="ew", padx=PAD * 2, pady=(PAD, 0))
            row += 2
        prompt = ttk.Label(win, wraplength=360)
        prompt.grid(row=row, column=0, sticky="w", padx=PAD * 2, pady=(PAD * 2, 0))
        var = tk.StringVar()
        entry = ttk.Entry(win, textvariable=var, font=("Consolas", 16), width=digits + 6)
        entry.grid(row=row + 1, column=0, sticky="w", padx=PAD * 2, pady=(PAD, 0))
        hint = ttk.Label(win, text=t("pair_code_hint"), style="Muted.TLabel")
        hint.grid(row=row + 2, column=0, sticky="w", padx=PAD * 2)

        def chosen():
            return found[int(box.selection()[0])] if box is not None and box.selection() else found[0]

        def update_prompt(*_):
            prompt.configure(text=t("pair_enter_code", chosen()[0]))

        if box is not None:
            box.bind("<<TreeviewSelect>>", update_prompt)
        update_prompt()

        def ok():
            # All whitespace, not just U+0020: a code pasted from a chat message can carry a newline
            # or a non-breaking space.
            code = re.sub(r"\s+", "", var.get())
            if not re.fullmatch(r"\d{%d}" % digits, code):
                hint.configure(text=t("pair_code_length"), style="Error.TLabel")
                return
            name, addrs, salt = chosen()
            out["value"] = (name, addrs, salt, code)
            win.destroy()

        self._buttons(win, row + 3, (t("pair_cancel"), win.destroy), (t("pair_connect"), ok))
        win.bind("<Return>", lambda _e: ok())
        self._show_modal(win, entry)
        return out["value"]

    def share(self):
        """
        Offer this PC's saved key and port to devices that do not have them, as Android's "Pair new
        devices" does. They are the ones the service and every paired device run on, so an edit in
        either field that has not been applied is not what goes out. With no key anywhere yet,
        one is made and saved first.

        Each device that enters the right code is shown by name, and the key is sent only after the
        person here agrees; an unanswered question is a refusal, so a caller cannot hold the key
        hostage while nobody is at the PC.
        """
        if _key_text(self.psk.get()) == self.loaded_psk:
            # An untouched field follows a key the service rotated to since the form loaded, so it
            # shows the key that is about to be offered.
            self._reload_key()
            self.revalidate()
        psk = self._saved_key()
        if not psk:
            if _key_text(self.psk.get()):
                # A key typed here is offered once it is applied, and so running.
                messagebox.showinfo(t("pair_offer_title"), t("pair_no_key"), parent=self.root)
                return
            # The first device, as Android's "Create a new key": make a key, save it and restart the
            # service on it, then offer it like any other device would.
            psk = os.urandom(32).hex()
            if not self._adopt_key({"psk": psk}, None):
                return
        try:
            import clipsync_pair
        except (ImportError, OSError) as e:         # pragma: no cover - a broken install
            messagebox.showerror(t("pair_offer_title"), t("pair_cannot_open", e), parent=self.root)
            return

        win = self._dialog(t("pair_offer_title"))
        state = {"provider": None, "tick": None, "over": False, "dismissed": False, "given": []}
        ttk.Label(win, wraplength=400, justify="left", text=t("pair_offer_hint")).grid(
            row=0, column=0, sticky="w", padx=PAD * 2, pady=(PAD * 2, 0))
        # Big, monospaced and grouped three-and-three: it is read across a room and typed on a phone
        # in the other hand. Greyed placeholder digits until the real code exists, the same length
        # in the same font so the window does not resize, and the same digits the Android sheet
        # shows in that state.
        code_label = ttk.Label(win, text=t("pair_code_placeholder"), font=("Consolas", 28),
                               style="Placeholder.TLabel")
        code_label.grid(row=1, column=0, padx=PAD * 2, pady=(PAD * 2, 0))
        status = ttk.Label(win, text=t("pair_opening"), style="Muted.TLabel")
        status.grid(row=2, column=0, padx=PAD * 2, pady=(0, PAD))
        # One line per device, kept while the window stays open for the next one.
        given = ttk.Label(win, text="", style="Success.TLabel", justify="left")
        given.grid(row=3, column=0, sticky="w", padx=PAD * 2)

        def finish(message):
            state["over"] = True
            if state["tick"] is not None:
                win.after_cancel(state["tick"])
                state["tick"] = None
            status.config(text=message)
            code_label.config(text="")

        def close():
            state["dismissed"] = True
            if state["provider"] is not None:
                state["provider"].close()
            if state["tick"] is not None:
                win.after_cancel(state["tick"])
            win.destroy()

        self._buttons(win, 4, (t("pair_close"), close))
        win.protocol("WM_DELETE_WINDOW", close)
        self._centre(win)
        win.update()

        # Callbacks arrive on the provider's own thread; `after(0, ...)` hands them to tk, which has
        # exactly one and does not forgive being touched from another.
        def gave(device):
            state["given"].append(device)
            given.config(text="\n".join(t("pair_offer_gave", d) for d in state["given"]))

        def paired(device, _type):
            win.after(0, lambda: gave(device))

        def ask(device, kind):
            """Runs on the provider's thread; the question needs tk's, so it is posted there and
            this waits for the answer, which is a refusal if nobody gives one in time."""
            answer = {"ok": False}
            done = threading.Event()

            def prompt():
                try:
                    answer["ok"] = self._confirm(win, t("pair_ask_give_title", device),
                                                 t("pair_ask_detail", device, kind),
                                                 t("pair_ask_yes"), t("pair_ask_refuse"),
                                                 timeout=clipsync_pair.ASK_TIMEOUT)
                finally:
                    done.set()

            try:
                win.after(0, prompt)
            except tk.TclError:
                return False            # the window has been closed: there is nobody to approve
            if not done.wait(clipsync_pair.ASK_TIMEOUT + 1):
                return False
            return answer["ok"]

        # Failed attempts are not shown one by one, as the pairing rules in clipsync_proto.py say,
        # so no on_attempt is passed; `closed` says when wrong codes ended the window.
        def closed(burned):
            win.after(0, lambda: finish(
                t("pair_burned") if burned else t("pair_offer_over") if state["given"] else t("pair_expired")))

        def tick():
            left = max(0.0, state["provider"].closes_at - time.monotonic())
            # Rounded UP and scheduled to the boundary: a truncating countdown skips a second on its
            # first tick, and a flat one-second interval drifts against the real deadline.
            secs = int(left) + (1 if left % 1 else 0)
            status.config(text=t("pair_waiting_for", secs))
            if secs <= 0 or state["over"]:
                return
            state["tick"] = win.after(int((left - (secs - 1)) * 1000), tick)

        def opened(p):
            # A dialog closed while the window was opening leaves nobody to show the code to.
            if state["dismissed"]:
                p.close()
                return
            state["provider"] = p
            # format_code and not p.code: the spaces are for this label only; the channel key was
            # derived from the bare digits.
            code_label.config(text=clipsync_pair.format_code(p.code), style="TLabel")
            tick()

        def failed(e):
            if not state["dismissed"]:
                finish(t("pair_cannot_open", e))

        def post(fn) -> bool:
            try:
                win.after(0, fn)
                return True
            except (tk.TclError, RuntimeError):
                return False                # the settings window itself has gone

        # The saved port, like the saved key: the service listens on it, and the pairing range the
        # firewall opens follows it, both in install.ps1 and on every Apply that moves the port. A
        # port typed here and not applied is one nothing serves and the firewall has not opened.
        saved = self._saved_port()
        base = saved if saved is not None and cfgmod.check_port(str(saved)) is None else cfgmod.DEFAULTS["port"]
        device = socket.gethostname().split(".")[0]

        def open_window():
            # Off tk's thread: the key derivation, the port search and the mDNS name probe take about
            # a second between them, which would hold the dialog frozen on its "opening" line.
            try:
                p = clipsync_pair.Provider(psk, base, device, ask, paired, closed)
            except Exception as e:                  # noqa: BLE001 - the message is the user's to read
                post(lambda err=e: failed(err))
                return
            if not post(lambda: opened(p)):
                p.close()

        threading.Thread(target=open_window, name="clipsync-pair-open", daemon=True).start()

    # ------------------------------------------------------------------ dialogs
    def _dialog(self, title):
        win = tk.Toplevel(self.root)
        win.title(title)
        win.transient(self.root)
        win.resizable(False, False)
        win.columnconfigure(0, weight=1)
        _title_bar(win, _dark_mode())
        return win

    @staticmethod
    def _buttons(win, row, *buttons):
        """The dialog's buttons at its bottom right, the last one the accented default."""
        bar = ttk.Frame(win)
        bar.grid(row=row, column=0, sticky="e", padx=PAD * 2, pady=PAD * 2)
        for i, (text, command) in enumerate(buttons):
            last = i == len(buttons) - 1
            ttk.Button(bar, text=text, command=command, style="Accent.TButton" if last else "TButton"
                       ).pack(side="left", padx=(PAD if i else 0, 0))

    def _confirm(self, parent, title, body, yes, no, timeout=None) -> bool:
        """
        A question with the two answers named for what they do, as Android's dialogs name them,
        rather than OK and Cancel. `timeout`, in seconds, closes it unanswered, which is a no.
        """
        win = tk.Toplevel(parent)
        win.title(title)
        win.transient(parent)
        win.resizable(False, False)
        _title_bar(win, _dark_mode())
        out = {"yes": False}

        def answer(value):
            out["yes"] = value
            win.destroy()

        ttk.Label(win, text=body, wraplength=380, justify="left").grid(
            row=0, column=0, sticky="w", padx=PAD * 2, pady=(PAD * 2, 0))
        self._buttons(win, 1, (no, lambda: answer(False)), (yes, lambda: answer(True)))
        if timeout:
            win.after(int(timeout * 1000), lambda: win.winfo_exists() and win.destroy())
        self._show_modal(win, None, parent)
        return out["yes"]

    def _show_modal(self, win, focus, parent=None):
        # Placed, then made modal, then waited on, in that order: grab_set() before the window has
        # been laid out takes the pointer to wherever it currently is, which with no placement is
        # the corner of the desktop.
        self._centre(win, parent)
        win.grab_set()
        if focus is not None:
            focus.focus_set()
        self.root.wait_window(win)

    def _centre(self, win, parent=None):
        """
        Put a child window over the middle of its parent. `transient` alone does not place it, and
        Windows would put it at the top-left of the desktop. update_idletasks first, because a window
        that has not been laid out reports 1x1 and would be centred as though it were a point.
        """
        parent = parent or self.root
        win.update_idletasks()
        w, h = win.winfo_width(), win.winfo_height()
        x = parent.winfo_rootx() + (parent.winfo_width() - w) // 2
        y = parent.winfo_rooty() + (parent.winfo_height() - h) // 3   # a third: above centre reads better
        win.geometry("+%d+%d" % (max(0, x), max(0, y)))


def _flat_tree_style(widget) -> str:
    """A Treeview style for a flat list: the theme's item layout without the expand indicator, which
    Sun Valley draws on every row whether or not it has children."""
    style = ttk.Style(widget)

    def strip(layout):
        return [(name, {**opts, "children": strip(opts["children"])} if "children" in opts else opts)
                for name, opts in layout if "indicator" not in name]

    style.layout("Flat.Treeview.Item", strip(style.layout("Treeview.Item")))
    # The theme fixes its row height from the body font as the theme loads, before _apply_theme
    # scales that font for the display, so the rows are measured again here.
    font = tkfont.nametofont("SunValleyBodyFont", widget)
    style.configure("Flat.Treeview", rowheight=font.metrics("linespace") + PAD * 2)
    return "Flat.Treeview"


def _key_text(psk) -> str:
    """A key as it is compared and stored: hex is case-blind, and the field strips its edges."""
    return str(psk or "").strip().lower()


def _pair_failure(error) -> str:
    """clipsync_pair's failures in the words the Android app uses for the same outcomes."""
    text = str(error)
    if text.startswith("wrong code"):
        return t("pair_wrong_code")
    if text.startswith("could not reach"):
        return t("pair_unreachable")
    return t("pair_cannot_open", text)


# clipsync_config's checks speak the service's log language. These turn each into the sentence the
# Android app shows for the same problem; anything not listed passes through unchanged.
_PROBLEMS = [
    (r"required", lambda m, u: t("problem_required")),
    (r"must be a whole number", lambda m, u: t("problem_whole_number")),
    (r"must be between (\d+) and (\d+)\b.*",
     lambda m, u: t("problem_range", int(m.group(1)) // u, int(m.group(2)) // u)),
    (r"must be 64 hex characters \((\d+) given\)",
     lambda m, u: t("problem_psk_length", m.group(1)) if m.group(1) != "64" else t("problem_psk_hex")),
    (r"just the host or address, without http://", lambda m, u: t("problem_scheme")),
    (r"an interface name means nothing on another device", lambda m, u: t("problem_interface")),
    (r"the port has its own field", lambda m, u: t("problem_port_in_address")),
    (r"too long for a host name", lambda m, u: t("problem_host_too_long")),
    (r"not a valid host name", lambda m, u: t("problem_bad_host")),
    (r"cannot contain (.+)", lambda m, u: t("problem_path_chars", m.group(1))),
    (r"not a valid path", lambda m, u: t("problem_path_invalid")),
]


def _problem(problem, unit: int = 1):
    """`problem` from clipsync_config in the window's words, with a byte range re-expressed in the
    unit its field is typed in, since a byte count under a box labelled MB names numbers the user
    cannot see."""
    if problem is None:
        return None
    for pattern, render in _PROBLEMS:
        match = re.fullmatch(pattern, problem)
        if match:
            return render(match, unit)
    return problem


def _int(value):
    """A whole number where one parses, otherwise the text untouched; see collect()."""
    try:
        return int(str(value).strip())
    except ValueError:
        return str(value).strip()


def _to_unit(value: str, unit: int) -> str:
    """
    Bytes from the file into KB or MB for display, and back again losslessly.

    A byte count that is not a whole number of units is shown as a fraction rather than as the raw
    byte count. Showing the raw bytes would be a trap: the box is labelled KB, `_from_unit`
    multiplies whatever is in it, and `max_bytes = 2000` would come back as 2048000, a silent
    thousand-fold rewrite, still inside the valid range, on an Apply the user thought changed
    nothing else. repr() of the quotient round-trips exactly through float.
    """
    try:
        n = int(str(value).strip())
    except ValueError:
        return str(value)
    return str(n // unit) if n % unit == 0 else repr(n / unit)


def _from_unit(value: str, unit: int) -> str:
    """Back to bytes. Anything unparseable is passed through untouched so that check_range is the
    one that reports it."""
    s = str(value).strip()
    try:
        return str(int(round(float(s) * unit)))
    except ValueError:
        return s


def _place(root, page_width, scrollbar):
    """
    Size the window to fit the page beside its scrollbar, and centre it in the work area of the monitor the
    pointer is on, which is the screen the user just double-clicked on. Left to itself, Windows
    puts a new window wherever its cascade happens to be.
    """
    scale = root.winfo_fpixels("1i") / 96
    area = wt.RECT(0, 0, root.winfo_screenwidth(), root.winfo_screenheight())
    try:
        user32 = ctypes.windll.user32
        point = wt.POINT()
        user32.GetCursorPos(ctypes.byref(point))
        user32.MonitorFromPoint.restype = ctypes.c_void_p
        monitor = user32.MonitorFromPoint(point, 2)                 # MONITOR_DEFAULTTONEAREST

        class MONITORINFO(ctypes.Structure):
            _fields_ = [("cbSize", wt.DWORD), ("rcMonitor", wt.RECT), ("rcWork", wt.RECT),
                        ("dwFlags", wt.DWORD)]

        info = MONITORINFO(cbSize=ctypes.sizeof(MONITORINFO))
        if user32.GetMonitorInfoW(ctypes.c_void_p(monitor), ctypes.byref(info)):
            area = info.rcWork
    except (AttributeError, OSError):
        pass
    width, height = area.right - area.left, area.bottom - area.top
    # Tall enough for most of the form, and never taller than the screen once the title bar and
    # the taskbar are accounted for.
    root.update_idletasks()
    w = min(page_width + scrollbar, width)
    h = min(int(760 * scale), int(height * 0.9))
    root.minsize(min(int(page_width * 0.7) + scrollbar, w), min(int(420 * scale), h))
    root.geometry("%dx%d+%d+%d" % (w, h, area.left + (width - w) // 2, area.top + (height - h) // 2))


def main():
    # DPI-aware, so text is drawn at the display's resolution rather than stretched from 96 DPI and
    # blurred; Tk then reports the real pixels per inch, which the scaling and _place both use.
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(1)              # PROCESS_SYSTEM_DPI_AWARE
    except (AttributeError, OSError):
        pass
    root = tk.Tk()
    # Hidden until placed, so it never flashes up at the default position first.
    root.withdraw()
    try:
        root.tk.call("tk", "scaling", root.winfo_fpixels("1i") / 72.0)
    except tk.TclError:
        pass
    # default= puts the icon on every window created after this one too, so each dialog and the
    # pairing window carry it. Beside this file both from source and in the package, where
    # build.py copies it into app/.
    try:
        root.iconbitmap(default=os.path.join(os.path.dirname(os.path.realpath(__file__)), "clipsync.ico"))
    except tk.TclError:
        pass
    style = _apply_theme(root)
    app = App(root, style)
    _place(root, app.page_width, app.scroll.winfo_reqwidth())
    root.deiconify()
    root.mainloop()


if __name__ == "__main__":
    main()

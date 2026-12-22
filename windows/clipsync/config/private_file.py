"""
ClipSync - files that hold a secret, or that two processes write: taking turns at one, and writing it
so that nobody else on the PC can read it.
"""
import contextlib
import msvcrt
import os
import subprocess
import time

from clipsync.config.paths import install_state


# How long a writer waits for the other process to finish its own write, which takes a fraction of a
# second.
_LOCK_TIMEOUT_S = 5.0


@contextlib.contextmanager
def exclusive(path: str):
    """
    Hold the lock on `path`, so that the settings window and the service take turns at reading,
    merging and replacing it. Without that, an Apply during a rotation could write back the schedule
    as it was before the rotation.

    The lock is on a file beside it, because every write puts a new file in the place of `path`. That
    file stays: deleting it would let one process lock the deleted file and another its successor.
    Windows releases the lock of a process that dies.

    :raises TimeoutError: when the other process keeps the lock for _LOCK_TIMEOUT_S
    """
    deadline = time.monotonic() + _LOCK_TIMEOUT_S
    fd = os.open(path + '.lock', os.O_RDWR | os.O_CREAT)
    try:
        while True:
            try:
                msvcrt.locking(fd, msvcrt.LK_NBLCK, 1)
                break
            except OSError:
                if time.monotonic() >= deadline:
                    raise TimeoutError('{} is in use by another process'.format(os.path.basename(path)))
                time.sleep(0.02)
        try:
            yield
        finally:
            msvcrt.locking(fd, msvcrt.LK_UNLCK, 1)
    finally:
        os.close(fd)


def retry_denied(action, *args, **kwargs):
    """
    Call a file operation, trying again for a moment while Windows denies it. A file that is open
    cannot be replaced, and one that is being replaced cannot be opened, so the settings window and
    the service each get in the way of the other for an instant, as does whoever reads a file that has
    just arrived in the way of its renaming.
    """
    deadline = time.monotonic() + 1.0
    while True:
        try:
            return action(*args, **kwargs)
        except PermissionError:
            if time.monotonic() >= deadline:
                raise
            time.sleep(0.02)


# config.json holds the PSK in clear and identity.seed what this PC's private key comes from, and a file
# created under %LOCALAPPDATA% or Program Files inherits an ACL that lets every account on the PC
# read it. SYSTEM is kept because services and backup software expect it, and Administrators because
# an administrator can take ownership anyway and pretending otherwise only makes the file hard to
# repair. The other accounts are the one the service runs as, which cannot start without reading these
# files, and the one writing them, which has to read them back. The two are one account except when the
# settings window runs elevated as another administrator, so the service's account comes from
# install-state.json, where install.ps1 records it as `for_user`.
#
# icacls rather than Get-Acl/Set-Acl, run directly rather than through PowerShell. Three reasons,
# and the first is the one that matters here:
#
#   * Neither the settings window nor the service runs elevated, and Set-Acl "changes the values in
#     the item's security descriptor to match the values in the AclObject parameter", the whole
#     descriptor Get-Acl returned, owner included. Writing an owner is a privileged operation that
#     these processes have no business attempting and no need for. icacls "displays or modifies
#     discretionary access control lists (DACLs)" and nothing else, and changing a DACL needs only
#     WRITE_DAC, which the file's owner, the user who created it, always has.
#     (https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.security/set-acl ,
#      https://learn.microsoft.com/en-us/windows-server/administration/windows-commands/icacls)
#   * No PowerShell means no `-Command` string to build. subprocess passes argv, so a path holding a
#     quote, a `$` or a backtick is a path.
#   * SIDs, not 'NT AUTHORITY\SYSTEM' and 'BUILTIN\Administrators'. Those are English names that have
#     to be looked up; S-1-5-18 (SYSTEM) and S-1-5-32-544 (Administrators) are the same on every
#     installation in every language. icacls documents the form: "SIDs may be in either numerical or
#     friendly name form. If you use a numerical form, affix the wildcard character * to the
#     beginning of the SID."
#
# /inheritancelevel:r is "disables inheritance and removes only inherited ACEs"; /grant:r replaces
# any explicit ACE for that principal instead of adding to it. Together they are the whole of what
# a Get-Acl / SetAccessRuleProtection / RemoveAccessRule / AddAccessRule sequence would do.
_SID_SYSTEM = '*S-1-5-18'
_SID_ADMINISTRATORS = '*S-1-5-32-544'


def _current_account() -> str:
    """This user as DOMAIN\\user, which is what icacls wants and what the SID lookup will resolve.

    %USERDOMAIN% is the computer name on a workgroup PC and the domain on a joined one, the same
    two cases WindowsIdentity.Name covers, which is the form install.ps1 passes as -ForUser. The
    fallback to a bare %USERNAME% is for the case where the variable is missing: icacls resolves an
    unqualified name against the local machine, which is right far more often than it is wrong.
    """
    user = os.environ.get('USERNAME', '')
    domain = os.environ.get('USERDOMAIN') or os.environ.get('COMPUTERNAME')
    return '{}\\{}'.format(domain, user) if domain and user else user


def _lock_down(path: str, accounts) -> str:
    """
    Let only SYSTEM, Administrators and `accounts` open `path`.

    :return: "" when it worked, otherwise icacls's reason. Never raises.
    """
    args = ['icacls', path, '/inheritancelevel:r',
            '/grant:r', _SID_SYSTEM + ':(F)', '/grant:r', _SID_ADMINISTRATORS + ':(F)']
    for account in accounts:
        args += ['/grant:r', account + ':(F)']
    try:
        result = subprocess.run(args, capture_output=True, text=True,
                                creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    except OSError as e:
        return str(e)
    if result.returncode == 0:
        return ''
    # icacls writes its failures to stderr and still prints a summary on stdout, so both are worth
    # looking at before giving up on a message.
    return (result.stderr or result.stdout).strip() or 'icacls failed'


def _protect(path: str) -> str:
    """Lock `path` down to SYSTEM, Administrators, this account and the one the service runs as.
    Returns what _lock_down does."""
    me = _current_account()
    if not me:
        return 'cannot tell which account this is'
    accounts = [me]
    try:
        owner = str(install_state().get('for_user') or '')
    except (OSError, ValueError):
        owner = ''                  # not installed by install.ps1: the service runs as this account
    if owner and owner.lower() != me.lower():
        accounts.append(owner)
    problem = _lock_down(path, accounts)
    if problem and len(accounts) > 1:
        # A recorded account that has since been renamed or removed fails the whole call, which would
        # leave the file readable by everyone; this account alone still locks it down.
        _lock_down(path, [me])
    return problem


def write_private(path: str, text: str, replace: bool = True) -> str:
    """
    Write a file that only SYSTEM, Administrators, this account and the service's account can open.

    Written to a temporary file in the same directory and moved into place, so a crash halfway
    through leaves the old file rather than half of the new one. The temporary file carries this
    process's id, so two processes never share one.

    The protection goes on while the temporary file is still empty, so the contents never sit under
    the folder's inherited ACL, and it has to go on with every write: each one makes a new file, which
    starts out with the folder's inheritable entries, and the move into place keeps them, because on
    NTFS "when you move a file or folder, the ACL is also moved and is not changed in any way"
    (https://learn.microsoft.com/en-us/troubleshoot/windows-client/windows-security/
    permissions-on-copying-moving-files).

    :param replace: False to leave a file that is already there alone and raise FileExistsError
    :return: "" when the file is locked down, otherwise the reason it is not. The write goes ahead
             either way: a readable file is a working file, and refusing to save a key because an ACL
             could not be tightened would trade a real problem for a theoretical one.
    """
    tmp = '{}.{}.tmp'.format(path, os.getpid())
    try:
        with open(tmp, 'w', encoding='utf-8') as f:
            problem = _protect(tmp)
            f.write(text)
            # On the disk before it takes the old file's place, or a power cut in the next moments leaves
            # an empty file under that name: the move can be written down before the contents are.
            f.flush()
            os.fsync(f.fileno())
        retry_denied(os.replace if replace else os.rename, tmp, path)
    except BaseException:
        with contextlib.suppress(OSError):
            os.remove(tmp)
        raise
    return problem

# Installs ClipSync: firewall rules, and a logon-time scheduled task running
# `app\ClipSync.exe --service` (no window). It lives at the top of the packaged build, which carries
# its own Python, so nothing else has to be installed first.
#
# Run it however you like: double-click, plain PowerShell, or elevated PowerShell. It needs
# administrator rights and asks for them itself; being unelevated is not a failure, it is just the
# state before the prompt.
#
# Everything it changes is recorded in install-state.json so uninstall.ps1 can revert exactly that
# and nothing else.

# An empty param() is not decoration: without it -Verbose, -ErrorAction and the rest of the common
# parameters are not accepted, and a double-clicked script that is later called from another one has
# no way to be made quiet or loud. [CmdletBinding()] is what turns them on.
[CmdletBinding()]
param(
    # The account ClipSync is installed FOR: the one the logon trigger waits for and the one allowed
    # to read the key file. Defaults to whoever started this, and is passed explicitly to the
    # elevated copy below, because that copy may not be the same person. On a standard user's PC,
    # UAC elevation runs as a DIFFERENT account, so $env:USERNAME inside it names the administrator
    # who typed the password, and a task triggered by that account's logon never fires.
    [string] $ForUser = [Security.Principal.WindowsIdentity]::GetCurrent().Name,
    # Set by the unelevated copy when it starts this one elevated. That copy opens the settings
    # window itself once this one has installed, so the window runs as $ForUser and unelevated.
    [switch] $Relaunched
)

# Stop on the first error rather than carrying on with a half-install. Every step below is
# idempotent, so the answer to a failure is to fix it and run this again, which is only useful if
# the run stops where it broke instead of continuing past it.
$ErrorActionPreference = 'Stop'

$here  = $PSScriptRoot
$app   = Join-Path $here 'app'
$exe   = Join-Path $app 'ClipSync.exe'
# The files the program writes for itself, the same folder clipsync.config.paths.DATA_DIR names.
$data  = Join-Path $here 'data'
$stateFile = Join-Path $data 'install-state.json'

# Every path here is taken literally, because a folder name may hold [ ], which PowerShell reads as a
# pattern. Start-Process has no way to say that of its working directory, so this does not use it.
function Open-Settings {
    $start = New-Object Diagnostics.ProcessStartInfo $exe
    $start.WorkingDirectory = $app
    [void] [Diagnostics.Process]::Start($start)
}

# --- elevation -------------------------------------------------------------------------------
# Asking is the first thing, before any work: the alternative, doing what can be done unelevated
# and failing at the first firewall call, leaves a half-install behind and tells the user to start
# again in a different kind of window, which is a thing a script can simply do for them.
#
# -NoExit on the child, because the elevated window is a NEW window: without it everything this
# prints scrolls past and vanishes at the moment the user most wants to read it.
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$isAdmin = ([Security.Principal.WindowsPrincipal]$identity).IsInRole(
    [Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Write-Host "ClipSync needs administrator rights to add firewall rules and a scheduled task."
    $wasInstalled = Test-Path -LiteralPath $stateFile
    try {
        $elevated = Start-Process -FilePath (Get-Process -Id $PID).Path -Verb RunAs -PassThru -ArgumentList @(
            '-NoExit', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "`"$PSCommandPath`"",
            '-ForUser', "`"$ForUser`"", '-Relaunched')
    } catch {
        # The user said no. THAT is the failure, not the lack of rights a moment ago.
        Write-Host ""
        Write-Host "Cancelled: without administrator rights the firewall rules and the scheduled" -ForegroundColor Red
        Write-Host "task cannot be created, so nothing was installed." -ForegroundColor Red
        exit 1
    }
    # The first-run settings window is opened from here and not by the elevated copy, because that
    # copy may be another account: an administrator's password typed over a standard user's
    # shoulder. A window running as that administrator would write config.json for the wrong
    # account. The record is the last thing the elevated copy writes, so its appearing means the
    # install finished; the elevated window stays open for reading (-NoExit), which is why this
    # watches for the file and does not only wait for the process, and an elevated copy that exits
    # without writing it failed.
    if (-not $wasInstalled) {
        while (-not (Test-Path -LiteralPath $stateFile)) {
            if ($elevated.WaitForExit(500)) { break }
        }
        if (Test-Path -LiteralPath $stateFile) {
            Write-Host "Opening the settings window so you can set a key..."
            Open-Settings
        }
    }
    exit 0
}

# for_user is the account the service runs as, kept for clipsync.config.private_file.write_private:
# every write of config.json sets the file's ACL again, and when the settings window runs as someone
# else it still has to let this account read the file.
$state = @{ rules = @(); task = $null; for_user = $ForUser }

# Read now rather than at the end, because the firewall section has to know which rules an earlier
# run created in order to clean up the ones that named a different port. $null when there is no file
# yet, and every use of it tolerates that.
#
# -Encoding UTF8 on every read below, config.json included. Windows PowerShell 5.1, the one a
# double-clicked .ps1 runs under, "defaults to Windows-1252 encoding when there's no BOM", and
# config.json is written by Python with no BOM and may hold a files_dir or a device name that is not
# ASCII.
# (https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_character_encoding)
$old = if (Test-Path -LiteralPath $stateFile) { Get-Content -LiteralPath $stateFile -Raw -Encoding UTF8 | ConvertFrom-Json } else { $null }
$firstInstall = ($null -eq $old)

if (-not (Test-Path -LiteralPath $exe)) {
    throw "app\ClipSync.exe not found. Run this from the folder that contains app\ and ClipSync.exe."
}
. (Join-Path $app 'stop-service.ps1')
New-Item -ItemType Directory -Force -Path $data | Out-Null

# --- firewall --------------------------------------------------------------------------------
# IPv6 temporary (privacy) addresses are deliberately left as they are: a dynamic DNS client
# registers the temporary address on purpose. When it rotates and the record lags, the phone reaches
# the PC over mDNS on the LAN instead, and the server keeps advertising regardless.
$port = 47521
$conf = Join-Path $data 'config.json'
if (Test-Path -LiteralPath $conf) {
    try {
        $p = (Get-Content -LiteralPath $conf -Raw -Encoding UTF8 | ConvertFrom-Json).port
        if ($p) { $port = [int]$p }
    } catch {
        Write-Host "config.json is not valid JSON; opening the default port $port"
    }
}
# The pairing range, and it has to match clipsync.config.checks.PAIR_PORT_SPAN: the provider
# searches these ports and nothing else, precisely so that a port it finds free is a port that is
# open. A wider search would find one the firewall has never heard of, bind it, advertise it, and then
# be unreachable in a way that looks like a pairing bug.
$pairFrom = $port + 1
$pairTo   = $port + 8
# One profile per rule, and the differences are deliberate.
#
#   * The service port is the only one that is meant to be reachable from the internet: a
#     direct connection by address, as README's pairing section describes, comes in through it, and a
#     rule scoped to Private would close that from the inside on every coffee-shop Wi-Fi. Any.
#   * The pairing range carries a window guarded by nine digits and a two-minute clock, and it is
#     only ever used with both devices in the same room. On a public network Any means every other
#     guest can reach it. Private,Domain.
#   * mDNS is link-local by definition: a 5353 rule active on a public profile advertises this PC's
#     name and addresses to a network of strangers and gains nothing at all. Private,Domain.
foreach ($rule in @(
    @{ Name = "ClipSync TCP $port";                 Proto = 'TCP'; Port = "$port";             Profile = 'Any' },
    @{ Name = "ClipSync pairing $pairFrom-$pairTo"; Proto = 'TCP'; Port = "$pairFrom-$pairTo"; Profile = 'Private,Domain' },
    @{ Name = "ClipSync mDNS";                      Proto = 'UDP'; Port = '5353';              Profile = 'Private,Domain' }
)) {
    if (-not (Get-NetFirewallRule -DisplayName $rule.Name -ErrorAction SilentlyContinue)) {
        New-NetFirewallRule -DisplayName $rule.Name -Direction Inbound -Action Allow `
            -Protocol $rule.Proto -LocalPort $rule.Port -Profile $rule.Profile | Out-Null
        Write-Host "firewall: allowed inbound $($rule.Proto) $($rule.Port) on $($rule.Profile)"
    } else {
        # An existing rule is brought up to the profile and port this version wants. Re-running the
        # installer is how a user fixes a firewall, and a rule left at whatever an older version
        # created is one that looks right in the list and is not.
        Set-NetFirewallRule -DisplayName $rule.Name -Protocol $rule.Proto `
            -LocalPort $rule.Port -Profile $rule.Profile | Out-Null
    }
    $state.rules += $rule.Name
}

# Rules an earlier install made for a DIFFERENT port. The port is part of the rule name, so a port
# changed in the settings window leaves the old rule behind, allowing a port nothing listens on,
# forever, with a ClipSync name on it. Recorded names that are not in the set above are the ones
# this installation created and has stopped wanting, which is exactly the set that is safe to remove.
foreach ($name in @($old.rules)) {
    if ($name -and ($name -notin $state.rules) -and
        (Get-NetFirewallRule -DisplayName $name -ErrorAction SilentlyContinue)) {
        Remove-NetFirewallRule -DisplayName $name
        Write-Host "firewall: removed $name (it named an older port)"
    }
}

# --- the key files -----------------------------------------------------------------------------
# config.json holds the PSK in clear text and identity.seed what its private key comes from, and a
# file under a folder the user unzipped inherits whatever that folder allows, which on a machine with
# several accounts is usually "everyone can read". Inheritance is broken and three principals kept:
# SYSTEM, Administrators (who can take ownership regardless, so excluding them only makes the file
# hard to repair) and the user the service runs as, who has to read them to start. identity.seed is
# there only once the service or a pairing has needed it. Whichever writes one of the two locks it down
# as well (clipsync.config.private_file.write_private); it is done here for a reinstall under another
# account.
#
# icacls, not Get-Acl/Set-Acl, and the reasons are documented rather than stylistic:
#
#   * Set-Acl "changes the values in the item's security descriptor to match the values in the
#     AclObject parameter": the WHOLE descriptor Get-Acl handed over, owner included, not just the
#     DACL. That is a write nobody here needs and the one that fails when the caller does not own
#     the file. icacls "displays or modifies discretionary access control lists (DACLs)", full stop,
#     and changing a DACL needs only WRITE_DAC, which an owner always has.
#     (https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.security/set-acl ,
#      https://learn.microsoft.com/en-us/windows-server/administration/windows-commands/icacls)
#   * The principals are given as SIDs. 'NT AUTHORITY\SYSTEM' and 'BUILTIN\Administrators' are
#     English strings that have to be resolved by name; the SIDs are the same everywhere. icacls
#     documents the form: "SIDs may be in either numerical or friendly name form. If you use a
#     numerical form, affix the wildcard character * to the beginning of the SID."
#     S-1-5-18 is SYSTEM, S-1-5-32-544 is the local Administrators group.
#   * /inheritancelevel:r is the documented spelling of "disables inheritance and removes only
#     inherited ACEs"; /grant:r replaces rather than adds to any explicit ACE already there. The two
#     together do the whole of what a four-line Get-Acl sequence would.
foreach ($key in @($conf, (Join-Path $data 'identity.seed'))) {
    if (-not (Test-Path -LiteralPath $key)) { continue }
    $leaf = Split-Path $key -Leaf
    # $LASTEXITCODE, not $ErrorActionPreference: a native command's failure is not a PowerShell
    # error in Windows PowerShell 5.1, so 'Stop' would sail straight past it. The output is let
    # through to the console rather than captured, because when this does fail the icacls message
    # is the only thing that says why. No `2>&1`: in PowerShell 7 that turns the native stderr into
    # error records, which 'Stop' then throws on, losing the exit code this line is reading.
    & icacls $key /inheritancelevel:r /grant:r '*S-1-5-18:(F)' '*S-1-5-32-544:(F)' "${ForUser}:(F)"
    if ($LASTEXITCODE -ne 0) { throw "could not lock down $leaf (icacls exit $LASTEXITCODE)" }
    Write-Host "${leaf}: readable only by you, Administrators and SYSTEM"
}

# --- scheduled task --------------------------------------------------------------------------
$taskName = "ClipSync"
# --service is clipsync.config.paths.SERVICE_FLAG: the same executable opens the settings window
# without it.
$action   = New-ScheduledTaskAction -Execute $exe -Argument '--service' -WorkingDirectory $app
# $ForUser is DOMAIN\user, and WindowsIdentity.Name "gets the user's Windows logon name", documented
# as being "in the form DOMAIN\USERNAME"
# (https://learn.microsoft.com/en-us/dotnet/api/system.security.principal.windowsidentity.name), and
# on a workgroup machine the domain part is the computer name, which is exactly what Task Scheduler
# wants. A bare $env:USERNAME would be wrong twice over: Task Scheduler resolves an
# unqualified name against whatever it takes to be the default authority, and inside an elevated
# copy that name may be an administrator who is not the user at all. Either way the trigger waits
# for a logon that never happens, and the only symptom is that ClipSync does not start.
$trigger  = New-ScheduledTaskTrigger -AtLogOn -User $ForUser
# Priority 5 is the normal one. The default of 7 stands for BELOW_NORMAL_PRIORITY_CLASS
# (https://learn.microsoft.com/en-us/windows/win32/taskschd/tasksettings-priority), where a busy PC keeps the
# service from answering its peers in time, and they take the link for dead.
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -Priority 5 `
                -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1)
# A principal object rather than Register-ScheduledTask's -User/-RunLevel, because it is the only
# way to state the logon type, and the logon type is the difference between this working and not.
#
# `Register-ScheduledTask -User X` with no -Password leaves the choice to Task Scheduler, and the
# choice it may make is S4U: "use an existing interactive token to run a task ... no password is
# stored by the system and there is no access to either the network or encrypted files". That is the
# wrong context for a clipboard: this process opens the clipboard, registers a message-only window
# and listens on a socket, all of which belong to the user's interactive session.
# Interactive == TASK_LOGON_INTERACTIVE_TOKEN: "User must already be logged on. The task will be run
# only in an existing interactive session."
# (https://learn.microsoft.com/en-us/windows/win32/taskschd/principal-logontype). Paired with an
# at-logon trigger, "must already be logged on" is not a restriction at all, since it is the trigger's
# own precondition, and it needs no password, so an administrator can register it for someone else.
#
# RunLevel Limited: the least-privileged token. Nothing here wants elevation, and a clipboard
# listener running as an administrator is a clipboard listener that can be asked to write anywhere.
$principal = New-ScheduledTaskPrincipal -UserId $ForUser -LogonType Interactive -RunLevel Limited

# Whatever started the one that runs, because the settings window starts it directly while there is no task,
# and a service the task did not start is not started again by it either.
Stop-ClipSyncService -TaskName $taskName
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger -Settings $settings `
    -Principal $principal -Force | Out-Null
$state.task = $taskName
Start-ScheduledTask -TaskName $taskName

# --- record ------------------------------------------------------------------------------------
# Rules are NOT merged with an earlier record, and that is what makes the pruning above safe:
# $state.rules is the set that exists right now, because anything recorded before and not in it has
# just been removed. Merging would keep naming rules that are gone, and uninstall.ps1 trusts this list.
# WriteAllText rather than Set-Content -Encoding UTF8, which in Windows PowerShell 5.1 puts a byte order
# mark in front, and ClipSync reads UTF-8 without one.
[IO.File]::WriteAllText($stateFile, ($state | ConvertTo-Json))
Write-Host ""
Write-Host "ClipSync is installed and running. Changes are recorded in install-state.json."

# --- first run -----------------------------------------------------------------------------------
# Only the first time. There is nothing useful to say to someone re-running the installer, and a
# window that opens itself on every run is a window that gets closed without being read. When an
# unelevated copy started this one, that copy opens it instead, as the user.
if ($firstInstall -and -not $Relaunched) {
    Write-Host "Opening the settings window so you can set a key..."
    Open-Settings
}

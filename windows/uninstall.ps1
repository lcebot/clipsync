# Reverts exactly what install.ps1 did, as recorded in install-state.json: the scheduled task and
# the firewall rules it created, plus any app\ClipSync.exe from this folder still running.
#
# Config, identity seed, trust list and log are left alone, and so is the folder itself: deleting it
# is all that is left to do.
#
# Run it however you like; it asks for administrator rights itself.

# See install.ps1: an empty param() with [CmdletBinding()] is what makes the common parameters
# (-Verbose, -ErrorAction, ...) work on a script that is otherwise double-clicked.
[CmdletBinding()]
param()

# Stop at the first failure. Unlike the installer there is nothing to roll back here, but there is
# something worse to avoid: deleting install-state.json at the end of a run that did not actually
# remove what the file records, which would leave rules that nothing then knows about.
$ErrorActionPreference = 'Stop'

# --- elevation (see install.ps1 for why this is first) -----------------------------------------
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$isAdmin = ([Security.Principal.WindowsPrincipal]$identity).IsInRole(
    [Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Write-Host "ClipSync needs administrator rights to remove its firewall rules and scheduled task."
    try {
        Start-Process -FilePath (Get-Process -Id $PID).Path -Verb RunAs -ArgumentList @(
            '-NoExit', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "`"$PSCommandPath`"")
    } catch {
        Write-Host ""
        Write-Host "Cancelled: nothing was removed." -ForegroundColor Red
        exit 1
    }
    exit 0
}

$here      = $PSScriptRoot
$data      = Join-Path $here 'data'
$stateFile = Join-Path $data 'install-state.json'

if (-not (Test-Path $stateFile)) {
    # No record, so the names install.ps1 uses are reconstructed instead, from config.json, which
    # is where the port in two of the three names came from in the first place.
    #
    # Named exactly, never 'ClipSync *'. That wildcard would be this script's one unbounded action:
    # a rule somebody else created called "ClipSync Remote Desktop", or one an earlier ClipSync made
    # for a port this folder has nothing to do with, would match it and be deleted without being
    # shown.
    # A fallback path is the wrong place to be generous, because it runs precisely when there is no
    # record of what this installation owns.
    $port = 47521
    $conf = Join-Path $data 'config.json'
    if (Test-Path $conf) {
        try {
            $p = (Get-Content $conf -Raw -Encoding UTF8 | ConvertFrom-Json).port
            if ($p) { $port = [int]$p }
        } catch {
            Write-Host "config.json is not valid JSON; assuming the default port $port"
        }
    }
    $names = @("ClipSync TCP $port", "ClipSync pairing $($port + 1)-$($port + 8)", "ClipSync mDNS")
    Write-Host "install-state.json not found - install.ps1 was not run from this folder."
    Write-Host "Falling back to: task 'ClipSync' + the rules it would have made: $($names -join ', ')."
    $state = @{ rules = $names; task = 'ClipSync' }
} else {
    # -Encoding UTF8 for the reason install.ps1 spells out: Windows PowerShell 5.1 falls back to
    # Windows-1252 for a file with no BOM, and this one may have been rewritten by the settings window,
    # which writes plain UTF-8.
    $state = Get-Content $stateFile -Raw -Encoding UTF8 | ConvertFrom-Json
}

# --- the running program ------------------------------------------------------------------------
# Any app\ClipSync.exe from this folder, whether the task started it or somebody did by hand. Scoped to
# this folder by the full image path, so a second copy of ClipSync elsewhere on the PC is not touched.
# -eq rather than -like, because a folder name may hold characters ([ ] ? *) that -like would read as
# a pattern; lowercased on both sides because Windows paths are case-insensitive and the two need not
# agree on casing.
$exe = (Join-Path $here 'app\ClipSync.exe').ToLower()
function Get-OwnProcess {
    Get-CimInstance Win32_Process |
        Where-Object { $_.ExecutablePath -and $_.ExecutablePath.ToLower() -eq $exe }
}
$task = if ($state.task) { Get-ScheduledTask -TaskName $state.task -ErrorAction SilentlyContinue }

# The service is stopped before its task goes, so that it can say goodbye to its peers. --service is
# clipsync.config.paths.SERVICE_FLAG. With app\ already deleted by hand there is no service to stop.
$stopper = Join-Path $here 'app\stop-service.ps1'
$service = Get-OwnProcess | Where-Object { "$($_.CommandLine)".Contains('--service') }
if ((Test-Path $stopper) -and ($service -or ($task -and $task.State -eq 'Running'))) {
    . $stopper
    Stop-ClipSyncService -TaskName 'ClipSync'
}
if ($task) {
    Unregister-ScheduledTask -TaskName $state.task -Confirm:$false
    Write-Host "task: removed $($state.task)"
}

# What is still there goes by force: a service that did not leave, and the settings window, which is
# the same executable and would only restart a service this script has just removed. Asked for again
# after the stop, because Windows may have given the id of a process that left to another program.
foreach ($p in @(Get-OwnProcess)) {
    Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
    Write-Host "process: killed $($p.Name) pid $($p.ProcessId)"
}

# --- firewall rules ----------------------------------------------------------------------------
# One path: recorded or reconstructed, the names are exact either way.
$rules = @($state.rules) | Where-Object { $_ } |
         ForEach-Object { Get-NetFirewallRule -DisplayName $_ -ErrorAction SilentlyContinue }
foreach ($r in $rules) {
    Remove-NetFirewallRule -DisplayName $r.DisplayName
    Write-Host "firewall: removed $($r.DisplayName)"
}

if (Test-Path $stateFile) { Remove-Item $stateFile }
Write-Host ""
Write-Host "ClipSync uninstalled."

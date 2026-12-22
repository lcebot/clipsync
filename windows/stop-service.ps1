# Ends the running ClipSync service for install.ps1 and uninstall.ps1, which dot-source this file. It
# sits in app\ because it is not a script to run by itself. The settings window has the same steps in
# clipsync/ui/apply.py.

$stopEvent = 'Global\ClipSyncStop'
$serviceExe = Join-Path $PSScriptRoot 'ClipSync.exe'

function Stop-ClipSyncService {
    [CmdletBinding()]
    param([Parameter(Mandatory)] [string] $TaskName)

    # The service is asked first, because a forced end gives it no chance to say goodbye to its peers.
    # The event is clipsync.service.stop_event.STOP_EVENT. The service is the only one that keeps it
    # open, so the name is gone once the process has exited. A service without the event is ended by
    # force at once.
    $stop = $null
    try {
        if ([Threading.EventWaitHandle]::TryOpenExisting($stopEvent, [ref] $stop)) {
            [void] $stop.Set()
            $stop.Dispose()
            Wait-ClipSyncServiceGone -Seconds 3
        }
    } catch [UnauthorizedAccessException] {
        # Created by a service this account may not signal, so it can only be ended by force.
        Write-Verbose "The stop event cannot be opened: $_"
    }

    $task = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
    if ($task -and $task.State -eq 'Running') {
        Stop-ScheduledTask -TaskName $TaskName
        # It returns before the process has exited, and a service started until then finds this one
        # still there and exits.
        Wait-ClipSyncServiceGone -Seconds 5
    }

    # One of this copy that did not leave, which may be one the task knows nothing of: as long as it runs,
    # another exits as soon as it starts. --service is clipsync.config.paths.SERVICE_FLAG.
    $left = @(Get-CimInstance Win32_Process | Where-Object {
        $_.ExecutablePath -eq $serviceExe -and "$($_.CommandLine)".Contains('--service') })
    foreach ($p in $left) { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }
    if ($left) { Wait-ClipSyncServiceGone -Seconds 5 }
}

function Wait-ClipSyncServiceGone {
    [CmdletBinding()]
    param([Parameter(Mandatory)] [int] $Seconds)

    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        $held = $null
        try {
            if (-not [Threading.EventWaitHandle]::TryOpenExisting($stopEvent, [ref] $held)) { return }
            $held.Dispose()
        } catch [UnauthorizedAccessException] {
            # It is there all the same.
            Write-Verbose "The stop event cannot be opened: $_"
        }
        Start-Sleep -Milliseconds 100
    }
}

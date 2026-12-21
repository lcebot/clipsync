# Ends the running ClipSync service for install.ps1 and uninstall.ps1, which dot-source this file. It
# sits in app\ because it is not a script to run by itself. The settings window has the same steps in
# clipsync/ui/apply.py.

function Stop-ClipSyncService {
    [CmdletBinding()]
    param([Parameter(Mandatory)] [string] $TaskName)

    # The service is asked first, because a forced end gives it no chance to say goodbye to its peers.
    # The event is clipsync.service.stop_event.STOP_EVENT. The service is the only one that keeps it
    # open, so the name is gone once the process has exited. A service without the event is ended by
    # force at once.
    $name = 'Global\ClipSyncStop'
    $stop = $null
    try {
        if ([Threading.EventWaitHandle]::TryOpenExisting($name, [ref] $stop)) {
            [void] $stop.Set()
            $stop.Dispose()
            $deadline = [DateTime]::UtcNow.AddSeconds(3)
            while ([DateTime]::UtcNow -lt $deadline -and
                   [Threading.EventWaitHandle]::TryOpenExisting($name, [ref] $stop)) {
                $stop.Dispose()
                Start-Sleep -Milliseconds 100
            }
        }
    } catch [UnauthorizedAccessException] {
        # Created by a service this account may not signal, so it can only be ended by force.
        Write-Verbose "The stop event cannot be opened: $_"
    }

    $task = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
    if ($task -and $task.State -eq 'Running') { Stop-ScheduledTask -TaskName $TaskName }
}

package io.github.lcebot.clipsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.lcebot.clipsync.service.ServiceControl

/**
 * Starts SyncService on boot / after update. Note: a freshly installed app is in the
 * "stopped" state and will NOT receive BOOT_COMPLETED until a component has been started
 * once explicitly, which opening MainActivity does (or, via root:
 * am start-foreground-service -n io.github.lcebot.clipsync/.SyncService).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ServiceControl(context).start()
    }
}

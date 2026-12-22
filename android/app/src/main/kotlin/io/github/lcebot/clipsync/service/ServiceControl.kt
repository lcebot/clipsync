package io.github.lcebot.clipsync.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.lcebot.clipsync.BootReceiver
import io.github.lcebot.clipsync.SyncService

/**
 * How the service is started, stopped and told to reload, for everyone who does it: the main screen,
 * pairing, and the service itself, which gives up auto-start over a configuration it cannot run on.
 */
class ServiceControl(context: Context) {
    private val app = context.applicationContext
    private val receiver = ComponentName(app, BootReceiver::class.java)

    fun isAlive(): Boolean = Status.read(app).alive()

    /**
     * "Auto-start" is the BootReceiver component being enabled. Disabled, neither BOOT_COMPLETED nor
     * the system_server watchdog brings the service back; that is what keeps sync off once the user has
     * turned it off.
     */
    fun isAutoStartEnabled(): Boolean =
        app.packageManager.getComponentEnabledSetting(receiver) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    fun setAutoStart(on: Boolean) {
        app.packageManager.setComponentEnabledSetting(
            receiver,
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            // The receiver lives in :sync; the default would kill this app's processes to apply it.
            PackageManager.DONT_KILL_APP,
        )
    }

    /** Starts a stopped service in the foreground. */
    fun start() {
        app.startForegroundService(Intent(app, SyncService::class.java))
    }

    /** Asks a running service to re-read its config in place: no restart, no process churn. */
    fun reload() {
        app.startService(Intent(app, SyncService::class.java).setAction(SyncService.ACTION_RELOAD))
    }

    /** Gets the service running on what the configuration says by now, whether it runs already or not. */
    fun startOrReload() {
        if (isAlive()) reload() else start()
    }

    fun stop() {
        app.stopService(Intent(app, SyncService::class.java))
    }
}

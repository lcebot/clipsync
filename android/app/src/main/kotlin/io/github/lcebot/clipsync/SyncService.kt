package io.github.lcebot.clipsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.service.ServiceControl
import io.github.lcebot.clipsync.service.Status
import io.github.lcebot.clipsync.service.SyncCore
import io.github.lcebot.clipsync.sync.ClipboardBridge

/**
 * Foreground service (specialUse) that keeps one connection to each peer while the screen is on.
 * Clipboard access in background works because Entry hooks ClipboardService in system_server.
 *
 * This is the Android side of it: the lifecycle, the notification and the intents. What it runs is a
 * [SyncCore], which exists once the configuration has been read and is valid.
 *
 * **The packages.** `base`, `config`, `security`, `network`, `files`, `sync` and `service`, each of which
 * imports only from those before it. This class stays outside them, because the system and the Xposed
 * module know it by name.
 */
class SyncService : Service() {
    companion object {
        private const val CHANNEL = "clipsync"

        /** Clips pushed by the system_server hook (xposed.Entry): the ClipData rides in the intent. */
        const val ACTION_CLIP = "io.github.lcebot.clipsync.CLIP"

        /** On ACTION_CLIP: the clip is the one [ClipboardBridge.shared] holds, from the share sheet. */
        const val EXTRA_SHARE = "share"

        /** Re-read files/clipsync.conf and reconnect, in place (no service restart, no process churn). */
        const val ACTION_RELOAD = "io.github.lcebot.clipsync.RELOAD"
    }

    /** Null when the configuration is invalid, and the service about to stop. */
    private var core: SyncCore? = null

    override fun onCreate() {
        super.onCreate()
        // First line of every run. The identity is loaded here, before anything that publishes the
        // status or opens a connection asks for it.
        val me = Node.identity(this)
        Logger.i("ClipSync " + Node.name() + ", device " + me.device + " (protocol " + Wire.PROTOCOL_VERSION + ")")
        startForegroundQuiet()             // must happen promptly after startForegroundService()
        val cfg = try {
            Config.load(this).also {
                Node.freeze(this, it.relayOptOut)
                Node.setLimits(it)
            }
        } catch (e: RuntimeException) {
            Logger.w("invalid config: " + e.message + "; open the app and fix it")
            Status.write(this, Status.Snapshot.NONE.toJson(), Clock.timeOfDay())
            disableAutoStart()
            stopSelf()
            return
        }
        core = SyncCore(this, cfg).also { it.start() }
    }

    /**
     * Break the restart loop an unusable configuration would otherwise put the device in.
     *
     * Stopping ourselves is not enough. The xposed watchdog (see `xposed.Common`) polls
     * "is auto-start wanted and is the service not running?" every minute, and "wanted" means only
     * that the [BootReceiver] component is enabled; it has no way to know that the last start
     * died on its own configuration. So an invalid config would give a process launch once a poll,
     * forever, with nothing but the log to say why.
     *
     * Disabling the component is the one signal the watchdog does read, and it is what the app's Sync
     * clipboard switch does when turned off, so the state is not a new one: the app shows sync off, and
     * turning the switch on turns auto-start back on once the configuration parses. Never called for a
     * runtime failure, only for a configuration that cannot start, which is exactly the case a retry
     * cannot fix.
     */
    private fun disableAutoStart() {
        try {
            ServiceControl(this).setAutoStart(false)
            Logger.i("auto-start disabled so the watchdog stops relaunching us; the Sync clipboard switch turns it back on")
        } catch (e: RuntimeException) {
            Logger.w("could not disable auto-start: $e")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val core = core
        if (core == null || intent == null) return START_STICKY
        when (intent.action) {
            ACTION_RELOAD -> core.reload()
            // The hook uses plain startService(): no startForeground obligation.
            ACTION_CLIP -> {
                val pushed = intent.clipData
                if (intent.getBooleanExtra(EXTRA_SHARE, false)) core.takeShared()
                else if (pushed != null) core.clipPushed(pushed)
                else if (intent.getBooleanExtra("fetch", false)) core.readClipboard()   // clip too big for binder
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        core?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    private fun startForegroundQuiet() {
        val nm = checkNotNull(getSystemService(NotificationManager::class.java)) { "no NotificationManager" }
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "ClipSync", NotificationManager.IMPORTANCE_LOW))
        // startForeground needs one, so it gets the least that is valid: a channel and a small icon.
        // Without the notification permission, which the app does not ask for, it is not shown.
        val n: Notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }
}

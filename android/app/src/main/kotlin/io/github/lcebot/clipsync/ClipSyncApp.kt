package io.github.lcebot.clipsync

import android.app.Application
import io.github.lcebot.clipsync.base.Logger

/**
 * Opens the log in every process before any of its components runs, so a line from ShareActivity,
 * BootReceiver or an activity restored on its own is kept instead of dropped for want of a file.
 */
class ClipSyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Logger.init(this)
    }
}

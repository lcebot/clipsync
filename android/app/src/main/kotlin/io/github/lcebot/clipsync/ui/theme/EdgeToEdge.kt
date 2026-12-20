package io.github.lcebot.clipsync.ui.theme

import android.app.Activity
import androidx.core.view.WindowCompat

/**
 * Draws the window behind the system bars. The icons on the bars are toned by ClipSyncTheme from
 * what lies under them, so they are left alone here.
 */
fun Activity.drawEdgeToEdge() {
    WindowCompat.enableEdgeToEdge(window)
}

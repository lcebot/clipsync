package io.github.lcebot.clipsync.ui.theme

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.ColorInt

/**
 * The accent the notification shade tints the small icon with. Read straight from the platform
 * palette rather than from a theme, because the notification is built in `:sync` from a Service
 * context that never passes through an activity theme. These are the roles the dynamic scheme takes
 * its primary from, so the shade and the app agree.
 */
object NotificationColor {
    @JvmStatic
    @ColorInt
    fun of(context: Context): Int {
        val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return context.getColor(if (night) android.R.color.system_primary_dark else android.R.color.system_primary_light)
    }
}

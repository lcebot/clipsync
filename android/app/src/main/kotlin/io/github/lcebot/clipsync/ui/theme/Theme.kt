@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.theme

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.ProvideBarTone

/**
 * The theme around each activity's content: the system's dynamic colours with the error family
 * kept red, expressive motion, and the icons on the activity's system bars toned by what lies under
 * them, as [ProvideBarTone] tones them.
 */
@Composable
fun ClipSyncTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    // A wallpaper change recreates the activity and with it this context; nothing else changes the palette.
    val scheme = remember(context, dark) { clipSyncColorScheme(context, dark) }
    MaterialExpressiveTheme(
        colorScheme = scheme,
        motionScheme = MotionScheme.expressive(),
    ) {
        ProvideBarTone(content)
    }
}

/**
 * The wallpaper decides the accent but not what an error looks like: red separates a target that
 * needs fixing from one deferring to a better route, so the error family always comes from
 * `colors.xml`, which resolves it for the current appearance.
 */
private fun clipSyncColorScheme(context: Context, dark: Boolean): ColorScheme {
    val base = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    fun color(id: Int) = Color(context.getColor(id))
    return base.copy(
        error = color(R.color.brand_error),
        onError = color(R.color.brand_on_error),
        errorContainer = color(R.color.brand_error_container),
        onErrorContainer = color(R.color.brand_on_error_container),
    )
}

/**
 * Figures of one width, for a number that changes while it is read, so the text around it keeps
 * still as the digits change. The font feature keeps the theme's own typeface, where a monospace
 * family would set the number apart from the text around it.
 */
internal fun TextStyle.withTabularFigures(): TextStyle = copy(fontFeatureSettings = "tnum")

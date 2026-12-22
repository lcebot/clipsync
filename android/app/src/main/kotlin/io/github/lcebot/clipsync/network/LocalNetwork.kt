package io.github.lcebot.clipsync.network

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast

/**
 * Local network access, a runtime permission in the Nearby devices group. Android 17 enforces it
 * for apps targeting API 37: without it every socket to or from a LAN address and every mDNS
 * lookup fails, so only peers reached over the internet stay connected. Earlier releases let any
 * app with INTERNET reach the LAN.
 *
 * mDNS has an exception that is of no use here: an app without the permission that browses gets a
 * system picker, in which the user grants it one device at a time. The app keeps up with every device
 * there is, so it asks for the permission itself, see [Mdns.discover].
 */
object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    /** The first release that enforces [PERMISSION] (Android 17). */
    private const val ENFORCED_FROM = 37

    @ChecksSdkIntAtLeast(api = ENFORCED_FROM)
    fun required(): Boolean = Build.VERSION.SDK_INT >= ENFORCED_FROM

    fun granted(context: Context): Boolean =
        !required() || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
}

/**
 * May this device look for peers on the LAN and be found there: both the setting and the system have to
 * allow it. Asked each time, because the permission can be granted while the service runs.
 */
internal fun DeviceState.usesLocalNetwork(ctx: Context): Boolean = config().discovery && LocalNetwork.granted(ctx)

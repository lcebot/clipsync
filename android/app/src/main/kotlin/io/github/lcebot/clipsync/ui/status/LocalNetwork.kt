package io.github.lcebot.clipsync.ui.status

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Local network access, a runtime permission in the Nearby devices group. Android 17 enforces it
 * for apps targeting API 37: without it every socket to or from a LAN address and every mDNS
 * lookup fails, so only peers reached over the internet stay connected. Earlier releases let any
 * app with INTERNET reach the LAN.
 */
object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    /** The first release that enforces [PERMISSION] (Android 17). */
    private const val ENFORCED_FROM = 37

    fun required(): Boolean = Build.VERSION.SDK_INT >= ENFORCED_FROM

    fun granted(context: Context): Boolean =
        !required() || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
}

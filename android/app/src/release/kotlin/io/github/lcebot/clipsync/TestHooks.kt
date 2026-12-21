package io.github.lcebot.clipsync

import android.content.Context

/** The release build's side of the test build's adb hooks in src/hooks: here every call does nothing. */
internal object TestHooks {
    @Suppress("UNUSED_PARAMETER")
    fun init(ctx: Context) {}

    @Suppress("UNUSED_PARAMETER", "SameReturnValue")
    fun internet(peerId: String?, name: String?): Boolean = false
}

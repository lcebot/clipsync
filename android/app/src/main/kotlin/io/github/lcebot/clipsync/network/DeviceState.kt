package io.github.lcebot.clipsync.network

import io.github.lcebot.clipsync.config.Config

/**
 * What the parts of the service read about the device as a whole. One implementation, in
 * `SyncCore`.
 */
internal interface DeviceState {
    /** The configuration in force. */
    fun config(): Config

    fun isRunning(): Boolean

    fun isScreenOn(): Boolean

    fun hasNetwork(): Boolean
}

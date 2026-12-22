package io.github.lcebot.clipsync.network

import io.github.lcebot.clipsync.config.Config

/**
 * What the parts of the service read about the device as a whole. One implementation, in
 * `SyncService`.
 */
internal interface DeviceState {
    /**
     * The configuration in force. Not set until the first one has loaded, which is why the status
     * asks only while there is a peer to describe: an invalid configuration is reported before any
     * has loaded.
     */
    fun config(): Config

    fun isRunning(): Boolean

    fun isScreenOn(): Boolean

    fun hasNetwork(): Boolean
}

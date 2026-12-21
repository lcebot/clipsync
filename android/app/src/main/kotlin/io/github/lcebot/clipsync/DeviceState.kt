package io.github.lcebot.clipsync

/**
 * What the parts of the service read about the device as a whole. One implementation, in
 * [SyncService], handed to [Discovery], [StatusPublisher] and [KeyRotation], whose own hosts carry
 * only what is particular to each.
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

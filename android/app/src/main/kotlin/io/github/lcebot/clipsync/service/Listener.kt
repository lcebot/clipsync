package io.github.lcebot.clipsync.service

import android.content.Context
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Mdns
import io.github.lcebot.clipsync.network.usesLocalNetwork
import io.github.lcebot.clipsync.security.Node

/**
 * How peers find this device: the listening socket and its mDNS advertisement.
 *
 * The two are one part because an advertisement says where the socket is: it is made once the port is
 * bound, and goes with it. [Discovery] is the other direction.
 *
 * **Locking.** [listenLock] keeps the socket and the advertisement belonging to one start.
 */
internal class Listener(
    private val ctx: Context,
    private val serverHandler: Server.Handler,
    private val device: DeviceState,
) {
    private companion object {
        /** A bind the port refused is tried again for 10 s, matching the PC. */
        const val LISTEN_RETRIES = 40
        const val LISTEN_RETRY_MS = 250L
    }

    @Volatile
    private var server: Server? = null
    @Volatile
    private var advert: Mdns.Advert? = null
    /** Bumped by every start and stop, so a bind still retrying for an older start gives up. */
    private var listenGen = 0
    private val listenLock = Any()

    /**
     * Bind the port and advertise, replacing whatever was there before.
     *
     * Called at start-up and on every reload, because both halves depend on settings the user can
     * change: the port on one, the discovery switch on the other. Restarting them is cheap and is
     * the only thing that is certainly correct: a port that did not change is rebound to itself.
     *
     * Neither failure is fatal. A device that cannot listen can still dial out, and one that
     * cannot advertise can still be reached at a listed address; both are worth a line in the log
     * and nothing more, because stopping the service over them would take away what still works.
     */
    fun start() {
        stop()
        val gen = synchronized(listenLock) { ++listenGen }
        if (!listen(gen, false)) {
            // The socket closed a moment ago can hold the port until its accept thread lets go of it,
            // so a reload can find it still taken. The PC waits it out the same way.
            Thread({
                for (i in 1..LISTEN_RETRIES) {
                    try { Thread.sleep(LISTEN_RETRY_MS) } catch (e: InterruptedException) { return@Thread }
                    if (!device.isRunning() || listen(gen, i == LISTEN_RETRIES)) return@Thread
                }
            }, "clipsync-listen").start()
        }
    }

    /**
     * One try at binding for start [gen]; true when done, which includes a newer start having taken over.
     *
     * Advertises on success, whichever try that was: an advertisement for a port nobody is
     * listening on would send every peer that finds it into a refused connect, and one made only
     * after the first try would leave a device whose bind succeeded on a retry unfindable.
     */
    private fun listen(gen: Int, last: Boolean): Boolean {
        synchronized(listenLock) {
            if (gen != listenGen) return true
            val cfg = device.config()
            return try {
                server = Server.start(ctx, serverHandler, cfg.port)
                Logger.i("listening on [::]:" + cfg.port)
                republish(null)
                true
            } catch (e: Exception) {
                if (last) Logger.w("cannot listen on port " + cfg.port + ": " + e +
                        "; this device can still reach peers, but no peer can reach it")
                false
            }
        }
    }

    /**
     * Drop the mDNS registration and make a new one, if this device should have one at all.
     *
     * Two callers, which is why it is a method: start-up (and every reload, where the port or the
     * discovery switch may have changed) and a network change. Both matter because a registration is
     * made on one network and means nothing on the next; without re-registering here, a phone that
     * moved to another Wi-Fi would go on browsing perfectly while being unfindable itself.
     *
     * Tied to the same switch as browsing: "Local network discovery" is one idea to the user, and
     * a device that looks for peers on the LAN but hides from them is not one of the ways anybody
     * wants it to work. Without local network access there is neither, and the settings page says so.
     *
     * @param why a phrase for the log when this is a re-advertisement, or null at start-up, where
     *            "listening on …" has already said everything
     */
    fun republish(why: String?) {
        // Under the listener's lock, so the advertisement always belongs to the server of the
        // current start: a network change and a bind landing on a retry cannot interleave and
        // leave two registrations, or one for a server that has just been stopped.
        synchronized(listenLock) {
            val a = advert
            advert = null
            a?.close()
            val cfg = device.config()
            if (!device.usesLocalNetwork(ctx) || server == null) return
            advert = Mdns.advertise(ctx, Node.name(), cfg.port)
            if (why != null && advert != null) Logger.i("mDNS re-advertising $why")
        }
    }

    /**
     * Advertise if nothing is advertised and it may be: access was granted since the last try, or the
     * system refused that one. Every round of the browse loop asks, which sets the pace of the retries.
     */
    fun advertiseIfAllowed() {
        synchronized(listenLock) {
            val a = advert
            if (a == null) republish("now that it can")
            else if (a.failed) republish("after a failure")
        }
    }

    fun stop() {
        val (s, a) = synchronized(listenLock) {
            listenGen++
            val old = server
            val ad = advert
            server = null
            advert = null
            Pair(old, ad)
        }
        s?.close()
        a?.close()
    }
}

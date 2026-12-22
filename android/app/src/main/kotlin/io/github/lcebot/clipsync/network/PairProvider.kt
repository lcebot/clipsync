package io.github.lcebot.clipsync.network

import android.content.Context
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.security.Node
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * The device that holds the key, offering it for a while.
 *
 * Opens a window: a nine-digit code (shown grouped, derived from ungrouped, see
 * [Pairing.grouped]), an ephemeral port, and an advertisement on
 * `_clipsync-pair._tcp` carrying the salt. Anything that can complete the handshake knows the
 * code, and then **the user is asked, by name, whether that device may have the key**. The
 * handshake proves possession of the code; the prompt is what makes a guessed code still not enough,
 * because a device the user has never heard of shows up under a name they do not recognise.
 *
 * The rules of the window (what each end sends, when it ends, what counts towards
 * [Pairing.MAX_TRIES], how the question is answered and what the screen reports) are specified
 * once, in the table beside `T_PAIR_ASK` in `windows/clipsync/network/channel.py`. This class is the
 * provider's side of that table, and the comments below name the row a line enforces rather than
 * restating it.
 *
 * **The port is asked for, not chosen.** `ServerSocket(0)` cannot collide, cannot fail
 * and needs no search, and the joiner never has to guess it because it is in the SRV record it just
 * discovered. There is no firewall on the device to pre-authorise, so a predictable number would buy
 * nothing at all. (The PC does want one: a firewall rule there has to name a port in advance, which is
 * why that side searches upwards from `port + 1` instead.)
 *
 * **Nothing is parsed before the channel is authenticated.** A caller with the wrong code gets
 * as far as the third handshake message and no further: it fails to authenticate, which is the same
 * wall a wrong PSK meets on the ordinary port. That is what keeps the surface here to two short
 * JSON frames.
 */
class PairProvider(ctx: Context, currentKey: () -> String, port: Int, listener: Listener) : Closeable {
    /** What the UI needs to show, and the only way out of this class. */
    interface Listener {
        /**
         * A device completed the handshake and was given the key.
         *
         * **May fire more than once**, because a handover does not end the window (the table's
         * Window row).
         */
        fun onPaired(name: String?, type: String?)

        /**
         * A caller proved it knows the code. May it have the key?
         *
         * **Called on the provider's own thread and expected to block** until the user has
         * answered, because the accept loop serves one caller at a time anyway, so there is nothing else
         * this thread could usefully be doing, and the alternative (hand the key over and tell the
         * UI afterwards) is exactly what this is here to prevent. The implementation puts the question
         * on the main thread and waits for it here.
         *
         * The label and type are the peer's own claims, straight out of its HELLO. They are not
         * authenticated by anything except the code, and that is precisely what makes them useful:
         * an attacker who guessed the code still has to appear under a name the person standing
         * there recognises.
         *
         * @return true to hand the key over. False, including on a timeout (see
         *         [PairProvider.ASK_TIMEOUT_MS]), is a refusal, which the table's Counted row does
         *         not count.
         */
        fun onAskUser(name: String?, type: String?): Boolean

        /**
         * The window is over, whether or not anyone joined.
         *
         * @param burned true when [Pairing.MAX_TRIES] counted attempts ended it rather than the
         *               clock, which the table's Reporting row has the screen tell apart.
         */
        fun onClosed(burned: Boolean)
    }

    private val ctx: Context = ctx

    /**
     * Reads the key to give away, as the configuration stores it. Asked when a device is let in and not
     * when the window opens: the service can rotate the key in between, and the one it replaced lets in
     * only devices that have connected with it before, which a new device has not.
     */
    private val currentKey: () -> String = currentKey

    /**
     * The port the *service* listens on, not the pairing port, which is ephemeral.
     *
     * Handed over with the key because it is the other half of being able to connect at all: two
     * devices that agree on the key and disagree on the port never meet. Everything else a peer
     * needs it can discover or negotiate; this one is a setting, and a setting the joiner has no way
     * to guess if the provider is not on the default.
     */
    private val port: Int = port
    private val listener: Listener = listener
    private val socket: ServerSocket

    /** Published in the advertisement; each attempt's key is derived from it ([Pairing.channelKey]). */
    private val salt: ByteArray

    /**
     * The [Pairing.CODE_DIGITS] digits, **ungrouped**: what [Pairing.channelKey]
     * stretches, and what the other device has to end up with. [Pairing.grouped] is what
     * turns it into the "123 456 789" a person is shown, and that happens once, in the pairing
     * sheet's code line (`Code` in ui/pair/PairSheet.kt).
     */
    val code: String

    /**
     * When the window will close, by [Clock.sinceBoot], which the countdown reads as well.
     * That clock does not follow a change of the time of day, so the window lasts as long as it says.
     *
     * Published rather than recomputed by the UI, because the two would not agree: binding a socket
     * and registering an advertisement take time. A countdown started from "now" would run behind
     * by the end of a two-minute window and would still be showing time left after the socket had
     * timed out. The gap is small but not zero, and publishing the real deadline costs nothing.
     */
    val closesAt: Long

    // Declared before the init block on purpose: the accept thread starts inside it, and a property
    // initialiser placed after it would run once that thread is already reading these.
    //
    // The advertisement is withdrawn by whichever of close() and the accept thread gets there first,
    // so it is read and cleared only under its own lock: exactly one of them unregisters it.
    private val advertLock = Any()
    private var advert: Mdns.Advert? = null

    @Volatile
    private var closed = false
    private var failures = 0

    /**
     * Opens the window. Blocking work, since binding and advertising are network calls, so construct
     * this off the main thread.
     */
    init {
        this.code = Pairing.newCode()
        this.salt = Pairing.newSalt()

        // A window that fails half way open leaves nothing behind: no bound port and no
        // advertisement pointing at it. The caller only ever sees the exception, so there is nobody
        // else to clean up after it.
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(0), 4)
            val a = Mdns.advertise(
                ctx, Pairing.SERVICE_TYPE, Node.name(), server.localPort,
                mapOf(
                    Pairing.TXT_VERSION to Wire.PROTOCOL_VERSION.toString(),
                    Pairing.TXT_SALT to Hex.encode(salt),
                ),
            )
            synchronized(advertLock) { advert = a }
            // Nobody could find a window that is not advertised, and the countdown would run for nothing.
            if (a == null || a.refusedWithin(ADVERTISE_MS)) throw IOException("the system refused to announce this device")
        } catch (e: Throwable) {
            withdrawAdvert()
            try {
                server.close()
            } catch (ignored: Exception) {
            }
            throw e
        }
        socket = server

        // Stamped here, immediately before the accept loop starts counting: everything above this
        // line has already spent some of the window.
        closesAt = Clock.sinceBoot() + Pairing.WINDOW_MS
        val t = Thread({ run() }, "clipsync-pair-provider")
        t.isDaemon = true
        t.start()
        Logger.i(
            "pairing: window open on port " + socket.localPort + " for " +
                Pairing.WINDOW_MS / 1000 + "s",
        )
    }

    private fun run() {
        var burned = false
        var paired = 0
        try {
            while (!closed) {
                // The REMAINING window, recomputed every round. A timeout set once and left alone
                // would silently restart the clock on every connection: accept() returns, the loop
                // comes back, and the next accept() would wait another full two minutes from *that*
                // moment, so a probe just before the deadline would extend the window past what the
                // countdown on screen shows. Recomputing here keeps the advertised lifetime the real
                // one.
                val left = closesAt - Clock.sinceBoot()
                if (left <= 0) break
                socket.soTimeout = Math.min(left, Int.MAX_VALUE.toLong()).toInt()
                val s: Socket = try {
                    socket.accept()
                } catch (e: SocketTimeoutException) {
                    break                      // the window ran out
                }
                // Serially, one caller at a time. Pairing is a thing a person does with devices in
                // front of them, so there is no concurrency to serve, and refusing to spawn a
                // thread per connection is what stops a flood from costing anything but a queue.
                val o = serve(s)
                if (o == Outcome.PAIRED) {
                    // The window goes on, and the count starts over (the Window and Counted rows).
                    paired++
                    failures = 0
                    continue
                }
                if (o != Outcome.WRONG_CODE) continue      // the Counted row counts nothing else
                if (++failures >= Pairing.MAX_TRIES) {
                    burned = true
                    break
                }
            }
        } catch (e: Exception) {
            if (!closed) Logger.w("pairing: $e")
        } finally {
            Logger.i(
                "pairing: window closed after " + paired + " device(s)" +
                    (if (burned) ", too many wrong codes" else ""),
            )
            shut()
            // Only for an ending nobody asked for: a window the caller closed itself needs no
            // telling. Each success was announced as it happened.
            if (!closed) listener.onClosed(burned)
            closed = true
        }
    }

    /** How one caller ended, which decides whether it resets, raises or leaves the count. */
    private enum class Outcome {
        /** The key was handed over. */
        PAIRED,

        /** The user said no, or did not answer. Costs the caller nothing but its connection. */
        DECLINED,

        /** The third handshake message did not authenticate: counted towards [Pairing.MAX_TRIES]. */
        WRONG_CODE,

        /** Wrong protocol, or a connection that dropped or stalled. Tests no guess, so not counted. */
        FAILED,
    }

    private fun serve(s: Socket): Outcome {
        var c: SecureChannel? = null
        var key: ByteArray? = null
        try {
            // One scrypt per caller, after its first handshake message and from the ephemeral key in
            // it, which is what keeps a fake provider from precomputing anything (see Pairing). The
            // cost to this device is bounded by the callers being served one at a time.
            c = Connections.pairAccept(ctx, s) { e -> Pairing.channelKey(code, salt, e).also { key = it } }
            val who = c.readHello()
            val caller = who.info
            if (Hello.ROLE_PAIR != who.hello.role) throw IllegalStateException("not a pairing client")
            // readHello raises the timeout to the session one, ninety seconds, which is right for a
            // peer that will be quiet between heartbeats and wrong for this, where callers are served
            // one at a time and a silent one is standing in front of the person actually pairing.
            c.setSoTimeout(HANDSHAKE_MS)
            if (c.recv().type != Wire.T_PAIR_ASK) throw IllegalStateException("expected PAIR_ASK")

            // Between the ask and the answer, which is the only place it can go: before PAIR_ASK
            // there is nothing to show the user but "something connected", and after PAIR_KEY the
            // key has already left the device. Blocking here is fine, because callers are served
            // serially, so there is no second one being kept waiting that was not already waiting.
            //
            // The socket read timeout is untouched on purpose: it is a per-read timeout, and no read
            // is in flight while we are asking. The listener's own timeout bounds the question, and
            // the check below makes the window's deadline and close() bound the answer.
            if (!listener.onAskUser(caller.label, caller.type)) {
                Logger.i("pairing: the user declined " + caller.label + " (" + caller.type + ")")
                return Outcome.DECLINED
            }
            // The Answer row: a yes counts only while the window is still open, so the window's
            // deadline and close() are checked again after the person answered.
            if (closed || Clock.sinceBoot() >= closesAt) {
                Logger.i("pairing: the window closed before the answer for " + caller.label)
                return Outcome.DECLINED
            }

            val pskHex = currentKey()
            check(pskHex.isNotEmpty()) { "no key to give" }
            c.sendJson(
                Wire.T_PAIR_KEY,
                JSONObject()
                    .put("psk", pskHex)
                    .put("port", port)
                    .put("name", Node.name())
                    .put("type", Node.type(ctx)),
            )
            Logger.i("pairing: key given to " + caller.label + " (" + caller.type + "), device " +
                Node.shortId(c.peerDevice))
            listener.onPaired(caller.label, caller.type)
            return Outcome.PAIRED
        } catch (ignored: SecureChannel.Unauthenticated) {
            Logger.i("pairing: wrong code (" + (failures + 1) + " of " + Pairing.MAX_TRIES + ")")
            return Outcome.WRONG_CODE
        } catch (e: Exception) {
            Logger.i("pairing: attempt failed, not counted: $e")
            return Outcome.FAILED
        } finally {
            if (c != null) {
                c.close()
            } else {
                try {
                    s.close()
                } catch (ignored: Exception) {
                }
            }
            // The attempt's stretched code, gone with the attempt. A heap dump taken minutes later
            // would otherwise still hold the thing that authenticated handing over the PSK. The
            // connection's transport keys are its own arrays, so nothing reads this once it is closed.
            key?.fill(0)
        }
    }

    private fun withdrawAdvert() {
        val a = synchronized(advertLock) {
            val current = advert
            advert = null
            current
        }
        try {
            a?.close()
        } catch (ignored: Exception) {
        }
    }

    private fun shut() {
        withdrawAdvert()
        try {
            socket.close()
        } catch (ignored: Exception) {
        }
    }

    /** Give up on the window early: the user closed the sheet, or turned discovery off. */
    override fun close() {
        if (closed) return
        closed = true
        shut()                                  // accept() fails, and the thread unwinds
    }

    companion object {
        /**
         * How long one caller may hold the window while saying nothing.
         *
         * Short, because callers are served one at a time: a silent connection here does not merely
         * waste a worker, it is in front of the person actually trying to pair.
         */
        private const val HANDSHAKE_MS = 10_000

        /**
         * How long the system may take to say whether the window is advertised. It usually says so within
         * a second. One that says nothing by then is taken to be.
         */
        private const val ADVERTISE_MS = 5_000L

        /**
         * How long [Listener.onAskUser] may take before the answer is read as "no".
         *
         * Enforced by the implementation rather than here, because the call is a blocking one and
         * there is no safe way to abandon it from this side. Twenty seconds: long enough to look up from
         * the phone, read a device name and decide, short enough that a prompt nobody is in the room for
         * does not hold the window, and the failure direction is refusal, which costs the caller
         * nothing but another connection.
         *
         * **It does not have to cover the joiner's key derivation**, and that is worth writing down
         * because the two look as though they might overlap. They cannot, and the reason is structural
         * rather than arithmetic: the joiner derives its channel key inside the handshake, before its
         * third message, and this question is asked only after the handshake and PAIR_ASK, so by then
         * the slow part of the other end is already paid for. The separation is what makes this timeout safe, not
         * the size of the derivation on the other side of it. What this timeout is spent against is one
         * [HANDSHAKE_MS]-bounded read plus a person reading a dialog. The joiner's own wait is
         * the mirror image: it must be at least this long, because after PAIR_ASK it is waiting on a
         * human at this end.
         */
        const val ASK_TIMEOUT_MS = 20_000L
    }
}

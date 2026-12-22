package io.github.lcebot.clipsync.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.ConfigChecks
import io.github.lcebot.clipsync.config.ConfigFile
import io.github.lcebot.clipsync.config.Keys
import io.github.lcebot.clipsync.config.Setting
import org.json.JSONObject
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Properties

/**
 * The device that wants the key.
 *
 * Browses `_clipsync-pair._tcp`, connects to what it finds with a key derived from the
 * code the user typed, asks, and writes the answer into the configuration. From the next reload it
 * is an ordinary node.
 *
 * Static, and deliberately so: unlike [PairProvider] there is no window to hold open and
 * nothing to close. A join is one attempt with one code; if it fails, the user tries again, and
 * a wrong code is one of the provider's [Pairing.MAX_TRIES], which is where the brute-force bound
 * lives. Nothing on this side needs to remember anything between tries. This is the joiner's side
 * of the pairing rules tabled beside `T_PAIR_ASK` in `windows/clipsync/network/channel.py`.
 *
 * Every method here blocks, and blocks for seconds rather than for a moment: a browse runs for a
 * fixed window, the key derivation is slow on purpose (under a second, see
 * [Pairing.SCRYPT_P]), and the wait for the provider's user to say yes is a person rather than
 * a network. Nothing in this class may be called from the main thread. The handshake proves this
 * device's identity (`Node.identity`), which is why pairing reads the identity key in the UI
 * process.
 */
object PairJoiner {
    /** What was found on the LAN, and what the user picks between, any [otherVersion] last. */
    fun find(ctx: Context, timeoutMs: Long): List<Mdns.Instance> {
        return Mdns.discover(ctx, network(ctx), Pairing.SERVICE_TYPE, timeoutMs).sortedBy { otherVersion(it) != null }
    }

    /**
     * The protocol version `provider` advertises when it is not this one's, else null: pairing with it
     * cannot work.
     *
     * Asked before anyone picks the device, because the cost of getting this wrong is paid by a person.
     * On an ordinary link a mismatch wastes one connection nobody is watching; here it wastes copying
     * nine digits across the room, typing them, and waiting a second for the key to derive, only to be
     * told "wrong code, or the window has closed" when the code was right. A missing `v` is no mismatch,
     * since a flaky resolver can cut a record short; the handshake stays the authority either way.
     * Mirrors clipsync.network.pairing.find().
     */
    fun otherVersion(provider: Mdns.Instance): String? =
        provider.attrs[Pairing.TXT_VERSION]?.takeIf { it.isNotEmpty() && it != Wire.PROTOCOL_VERSION.toString() }

    private fun network(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return if (cm != null) cm.activeNetwork else null
    }

    /** The key, the port it is used on, and who gave them. */
    class Result internal constructor(pskHex: String, port: Int, name: String, type: String) {
        val pskHex: String = pskHex
        val name: String = name
        val type: String = type

        /** The provider's service port, or 0 if it did not say, in which case ours is left alone. */
        val port: Int = port
    }

    /**
     * Ask one provider for the key.
     *
     * A wrong code does not produce a "wrong code" message, and cannot: the code *is* the
     * channel key, so getting it wrong fails at the end of the handshake. That is the design
     * working, because there is no cheaper way to test a guess than by spending one of the
     * provider's attempts, which is why the exception this throws says what the user can act on
     * rather than what the cipher reported.
     *
     * The work is in two parts: reaching the provider, and then, inside the handshake, stretching
     * the code (under a second of native scrypt, see [Pairing.SCRYPT_P]) and finishing the
     * exchange. `checking` is called on this thread between the two, which is the only point at
     * which a caller can tell the user which of the two it is waiting on. It exists because
     * "Connecting" shown over a derivation is a lie about what the phone is doing, and the user's
     * next move, assuming it hung and pressing something, follows from believing it. **It is worth
     * having even though the second half is short**: "short" is a mid-range phone's ~0.5 to 1
     * second, the callback costs one post, and the two labels are also what makes a slow device's
     * long derivation explicable rather than alarming.
     *
     * @param checking run when a provider address answered and the code is about to be stretched;
     *                 on the calling thread, so an implementation posts and returns
     * @param opened given each connection as it is made, for the caller to close when it gives up,
     *               which nothing else ends: the read behind it waits for a person at the other device
     * @throws IOException if the advertisement is unusable, nothing answers, or the code is wrong
     */
    fun join(ctx: Context, provider: Mdns.Instance, code: String, opened: (Socket) -> Unit, checking: (() -> Unit)?): Result {
        otherVersion(provider)?.let { throw PairFailure.OtherVersion(it) }
        val salt = Hex.decode(provider.attrs[Pairing.TXT_SALT])
            // Either not one of ours or a truncated record. Refusing beats guessing a salt: a wrong
            // one produces the same handshake failure as a wrong code and would be blamed on the user.
            ?: throw PairFailure.NotOffering()
        var key: ByteArray? = null
        try {
            return dial(ctx, provider, opened) { e ->
                if (checking != null) checking()
                Pairing.channelKey(code, salt, e).also { key = it }
            }
        } finally {
            // The stretched code, gone as soon as the attempt is over, whether it succeeded, was
            // refused, or never reached anyone. It is worth a line because it is the expensive half
            // of the secret: reaching it from the digits again costs another full scrypt, and this
            // array is that payment sitting in the heap. The channel it was handed to took its
            // own transport keys from the handshake and is closed by now.
            key?.fill(0)
        }
    }

    /**
     * One pass over the provider's addresses. `key` turns this end's ephemeral public key into the
     * channel key, inside the handshake with the first address that answers.
     */
    private fun dial(ctx: Context, provider: Mdns.Instance, opened: (Socket) -> Unit, key: (ByteArray) -> ByteArray): Result {
        val net = network(ctx)
        var last: IOException? = null
        // The addresses of ONE provider: several routes to the same device, not several devices.
        // On-link ones first, as ordinary discovery orders them, because a PC advertises its virtual
        // adapters too and each dead address costs a connect timeout. Tried in turn rather than
        // raced, because each address dialled with a wrong code would spend one of the provider's
        // tries.
        for (addr in OnLink.sort(ctx, net, provider.addrs) { it.address }) {
            // The connect is separated from everything after it, and the split is exactly where the
            // meaning changes. Only reaching the address can fail in a way another address might
            // fix; once the socket is open we are talking to the device. A handshake that fails past
            // that point is the code being wrong, and one that is never answered is the device being
            // unable to, and every address would report either identically, a wrong code while
            // spending one of the provider's attempts each time.
            val s: Socket = try {
                Dialing.toPairing(addr, net).also(opened)
            } catch (e: IOException) {
                last = e
                continue
            }
            val c: SecureChannel = try {
                Connections.pairTo(ctx, s, key, net)
            } catch (e: Pairing.NoScrypt) {
                throw e         // no code would do any better on this device, so the code is not to blame
            } catch (e: SocketTimeoutException) {
                throw PairFailure.Unreachable(e)        // it said nothing, so the code was never tested
            } catch (e: Exception) {
                throw PairFailure.WrongCode(e)
            }
            try {
                c.sendPairHello(ctx)
                c.send(Wire.T_PAIR_ASK)
                val f = c.recv()
                if (f.type != Wire.T_PAIR_KEY) throw IOException("expected PAIR_KEY, got " + f.type)
                val m = JSONObject(String(f.payload, java.nio.charset.StandardCharsets.UTF_8))
                val psk: String = m.optString("psk", "")
                val bad = ConfigChecks.checkPsk(psk)
                if (bad != null) throw IOException("the key it sent is not usable: $bad")
                // Taken only if it is a port at all: a provider that sends nonsense should not be
                // able to point this device at a port nothing is listening on, and leaving ours
                // alone is the failure that is easy to see and easy to fix.
                var port = m.optInt("port", 0)
                if (ConfigChecks.checkPort(port.toString()) != null) port = 0
                Logger.i(
                    "pairing: got the key from " + m.optString("name", "?") +
                        (if (port > 0) " (port $port)" else ""),
                )
                return Result(psk, port, m.optString("name", "?"), m.optString("type", "?"))
            } catch (e: Exception) {
                // Not split by exception type: a wrong code, a refusal and a closed window all reach
                // this end as the socket closing during the handshake or before PAIR_KEY, so they are
                // reported as one (the table's Reporting row), and the user's only useful next move
                // is the same.
                throw PairFailure.WrongCode(e)
            } finally {
                c.close()
            }
        }
        throw PairFailure.Unreachable(last)
    }

    /**
     * Write the key in, and turn on the switch that made this possible.
     *
     * Discovery, because pairing *is* mDNS: a device that just found its peer by browsing
     * and is then left unable to browse would be reporting a setting the user never chose. It also
     * means a freshly paired device has a way to reach the other one without anybody typing an
     * address, which is the point of the exercise.
     *
     * Goes through [ConfigFile.save], so the whole configuration is validated before a byte is
     * written, so a key that cannot be parsed never reaches the file.
     */
    fun apply(ctx: Context, r: Result) {
        val v = Properties()
        // freshKey resets the whole schedule (activation time, successor, old-key ring), so the
        // paired key starts clean rather than inheriting the previous key's rotation state.
        Keys.freshKey(v, r.pskHex)
        v.setProperty(Setting.DISCOVERY.key, "true")
        // Only when the provider named one. Writing a 0 would be worse than writing nothing: the
        // port is the one setting a joiner cannot discover, and overwriting a working value with a
        // guess turns a pairing into a device that is configured and unreachable.
        if (r.port > 0) v.setProperty(Setting.PORT.key, r.port.toString())
        ConfigFile.save(ctx, v)
    }
}

/**
 * Why joining failed, as a kind rather than a sentence, so the sheet can word it in the reader's
 * language. The English message is what the log shows.
 */
sealed class PairFailure(message: String, cause: Throwable? = null) : IOException(message, cause) {
    /** [theirs] is the protocol version the provider advertised. */
    class OtherVersion(val theirs: String) : PairFailure(
        "that device is running a different version of ClipSync" +
            " (it speaks " + theirs + ", this one speaks " + Wire.PROTOCOL_VERSION + ")",
    )

    class NotOffering : PairFailure("that device is not offering to pair (no salt in its advertisement)")

    class WrongCode(cause: Throwable) : PairFailure("wrong code, or the pairing window has already closed", cause)

    class Unreachable(cause: IOException?) : PairFailure("could not reach it", cause)
}

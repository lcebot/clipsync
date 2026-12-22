package io.github.lcebot.clipsync.ui.pair

import android.content.Context
import androidx.compose.runtime.Immutable
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.ConfigChecks
import io.github.lcebot.clipsync.config.ConfigFile
import io.github.lcebot.clipsync.config.ConfigRefused
import io.github.lcebot.clipsync.config.Keys
import io.github.lcebot.clipsync.config.Setting
import io.github.lcebot.clipsync.network.Mdns
import io.github.lcebot.clipsync.network.PairFailure
import io.github.lcebot.clipsync.network.PairJoiner
import io.github.lcebot.clipsync.network.PairProvider
import io.github.lcebot.clipsync.network.Pairing
import io.github.lcebot.clipsync.security.Crypto
import io.github.lcebot.clipsync.service.ServiceControl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Socket
import java.util.Properties

/**
 * What the pairing sheet shows, one state at a time. Pairing is the same conversation seen from
 * two sides: the provider holds the key and shows a code, the joiner finds it and types the code.
 */
@Immutable
sealed interface PairUi {
    /** Which side of the conversation this device is on; it decides the title and the body. */
    val offering: Boolean

    /** Local network access was refused, and neither side of pairing works without it. */
    data class NoLocalAccess(override val offering: Boolean) : PairUi

    /** Binding and advertising. The code cannot exist yet. */
    data object Opening : PairUi {
        override val offering = true
    }

    /**
     * The window is open. [given] grows by one line per device that took the key; the window does
     * not close on the first one, since setting up several devices is the ordinary case.
     */
    data class Offering(val code: String, val closesAt: Long, val given: List<String>) : PairUi {
        override val offering = true
        override fun toString() = "Offering(given=${given.size})"
    }

    data object Browsing : PairUi {
        override val offering = false
    }

    data object NoneFound : PairUi {
        override val offering = false
    }

    data class Picking(val devices: List<Mdns.Instance>) : PairUi {
        override val offering = false
    }

    /** [found] is every device that was found, for the way back to the list. */
    data class EnteringCode(val device: Mdns.Instance, val error: String?, val found: List<Mdns.Instance>) : PairUi {
        override val offering = false
    }

    /**
     * The provider is being reached ([connecting] true), then the typed code is turned into a
     * channel key and checked in the handshake ([connecting] false). Two phases because the
     * derivation is a deliberately slow scrypt that starts only once the provider has answered:
     * "Connecting" over a derivation would describe something that has already happened, at the
     * moment the user is watching for a sign their typing did anything.
     */
    data class Checking(val device: Mdns.Instance, val connecting: Boolean, val found: List<Mdns.Instance>) : PairUi {
        override val offering = false
    }

    data class Finished(override val offering: Boolean, val message: String) : PairUi
}

/** How a step went that takes a while, or that the other device takes: felt as it happens, see [PairController.outcomes]. */
enum class PairOutcome { SUCCESS, FAILURE }

/** What a pairing session is opened for. [offering] is the side of the conversation it puts this device on. */
enum class PairGoal(val offering: Boolean) {
    /** Hand out the key this device has. */
    OFFER(true),

    /** Make the first key, then hand it out. */
    GENERATE(true),

    /** Get the key from another device. */
    JOIN(false),
}

/** A caller proved it knows the code and now waits for a person to say yes. */
@Immutable
class PairAsk internal constructor(val name: String, val type: String, internal val answer: CompletableDeferred<Boolean>)

/**
 * One pairing session, either side, with no views.
 *
 * SECURITY: an open offering window hands the PSK to anyone who knows the code. So the window
 * never outlives what the user can see: [close] shuts the provider, answers any pending question
 * with no, and makes every late callback a no-op; and a provider that finishes opening after [close]
 * is shut the moment it exists rather than left advertising. Getting a key ends there as well: the
 * connection to the other device closes, and a key that has come over it by then is not taken. The
 * owner calls [close] when the sheet goes away for any reason.
 *
 * Callbacks from the provider arrive on its own thread; every piece of state here is a StateFlow or
 * guarded by [lock], so no thread needs to be the main one.
 */
class PairController(
    context: Context,
    private val scope: CoroutineScope,
    private val events: Events,
) {
    interface Events {
        /** A new key is in the config file. Called before the service is started or reloaded on it. */
        fun keyChanged()

        /** Discovery has been turned on in the config file. */
        fun discoveryTurnedOn()
    }

    private val app = context.applicationContext
    private val lock = Any()
    private var closed = false
    private var provider: PairProvider? = null
    private var joining: Socket? = null
    @Volatile
    private var job: Job? = null

    private val _ui = MutableStateFlow<PairUi>(PairUi.Opening)
    val ui: StateFlow<PairUi> = _ui.asStateFlow()

    private val _ask = MutableStateFlow<PairAsk?>(null)
    val ask: StateFlow<PairAsk?> = _ask.asStateFlow()

    /**
     * What has just gone well or not. Beside [ui] and not read off it, because an outcome is an event: the
     * second wrong code leaves the sheet as the first one did. Nobody hears of one that nobody is
     * listening for, so a sheet that opens on an outcome starts quiet.
     */
    private val _outcomes = MutableSharedFlow<PairOutcome>(extraBufferCapacity = 8)
    val outcomes: SharedFlow<PairOutcome> = _outcomes.asSharedFlow()

    private val _discoveryTurnedOn = MutableStateFlow(false)
    /** Local network discovery was off, and has been turned on for this. Said whatever becomes of the session. */
    val discoveryTurnedOn: StateFlow<Boolean> = _discoveryTurnedOn.asStateFlow()

    fun begin(goal: PairGoal) = when (goal) {
        PairGoal.OFFER -> offer()
        PairGoal.GENERATE -> generateAndOffer()
        PairGoal.JOIN -> browse()
    }

    /** The user refused local network access: say what it is for, until they grant it or leave. */
    fun noLocalAccess(goal: PairGoal) {
        set(PairUi.NoLocalAccess(goal.offering))
    }

    // ------------------------------------------------------------------ offering

    /** Offers this device's key. */
    private fun offer() {
        set(PairUi.Opening)
        launchIo { offerStored() }
    }

    /**
     * Opens a window on the key in the config file, off the main thread. A device without one has
     * nothing to offer and is told so.
     *
     * A device that gets the key gets no address with it. So with discovery off it is turned on first, in
     * the file and in a running service, or the key would connect nothing.
     */
    private fun offerStored() {
        val p = ConfigFile.raw(app)
        if (ConfigChecks.checkPsk(Setting.PSK.text(p)) != null) {
            finish(offering = true, app.getString(R.string.pair_no_key), PairOutcome.FAILURE)
            return
        }
        if (!Setting.DISCOVERY.of(p)) {
            try {
                if (!turnDiscoveryOn()) return
            } catch (e: Exception) {
                cannotOpen(e)
                return
            }
        }
        openWindow(Setting.PORT.of(p))
    }

    /** @return false when the session is over, and nothing was saved */
    private fun turnDiscoveryOn(): Boolean {
        val v = Properties()
        v.setProperty(Setting.DISCOVERY.key, "true")
        val saved = unlessClosed {
            val _ = ConfigFile.save(app, v)
            _discoveryTurnedOn.value = true
            events.discoveryTurnedOn()
        }
        if (saved) try {
            val service = ServiceControl(app)
            if (service.isAlive()) service.reload()
        } catch (e: Exception) {
            Logger.w("pairing: discovery is on in the file, but the service cannot be told now: $e")
        }
        return saved
    }

    private fun cannotOpen(e: Exception) {
        Logger.w("pairing: cannot open a window: $e")
        // A setting that is refused is worded for the log.
        val reason = if (e is ConfigRefused) app.getString(R.string.save_failed_generic) else e.message ?: e.javaClass.simpleName
        finish(offering = true, app.getString(R.string.pair_cannot_open, reason), PairOutcome.FAILURE)
    }

    /**
     * The first device: make a key, save it with discovery on (pairing is mDNS at both ends), start
     * the service on it, then offer it like any other device would.
     */
    private fun generateAndOffer() {
        set(PairUi.Opening)
        launchIo {
            try {
                val v = Properties()
                Keys.freshKey(v, Crypto.randomPskHex())
                v.setProperty(Setting.DISCOVERY.key, "true")
                if (!takeKey { ConfigFile.save(app, v) }) return@launchIo
            } catch (e: Exception) {
                Logger.w("pairing: cannot generate a key: $e")
                finish(offering = true, app.getString(R.string.pair_cannot_generate), PairOutcome.FAILURE)
                return@launchIo
            }
            runService()
            if (!isClosed()) offerStored()
        }
    }

    /** Opens the window that hands out the stored key. Blocks, so it runs on the session's IO job. */
    private fun openWindow(port: Int) {
        val opened = try {
            PairProvider(app, { Setting.PSK.of(ConfigFile.raw(app)) }, port, providerListener)
        } catch (e: Exception) {
            cannotOpen(e)
            return
        }
        val adopted = synchronized(lock) {
            if (closed) false else {
                provider = opened
                true
            }
        }
        if (!adopted) {
            // The sheet went away while the window was opening: nobody is looking at a code, so
            // nobody may be handed a key through it.
            opened.close()
            return
        }
        set(PairUi.Offering(opened.code, opened.closesAt, emptyList()))
    }

    // Parameters nullable on purpose: they are the peer's own claims, straight off the network, so
    // either may be missing, and a missing name is a "?" on screen.
    private val providerListener = object : PairProvider.Listener {
        override fun onPaired(name: String?, type: String?) {
            update { ui -> if (ui is PairUi.Offering) ui.copy(given = ui.given + (name ?: "?")) else ui }
            tell(PairOutcome.SUCCESS)
        }

        override fun onAskUser(name: String?, type: String?): Boolean = askUser(name ?: "?", type.orEmpty())

        override fun onClosed(burned: Boolean) {
            val given = (_ui.value as? PairUi.Offering)?.given.orEmpty()
            synchronized(lock) { provider = null }
            finish(
                offering = true,
                message = app.getString(
                    when {
                        burned -> R.string.pair_burned
                        given.isEmpty() -> R.string.pair_expired
                        else -> R.string.pair_offer_over
                    },
                ),
                // Each device that took the key has been told of already.
                outcome = if (given.isEmpty()) PairOutcome.FAILURE else null,
            )
        }
    }

    /**
     * Blocks the provider's thread until the user answers, which is what the provider expects: it
     * serves one caller at a time. No answer within [PairProvider.ASK_TIMEOUT_MS] is a no, and the
     * question leaves the screen with it, so a dialog can never outlive the caller waiting on it.
     */
    private fun askUser(name: String, type: String): Boolean {
        val ask = PairAsk(name, type.ifEmpty { "?" }, CompletableDeferred())
        synchronized(lock) {
            if (closed) return false
            _ask.value = ask
        }
        val yes = runBlocking { withTimeoutOrNull(PairProvider.ASK_TIMEOUT_MS) { ask.answer.await() } } ?: false
        val _ = _ask.compareAndSet(ask, null)
        return yes
    }

    /** The user's answer to the question on screen. Dismissing the dialog is a no. */
    fun answer(ask: PairAsk, yes: Boolean) {
        ask.answer.complete(yes)
        val _ = _ask.compareAndSet(ask, null)
    }

    // ------------------------------------------------------------------ joining

    fun browse() {
        set(PairUi.Browsing)
        launchIo {
            val found = PairJoiner.find(app, BROWSE_MS)
            set(if (found.isEmpty()) PairUi.NoneFound else PairUi.Picking(found))
            if (found.isEmpty()) tell(PairOutcome.FAILURE)
        }
    }

    fun pick(device: Mdns.Instance) = update { ui ->
        if (ui is PairUi.Picking) PairUi.EnteringCode(device, error = null, found = ui.devices) else ui
    }

    /** Back from the code to the devices found. */
    fun pickAgain() = update { ui -> if (ui is PairUi.EnteringCode) PairUi.Picking(ui.found) else ui }

    /**
     * Joins with the typed code. Non-digits are stripped here and not trusted to the field's own
     * filter: a key is not derived from what most keyboards happen to do. Anything but exactly
     * [Pairing.CODE_DIGITS] digits is refused before any work starts.
     */
    fun connect(typed: String) {
        val entering = _ui.value as? PairUi.EnteringCode ?: return
        val device = entering.device
        val code = Pairing.digitsOnly(typed)
        if (code.length != Pairing.CODE_DIGITS) {
            set(entering.copy(error = app.getString(R.string.pair_code_length)))
            tell(PairOutcome.FAILURE)
            return
        }
        set(PairUi.Checking(device, connecting = true, found = entering.found))
        launchIo {
            try {
                val r = PairJoiner.join(app, device, code, opened = ::joiningOver) {
                    set(PairUi.Checking(device, connecting = false, found = entering.found))
                }
                if (!takeKey { PairJoiner.apply(app, r) }) return@launchIo
                runService()
                finish(offering = false, app.getString(R.string.pair_join_done, r.name), PairOutcome.SUCCESS)
            } catch (e: Exception) {
                Logger.i("pairing: $e" + (e.cause?.let { ", caused by $it" } ?: ""))
                set(entering.copy(error = failureText(e)))
                tell(PairOutcome.FAILURE)
            }
        }
    }

    private fun joiningOver(s: Socket) {
        val late = synchronized(lock) {
            joining = s
            closed
        }
        if (late) s.close()
    }

    /**
     * Saves a new key with `save`, unless the session is over.
     *
     * @return false when it is, and nothing was saved
     */
    private fun takeKey(save: () -> Unit): Boolean = unlessClosed {
        save()
        // Before the sheet can go: otherwise the next Apply would save the old key back over this one.
        events.keyChanged()
    }

    /**
     * Runs `save`, which writes the settings file and tells of it, unless the session is over. In one step
     * with [close], so that a user who leaves has either kept the old settings or been told of the new ones.
     * The main thread closes, so it can wait here for one write of the file, which is worth never leaving
     * that in doubt.
     *
     * @return false when the session is over, and nothing was saved
     */
    private fun unlessClosed(save: () -> Unit): Boolean {
        synchronized(lock) {
            if (closed) return false
            save()
            return true
        }
    }

    /**
     * Gets the service running on the key just saved. The system may refuse a start once the user has gone to
     * another app. The key is in the file all the same, so that is no failure of the pairing.
     */
    private fun runService() {
        try {
            ServiceControl(app).startOrReload()
        } catch (e: Exception) {
            Logger.w("pairing: the key is saved, but the service cannot be started now: $e")
        }
    }

    // ------------------------------------------------------------------ lifetime

    /** Ends the session. Idempotent, and safe from any thread. */
    fun close() {
        val p: PairProvider?
        val s: Socket?
        synchronized(lock) {
            if (closed) return
            closed = true
            p = provider
            provider = null
            s = joining
        }
        job?.cancel()
        _ask.value?.answer?.complete(false)
        _ask.value = null
        p?.close()
        // The read that waits for the other device does not hear of the job's end.
        try {
            s?.close()
        } catch (ignored: IOException) {
        }
    }

    /**
     * The sheet's wording for a failed join. Anything that is not a [PairFailure] keeps its own
     * message: it is rare, and the log has the rest.
     */
    private fun failureText(e: Exception): String = when (e) {
        is PairFailure.OtherVersion -> app.getString(R.string.pair_other_version)
        is PairFailure.NotOffering -> app.getString(R.string.pair_not_offering)
        is PairFailure.WrongCode -> app.getString(R.string.pair_wrong_code)
        is PairFailure.Unreachable -> app.getString(R.string.pair_unreachable)
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun finish(offering: Boolean, message: String, outcome: PairOutcome?) {
        set(PairUi.Finished(offering, message))
        if (outcome != null) tell(outcome)
    }

    private fun tell(outcome: PairOutcome) {
        if (isClosed()) return
        val _ = _outcomes.tryEmit(outcome)
    }

    private fun set(ui: PairUi) {
        if (!isClosed()) _ui.value = ui
    }

    private fun update(f: (PairUi) -> PairUi) {
        if (!isClosed()) _ui.value = f(_ui.value)
    }

    private fun launchIo(block: suspend CoroutineScope.() -> Unit) {
        job = scope.launch(Dispatchers.IO, block = block)
    }

    private companion object {
        const val BROWSE_MS = 4_000L
    }
}

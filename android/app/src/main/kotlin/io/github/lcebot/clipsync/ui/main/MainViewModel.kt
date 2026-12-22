package io.github.lcebot.clipsync.ui.main

import android.app.Application
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.config.ConfigChecks
import io.github.lcebot.clipsync.config.ConfigFile
import io.github.lcebot.clipsync.config.ConfigRefused
import io.github.lcebot.clipsync.config.Setting
import io.github.lcebot.clipsync.service.ServiceControl
import io.github.lcebot.clipsync.service.Status
import io.github.lcebot.clipsync.ui.common.dirChanges
import io.github.lcebot.clipsync.ui.log.LogState
import io.github.lcebot.clipsync.ui.settings.SaveProblem
import io.github.lcebot.clipsync.ui.settings.SettingsRules
import io.github.lcebot.clipsync.ui.settings.SettingsState
import io.github.lcebot.clipsync.ui.status.StatusRepository
import io.github.lcebot.clipsync.ui.status.StatusUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingCommand
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Properties

/** Something to tell the user in a snackbar. */
class UiMessage(@StringRes val text: Int, vararg val args: Any)

/**
 * The main screen's state and everything it does to the service and the config file.
 *
 * Anything that has to see two surfaces at once lives here: the status that both the chip and the
 * sheet show, the state machine the service switch follows, and the form that Apply saves.
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val service = ServiceControl(app)
    private val repository = StatusRepository(app)

    val settings = SettingsState()
    val log = LogState()

    /**
     * Whether the first reads are in: the form holds the file's values and [status] the service's
     * real state. Both are read off the main thread, and the screen is not shown before they are in,
     * so it never opens on a placeholder and then animates away from it.
     */
    var ready by mutableStateOf(false)
        private set

    /**
     * Whether the first-run choice should be offered, decided by the same first read as [ready]:
     * without a key, nothing else works at all.
     */
    var firstRun = false
        private set

    private val _actions = MutableStateFlow(ActionState())
    val actions: StateFlow<ActionState> = _actions.asStateFlow()

    private val _status = MutableStateFlow(StatusUi.Initial)

    /**
     * One status for the whole screen, so the chip and an open sheet can never disagree. Every read
     * also advances the action state machine, whose timeout is measured on the same clock.
     *
     * Read once before the screen is shown, then watched while the screen collects it, plus a few
     * seconds so a rotation does not restart the file watch.
     */
    val status: StateFlow<StatusUi> = _status.asStateFlow()

    private val messageChannel = Channel<UiMessage>(Channel.BUFFERED)
    val messages: Flow<UiMessage> = messageChannel.receiveAsFlow()

    init {
        viewModelScope.launch {
            val (values, first, noKey) = withContext(Dispatchers.IO) {
                val raw = ConfigFile.raw(getApplication())
                Triple(SettingsRules.load(raw), repository.read(), ConfigChecks.checkPsk(Setting.PSK.text(raw)) != null)
            }
            settings.load(values)
            publish(first)
            firstRun = noKey
            ready = true
            // Watched on the rule a stateIn with WhileSubscribed follows. Not a stateIn itself, which
            // starts from its placeholder and could not hold the read above before anyone collects.
            SharingStarted.WhileSubscribed(SHARE_GRACE_MS).command(_status.subscriptionCount).collectLatest { command ->
                if (command == SharingCommand.START) watch()
            }
        }
        // An installed but never started app is in the "stopped" state and receives no
        // BOOT_COMPLETED; opening it once and starting the service clears that.
        viewModelScope.launch(Dispatchers.IO) {
            if (!service.isAlive() && service.isAutoStartEnabled()) {
                try {
                    Config.load(app)
                    startService()
                } catch (e: RuntimeException) {
                    // An invalid config: the user fixes it on the page, and Apply starts the service,
                    // since nobody stopped it.
                }
            }
        }
    }

    /**
     * The service's status, and the key in the file, which the service rotates on its own. Both
     * until cancelled; the key is read once at the start, which covers a rotation while the screen
     * was away. Both files live in one directory, and one observer serves both, since a second
     * observer on that directory would silence the first.
     */
    private suspend fun watch() = coroutineScope {
        val changes = dirChanges(getApplication<Application>().filesDir).shareIn(this, SharingStarted.Eagerly)
        launch {
            changes.filter { it == ConfigFile.NAME }.map { }.onStart { emit(Unit) }.collect { followStoredKey() }
        }
        repository.updates(changes.filter { it == Status.FILE }.map { }).collect { publish(it) }
    }

    /** Starts the service and has the switch show it at once, wherever the start came from. */
    private fun startService() {
        service.start()
        _actions.update { it.onStartRequested(now()) }
    }

    /** Reads the status now, for a change the user has just made that the next poll would show too late. */
    fun refreshStatus() {
        viewModelScope.launch { publish(withContext(Dispatchers.IO) { repository.read() }) }
    }

    private fun publish(s: StatusUi) {
        _status.value = s
        _actions.update { it.onStatus(s.running, now()) }
    }

    /** Keeps the form's key on the file's while the user has not edited it. */
    private suspend fun followStoredKey() {
        val stored = withContext(Dispatchers.IO) { readSettings().psk }
        settings.followStoredKey(stored)
    }

    private fun readSettings() = SettingsRules.load(ConfigFile.raw(getApplication()))

    /**
     * Saves the form. A running service reloads onto it in place. One that is down starts when
     * [start] asks for it or when auto-start is on, which means nobody stopped it and it is down for
     * a reason the save may just have fixed, such as an invalid config. A service the user stopped
     * stays stopped, since only the switch undoes a stop; starting turns auto-start back on for the
     * same reason.
     *
     * The work runs in the view model's scope, so a caller that goes away, as the screen does on a
     * rotation, does not stop a save halfway.
     *
     * @return whether the form was valid and saved
     */
    suspend fun apply(start: Boolean = false): Boolean = viewModelScope.async { save(start) }.await()

    private suspend fun save(start: Boolean): Boolean {
        val values = settings.values()
        if (!SettingsRules.validate(values).ok) return false
        val app = getApplication<Application>()
        try {
            val patch = SettingsRules.toProperties(values, settings.loadedPsk)
            val (c, alive) = withContext(Dispatchers.IO) { ConfigFile.save(app, patch) to service.isAlive() }
            settings.markSaved(values)
            // An unchanged key was left out of the save, so the file may hold one the service rotated.
            followStoredKey()
            val starting = !alive && (start || service.isAutoStartEnabled())
            when {
                alive -> service.reload()
                starting -> {
                    service.setAutoStart(true)
                    startService()
                }
            }
            Logger.i(
                "config applied: " +
                    (if (c.peers.isEmpty()) "no addresses" else c.peers.joinToString(", ") + ":" + c.port) +
                    (if (c.discovery) " + discovery (browse ${c.mdnsTimeoutMs} ms)" else "") +
                    ", ${c.threads} streams, files in ${c.filesDir}",
            )
            settings.saveProblem = null
            // A start shows itself on the switch and the chip; a save or a reload has no other sign.
            if (alive) say(UiMessage(R.string.snack_applied))
            else if (!starting) say(UiMessage(R.string.snack_saved))
            return true
        } catch (e: ConfigRefused) {
            // Live validation runs the same checks, so this is a disagreement between the form and
            // Config.from; it still lands on a field the user can act on.
            settings.saveProblem = SaveProblem(e.key, e.problem)
        } catch (e: Exception) {
            saySaveFailed(e)
        }
        return false
    }

    /**
     * The user gets a sentence; the log gets the exception. A class name in a snackbar is not something
     * anyone can act on.
     */
    private fun saySaveFailed(e: Exception) {
        Logger.w("config save failed", e)
        val reason = e.message?.takeIf { it.isNotBlank() }
            ?: getApplication<Application>().getString(R.string.save_failed_generic)
        say(UiMessage(R.string.snack_save_failed, reason))
    }

    /**
     * Stops the service and keeps it stopped: auto-start goes off first, so neither a boot nor the
     * system_server watchdog brings it back behind the user's back.
     */
    fun stop() {
        service.setAutoStart(false)
        service.stop()
        _actions.update { it.onStopRequested(now()) }
        say(UiMessage(R.string.snack_stopped))
    }

    /**
     * Pairing wrote a new key and started or reloaded the service. The form takes in what pairing
     * wrote and keeps the edits not applied yet.
     */
    fun onKeyChanged() {
        service.setAutoStart(true)
        viewModelScope.launch {
            val (values, alive) = withContext(Dispatchers.IO) { readSettings() to service.isAlive() }
            settings.adoptPaired(values)
            _actions.update { it.onKeyChanged(alive, now()) }
        }
    }

    /**
     * Puts the form back to what the file holds. Read from the file rather than from the form's own
     * copy, so a revert is always to what the service runs on.
     */
    fun revert() {
        settings.saveProblem = null
        viewModelScope.launch { settings.load(withContext(Dispatchers.IO) { readSettings() }) }
    }

    /**
     * Pairing needs discovery at both ends: a device that gets the key gets no address with it. So with
     * discovery off in the file it is turned on there, and in the running service, at once. Waiting for
     * Apply would hand out a key that connects nothing. Every other edit stays unapplied.
     *
     * Both callbacks outlive the screen, which may be recreated by a rotation while this saves.
     *
     * @param begin goes on with the pairing. Told whether discovery had to be turned on, which is said out
     *              loud, never done silently
     * @param giveUp ends it, because the save failed, which has been said
     */
    fun prepareToPair(begin: (turnedOn: Boolean) -> Unit, giveUp: () -> Unit) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val turnedOn = try {
                val alive = withContext(Dispatchers.IO) {
                    if (readSettings().discovery) return@withContext null
                    val patch = Properties()
                    patch.setProperty(Setting.DISCOVERY.key, "true")
                    val _ = ConfigFile.save(app, patch)
                    service.isAlive()
                }
                if (alive != null) settings.discoveryTurnedOn()
                if (alive == true) service.reload()
                alive != null
            } catch (e: ConfigRefused) {
                // A file without a valid key, which pairing finds as well, and says.
                false
            } catch (e: Exception) {
                saySaveFailed(e)
                giveUp()
                return@launch
            }
            begin(turnedOn)
        }
    }

    fun say(message: UiMessage) {
        val _ = messageChannel.trySend(message)
    }

    private fun now() = Clock.sinceBoot()

    private companion object {
        const val SHARE_GRACE_MS = 5_000L
    }
}

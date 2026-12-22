package io.github.lcebot.clipsync.ui.pair

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

enum class PairEvent {
    /** A new key is in the config file. */
    KEY_CHANGED,

    /** Local network discovery has been turned on in the config file. */
    DISCOVERY_TURNED_ON,

    /** The sheet is gone and its session is over. */
    CLOSED,
}

/**
 * Owns the pairing session for one screen.
 *
 * In a view model and not in composition because a rotation must not end a session the user is
 * in the middle of, and must not leave one running behind a screen that no longer shows it. Here the
 * sheet's visibility IS [session], so after a rotation the same sheet comes back over the same
 * window, and the only ways a session ends are [dismiss] and [onCleared], both of which close it.
 *
 * Events go through a buffered channel rather than a shared flow, because a key that changes while
 * the activity is being recreated must still reach the screen that comes back.
 */
class PairViewModel(app: Application) : AndroidViewModel(app) {
    private val _session = MutableStateFlow<PairController?>(null)
    val session: StateFlow<PairController?> = _session.asStateFlow()

    private val eventChannel = Channel<PairEvent>(Channel.BUFFERED)

    /**
     * Whether any session of this screen has written a key. Lives as long as the view model, so a
     * rotation between pairing and closing the sheet does not forget it.
     */
    @Volatile
    var keyChanged = false
        private set
    val events: Flow<PairEvent> = eventChannel.receiveAsFlow()

    /**
     * What the user wants to pair for, until [begin] has begun it. Pairing needs local network access,
     * so the screen asks for that in between, and may be recreated while it does.
     */
    var wanted: PairGoal? = null
        private set

    /** The user wants to pair. The screen makes sure of local network access and then calls [begin]. */
    fun want(goal: PairGoal) {
        dismiss()
        wanted = goal
    }

    /**
     * Begin what is [wanted], or say in the sheet that it needs local network access when that was
     * refused; the wish stays then, for the user to grant it from there. Does nothing when nothing is
     * wanted, since the permission is also asked for on its own.
     */
    fun begin(granted: Boolean) {
        val goal = wanted ?: return
        val c = _session.value ?: open()
        if (!granted) {
            c.noLocalAccess(goal)
            return
        }
        wanted = null
        c.begin(goal)
    }

    fun dismiss() {
        wanted = null
        val c = _session.value ?: return
        _session.value = null
        c.close()
        val _ = eventChannel.trySend(PairEvent.CLOSED)
    }

    override fun onCleared() {
        _session.value?.close()
        _session.value = null
    }

    private fun open(): PairController {
        val c = PairController(getApplication(), viewModelScope, object : PairController.Events {
            override fun keyChanged() {
                this@PairViewModel.keyChanged = true
                val _ = eventChannel.trySend(PairEvent.KEY_CHANGED)
            }

            override fun discoveryTurnedOn() {
                val _ = eventChannel.trySend(PairEvent.DISCOVERY_TURNED_ON)
            }
        })
        _session.value = c
        return c
    }
}

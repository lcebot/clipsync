package io.github.lcebot.clipsync.ui.welcome

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.lcebot.clipsync.ui.common.LocalNetworkAccess
import io.github.lcebot.clipsync.ui.pair.PairGoal
import io.github.lcebot.clipsync.ui.pair.PairSheetHost
import io.github.lcebot.clipsync.ui.pair.PairViewModel
import io.github.lcebot.clipsync.ui.theme.ClipSyncTheme
import io.github.lcebot.clipsync.ui.theme.drawEdgeToEdge
import kotlinx.coroutines.launch

/**
 * The first-run choice for a device with no key: take one from a device that has it, make one here,
 * or set everything up by hand.
 *
 * Pairing runs on this screen rather than handing the job back to Settings, so the screen closes
 * itself once a session that changed the key is over, and [EXTRA_KEY_CHANGED] tells the settings page
 * so. Setting up by hand only closes this screen, because the page behind it IS the manual setup.
 */
class WelcomeActivity : ComponentActivity() {
    private val pairing: PairViewModel by viewModels()
    private val localNetwork = LocalNetworkAccess(this) { granted -> pairing.begin(granted) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawEdgeToEdge()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Whatever the event: a key the other device was still being asked for when the sheet was
                // closed arrives after the sheet's own end.
                pairing.events.collect { _ ->
                    if (pairing.keyChanged && pairing.session.value == null) {
                        // The settings page behind treats this as pairing: auto-start back on, and
                        // its actions wait for the service to come up.
                        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_KEY_CHANGED, true))
                        finish()
                    }
                }
            }
        }

        setContent {
            ClipSyncTheme {
                WelcomeScreen(
                    onJoin = { pair(PairGoal.JOIN) },
                    onGenerate = { pair(PairGoal.GENERATE) },
                    onManual = { finish() },
                )
                PairSheetHost(pairing, onAllow = { localNetwork.request(orSettings = true) })
            }
        }
    }

    private fun pair(goal: PairGoal) {
        pairing.want(goal)
        localNetwork.request(orSettings = false)
    }

    companion object {
        const val EXTRA_KEY_CHANGED = "key_changed"
    }
}

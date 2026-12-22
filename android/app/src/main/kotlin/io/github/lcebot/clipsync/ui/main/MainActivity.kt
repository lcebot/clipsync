package io.github.lcebot.clipsync.ui.main

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.ui.common.GrantWatch
import io.github.lcebot.clipsync.ui.common.LocalNetworkAccess
import io.github.lcebot.clipsync.ui.pair.PairEvent
import io.github.lcebot.clipsync.ui.pair.PairGoal
import io.github.lcebot.clipsync.ui.pair.PairSheetHost
import io.github.lcebot.clipsync.ui.pair.PairViewModel
import io.github.lcebot.clipsync.ui.theme.ClipSyncTheme
import io.github.lcebot.clipsync.ui.theme.drawEdgeToEdge
import io.github.lcebot.clipsync.ui.welcome.WelcomeActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The launcher activity. It does only what an Activity alone can do: host the screen, launch the
 * welcome screen, reach system settings and the clipboard. State lives in [MainViewModel] and
 * [PairViewModel], so a rotation changes nothing the user can see.
 */
class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val pairing: PairViewModel by viewModels()

    /** Whether the main screen has been composed, which is when [holdFirstFrame] lets a frame through. */
    private var composed = false

    /**
     * Whether the main screen may be seen, the other condition of [holdFirstFrame]. On a first run it
     * waits until this activity stops under the welcome screen, so the welcome screen never appears
     * on top of a screen the user already saw. Its answer coming back also lets the frame through, in
     * case it closed before it covered this one.
     */
    private var decided = false

    /**
     * Pairing runs on the welcome screen too, and its answer says whether it changed the key. Without
     * a new key there is nothing to do: the form may hold edits not applied yet, and the view model
     * follows a key the service rotated by itself. Registered as a field because registration must
     * happen before the activity is started.
     */
    private val welcome = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        decided = true
        if (r.data?.getBooleanExtra(WelcomeActivity.EXTRA_KEY_CHANGED, false) == true) vm.onKeyChanged()
    }

    /** Asked for to pair, and on its own from the settings page's notice. */
    private val localNetwork = LocalNetworkAccess(this) { granted ->
        if (granted) vm.refreshStatus()
        // By itself, because what waits for the save is not to hold on to this activity.
        val session = pairing
        if (granted && session.wanted != null) {
            vm.prepareToPair(
                begin = { turnedOn ->
                    session.begin(granted = true, notice = if (turnedOn) R.string.pair_turned_discovery_on else null)
                },
                giveUp = session::dismiss,
            )
        } else {
            session.begin(granted)
        }
    }

    /**
     * The notice about battery optimisation goes as soon as the user is back from allowing it. The
     * service is not told: all that depends on it is how the relay election rates this device, which
     * waits for the next reload as a change in charge does (see [Node.freeze]), while a reload now would
     * cut the transfers short.
     */
    private val battery = GrantWatch(this, "battery", { Node.exempt(this) }) { vm.refreshStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawEdgeToEdge()
        decided = savedInstanceState != null
        // Created here because `by viewModels()` creates it at its first use, which would otherwise
        // be inside the snapshotFlow below: that block runs in a read-only snapshot, and the view
        // model's constructor fills state lists, which is a write.
        val _ = vm

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                pairing.events.collect { if (it == PairEvent.KEY_CHANGED) vm.onKeyChanged() }
            }
        }

        setContent {
            ClipSyncTheme {
                if (vm.ready) {
                    MainScreen(
                        vm = vm,
                        onPair = {
                            pairing.want(PairGoal.OFFER)
                            localNetwork.request(orSettings = false)
                        },
                        onSetup = ::openWelcome,
                        onBatteryFix = ::openBatterySettings,
                        onLocalNetworkFix = { localNetwork.request(orSettings = true) },
                        // No message of the app's own: the system confirms every clipboard write.
                        onCopy = { text ->
                            getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText("clipsync", text))
                        },
                    )
                    SideEffect { composed = true }
                }
                PairSheetHost(pairing, onAllow = { localNetwork.request(orSettings = true) })
            }
        }
        holdFirstFrame()

        // Only on a cold start: a recreate runs onCreate again while the welcome screen may already
        // be on top, and offering again would stack a second copy of it.
        if (savedInstanceState == null) {
            lifecycleScope.launch {
                val _ = snapshotFlow { vm.ready }.first { it }
                if (vm.firstRun) {
                    try {
                        openWelcome()
                        return@launch
                    } catch (e: ActivityNotFoundException) {
                        Logger.w("no welcome screen to open", e)
                    }
                }
                decided = true
            }
        }
    }

    override fun onStop() {
        super.onStop()
        decided = true
    }

    /**
     * Keeps the system's launch screen up until the main screen has been composed from the view
     * model's first reads, the way the splash screen API keeps itself up: by refusing to draw. Drawn
     * any earlier, the window would show the screen without its content, or its content on
     * placeholder values that then animate to the real ones. [composed] is set from inside the
     * composition, so a frame is let through only once the screen it draws is complete; after a
     * rotation the reads are already in, and the first frame passes at once. On a cold start it also
     * waits for [decided].
     */
    private fun holdFirstFrame() {
        val content = findViewById<View>(android.R.id.content)
        content.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!composed || !decided) return false
                content.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
    }

    private fun openWelcome() {
        welcome.launch(Intent(this, WelcomeActivity::class.java))
    }

    /**
     * The system's own exemption dialog when it can be shown, the full list otherwise: some ROMs
     * remove the direct dialog, and a button that does nothing is worse than one more tap.
     */
    private fun openBatterySettings() {
        val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(Uri.parse("package:$packageName"))
        try {
            startActivity(ask)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                Logger.w("no battery optimisation settings on this ROM", e2)
            }
        }
    }
}

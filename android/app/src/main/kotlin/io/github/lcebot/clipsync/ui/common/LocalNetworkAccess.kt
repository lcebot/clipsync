package io.github.lcebot.clipsync.ui.common

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.network.LocalNetwork
import io.github.lcebot.clipsync.service.ServiceControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * How an activity asks for [LocalNetwork] access. Held as a field, because the request has to be
 * registered before the activity is started.
 *
 * [onAnswer] also gets the answer to a request the activity was recreated under, so whatever is to
 * happen next has to be kept somewhere that survives that, such as a view model.
 */
class LocalNetworkAccess(private val activity: ComponentActivity, private val onAnswer: (granted: Boolean) -> Unit) {
    private var orSettings = false

    /** The system would have asked the user to reconsider, so the dialog it shows is really shown. */
    private var askable = false

    /** The last answer was no. */
    private var refused = false

    private val launcher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refused = !granted
        if (granted) {
            tellService()
        } else if (orSettings && !askable && !mayAsk()) {
            // After a second refusal the system answers without showing its dialog, and only the app's
            // own page in system settings can grant the permission. That it showed none is told by the
            // rationale, which there is neither before nor after; the second refusal itself has one before.
            openAppDetails()
        }
        onAnswer(granted)
    }

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                // Back from system settings, where it was granted after all.
                if (!refused || !LocalNetwork.granted(activity)) return
                refused = false
                tellService()
                onAnswer(true)
            }
        })
    }

    private fun mayAsk(): Boolean = activity.shouldShowRequestPermissionRationale(LocalNetwork.PERMISSION)

    /**
     * Ask, or answer at once when access is granted already.
     *
     * @param orSettings the user asked for the permission itself, so where the system refuses without
     *                   asking, take them to the page that can grant it
     */
    fun request(orSettings: Boolean) {
        if (LocalNetwork.granted(activity)) {
            onAnswer(true)
            return
        }
        this.orSettings = orSettings
        askable = mayAsk()
        launcher.launch(LocalNetwork.PERMISSION)
    }

    /** A running service advertises and looks around from now on, rather than from its next look at the network. */
    private fun tellService() {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val service = ServiceControl(activity)
            if (service.isAlive()) service.reload()
        }
    }

    private fun openAppDetails() {
        try {
            activity.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:${activity.packageName}")),
            )
        } catch (e: Exception) {
            Logger.w("no app details page on this ROM", e)
        }
    }
}

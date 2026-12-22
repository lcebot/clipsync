package io.github.lcebot.clipsync.ui.common

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Notices that the user has allowed something only the system can ask for, by the time they are back at
 * the activity. Held as a field, so that it watches from the activity's creation on.
 *
 * It compares what [granted] says each time the activity comes to the front with what it said before,
 * so it does not matter which dialog or page of the system gave the grant, nor whether the app sent the user
 * there. In front rather than started, because the system's dialogs cover an activity without stopping it.
 *
 * What it last saw goes into the activity's saved state: a rotation or a change of theme or font size while
 * a page of the system is in front recreates the activity as the user comes back.
 *
 * @param key names this watch in the saved state, so every watch of one activity needs a key of its own
 */
internal class GrantWatch(
    activity: ComponentActivity,
    key: String,
    private val granted: () -> Boolean,
    private val onGranted: () -> Unit,
) {
    private var had = true

    init {
        val saved = activity.savedStateRegistry
        saved.registerSavedStateProvider(key) { Bundle().apply { putBoolean(key, had) } }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                had = saved.consumeRestoredStateForKey(key)?.getBoolean(key) ?: granted()
            }

            override fun onResume(owner: LifecycleOwner) {
                val _ = look()
            }
        })
    }

    /**
     * Looks now, for an answer that comes before the activity is in front again.
     *
     * @return whether it was granted since the last look, which [onGranted] has been told then
     */
    fun look(): Boolean {
        val has = granted()
        val news = has && !had
        had = has
        if (news) onGranted()
        return news
    }
}

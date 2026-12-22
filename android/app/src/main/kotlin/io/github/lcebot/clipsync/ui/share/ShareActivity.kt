package io.github.lcebot.clipsync.ui.share

import android.app.ComponentCaller
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import io.github.lcebot.clipsync.ui.theme.ClipSyncTheme
import io.github.lcebot.clipsync.ui.theme.drawEdgeToEdge
import kotlinx.coroutines.launch

/**
 * "Copy to ClipSync" in the system's share and open-with lists: whatever was shared goes onto the
 * clipboard, and from there to the other devices as any copy does.
 *
 * It runs in the sync service's process, so the sheet and the service share the one clip being
 * handed over and the one count of its progress. Sent to the background, it stays alive behind the
 * app it came from rather than finishing, because the read grant on what was shared lasts only as
 * long as this activity does, and the files may still be being copied.
 *
 * Any app can start it with any URI, while the files are read as this app and end up on the
 * clipboard, where the app in front can read them. So a share counts only when whoever sent it may
 * read those files itself, see [mayRead]; otherwise a share naming this app's own files would hand
 * out the key.
 */
class ShareActivity : ComponentActivity() {
    private var mine = 0L

    /** The sheet is sliding away into the background, and [leave] follows once it has. */
    private var sliding = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawEdgeToEdge()
        mine = savedInstanceState?.getLong(KEY_ID) ?: 0L
        if (mine == 0L) {
            val uris = urisOf(intent)
            if (uris.isEmpty()) {
                // Text shared on its own is a copy of that text, which the clipboard sync already
                // handles; the system shows that it was copied.
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                if (text != null) {
                    getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText(null, text))
                }
                finish()
                return
            }
            val caller = initialCaller
            mine = ShareJob.start(applicationContext, uris) { mayRead(applicationContext, caller, it) }
        }

        // Watched from creation to destruction, not only while in front: a copy finishing in the
        // background ends this activity as much as one finishing in view. One that finishes as the sheet
        // slides away is left to [leave], so that the slide is not cut short.
        lifecycleScope.launch {
            ShareJob.state.collect { ui ->
                if (ShareJob.id != mine || (ShareJob.background && ui.done() && !sliding)) finish()
            }
        }

        setContent {
            ClipSyncTheme {
                ShareSheet(
                    onAnswer = ShareJob::answer,
                    onCancel = ShareJob::cancel,
                    onBackground = {
                        sliding = true
                        ShareJob.toBackground()
                    },
                    onClosed = {
                        // A copy under way carries on behind; closing anything before it is a no.
                        val ui = ShareJob.state.value
                        if (ShareJob.id != mine || ui is ShareJob.Ui.Copying || ui.done()) leave()
                        else {
                            ShareJob.cancel()
                            finish()
                        }
                    },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_ID, mine)
    }

    /** A sheet that a finger caught as it slid away stays open, and is left once the app is out of view. */
    override fun onStop() {
        super.onStop()
        if (sliding && !isChangingConfigurations) leave()
    }

    /**
     * Leaves the copy to carry on behind the app it came from, or finishes when it has ended. A newer
     * share can start while this sheet slides away, and that one is not this activity's to touch.
     */
    private fun leave() {
        sliding = false
        if (ShareJob.id != mine || ShareJob.state.value.done()) {
            finish()
            return
        }
        ShareJob.toBackground()
        moveTaskToBack(true)
    }

    private companion object {
        const val KEY_ID = "share_id"

        /**
         * Whether the app that shared `uri` has access to it, which either of two things shows.
         *
         * This app holds a grant for it. The system issues one with a share only when the sender has
         * access itself, and what this app can read in its own right, such as the files it received,
         * does not count as one. It issues none where any app may read the URI anyway.
         *
         * Or the system says that the caller had access. That alone is not enough: before Android 17
         * QPR2 it works this out under a lock that keeps it from asking MediaStore, and then says no to
         * every `content://media` URI, which is what a gallery shares.
         *
         * A `file://` URI carries no grant, so there is nothing to tell it by, and apps share none.
         */
        fun mayRead(ctx: Context, caller: ComponentCaller, uri: Uri): Boolean {
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
            val granted = ctx.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (granted == PackageManager.PERMISSION_GRANTED) return true
            return try {
                caller.checkContentUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                        PackageManager.PERMISSION_GRANTED
            } catch (e: SecurityException) {
                false              // this app has no access either
            } catch (e: IllegalArgumentException) {
                false              // the system did not see the URI in the intent
            }
        }

        /** What was shared: one stream, several, or the document an open-with names. */
        fun urisOf(intent: Intent): List<Uri> {
            val extra = when (intent.action) {
                Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
                Intent.ACTION_SEND_MULTIPLE ->
                    IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                Intent.ACTION_VIEW -> listOfNotNull(intent.data)
                else -> emptyList()
            }
            if (extra.isNotEmpty()) return extra
            // Some apps put what they share only in the intent's clip, which is where the grant is.
            val cd = intent.clipData ?: return emptyList()
            return (0 until cd.itemCount).mapNotNull { cd.getItemAt(it).uri }
        }
    }
}

/** Nothing more will happen: the copy ended one way or another, or there is none. */
internal fun ShareJob.Ui?.done(): Boolean = when (this) {
    null, is ShareJob.Ui.Copied, is ShareJob.Ui.Local, is ShareJob.Ui.Unreadable, is ShareJob.Ui.TooMuch -> true
    is ShareJob.Ui.Copying -> stopped
    is ShareJob.Ui.Reading, is ShareJob.Ui.OverLimit, is ShareJob.Ui.SomeOver -> false
}

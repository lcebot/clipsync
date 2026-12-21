package io.github.lcebot.clipsync.ui.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
 */
class ShareActivity : ComponentActivity() {
    private var mine = 0L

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
            mine = ShareJob.start(applicationContext, uris)
        }

        // Watched from creation to destruction, not only while in front: a copy finishing in the
        // background ends this activity as much as one finishing in view.
        lifecycleScope.launch {
            ShareJob.state.collect { ui ->
                if (ShareJob.id != mine || (ShareJob.background && ui.done())) finish()
            }
        }

        setContent {
            ClipSyncTheme {
                ShareSheet(
                    onAnswer = ShareJob::answer,
                    onCancel = ShareJob::cancel,
                    onBackground = ::leave,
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

    /**
     * Leaves the copy to carry on behind the app it came from, or finishes when it has ended. A newer
     * share can start while this sheet slides away, and that one is not this activity's to touch.
     */
    private fun leave() {
        if (ShareJob.id != mine || ShareJob.state.value.done()) {
            finish()
            return
        }
        ShareJob.background = true
        moveTaskToBack(true)
    }

    private companion object {
        const val KEY_ID = "share_id"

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
    null, is ShareJob.Ui.Copied, is ShareJob.Ui.Local, is ShareJob.Ui.Unreadable -> true
    is ShareJob.Ui.Copying -> stopped
    is ShareJob.Ui.Reading, is ShareJob.Ui.OverLimit, is ShareJob.Ui.SomeOver -> false
}

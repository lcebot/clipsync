package io.github.lcebot.clipsync

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import io.github.lcebot.clipsync.ui.share.ShareActivity

/**
 * Shares made-up files with "Copy to ClipSync" as another app would, for a copy started from adb:
 * `--es files 180M,2M` makes one file of each size and opens the share sheet on them.
 */
class TestShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val spec = intent.getStringExtra("files") ?: "1M"
        Thread {
            val uris = try {
                TestFilesProvider.make(this, spec)
            } catch (e: Exception) {
                Logger.w("test hooks: cannot make $spec: $e")
                emptyList()
            }
            runOnUiThread {
                if (uris.isNotEmpty()) {
                    startActivity(Intent(this, ShareActivity::class.java)
                            .setAction(Intent.ACTION_SEND_MULTIPLE)
                            .setType("application/octet-stream")
                            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)))
                }
                finish()
            }
        }.start()
    }
}

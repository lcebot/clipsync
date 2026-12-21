package io.github.lcebot.clipsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.lcebot.clipsync.ui.share.ShareJob
import org.json.JSONArray
import org.json.JSONObject
import java.util.Properties

/**
 * Commands from adb, answered with the device's state as JSON in the broadcast's result data. Only
 * the shell can send them, as the receiver asks for DUMP. See src/hooks/README.md.
 */
class TestHooksReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val out = try {
            run(ctx, intent)
        } catch (e: Exception) {
            JSONObject().put("error", e.toString())
        }
        resultCode = 1
        resultData = out.toString()
    }

    private fun run(ctx: Context, intent: Intent): JSONObject {
        when (val cmd = intent.getStringExtra("cmd") ?: "dump") {
            "internet" -> {
                TestHooks.setInternet(ctx, intent.getStringExtra("peers").orEmpty())
                SyncService.startOrReload(ctx)
            }
            "limits" -> {
                val p = Properties()
                intent.getStringExtra("internet")?.let { p.setProperty("max_file_bytes", TestHooks.bytes(it).toString()) }
                intent.getStringExtra("lan")?.let { p.setProperty("max_file_bytes_local", TestHooks.bytes(it).toString()) }
                Config.save(ctx, p)
                SyncService.startOrReload(ctx)
            }
            "answer" -> ShareJob.answer(when (intent.getStringExtra("choice")) {
                "skip" -> ShareJob.Choice.SKIP_OVER
                "all" -> ShareJob.Choice.ALL
                else -> ShareJob.Choice.CANCEL
            })
            "background" -> ShareJob.background = true
            "reload" -> SyncService.startOrReload(ctx)
            "dump" -> Unit
            else -> return JSONObject().put("error", "unknown command $cmd")
        }
        return dump(ctx)
    }

    private fun dump(ctx: Context): JSONObject {
        val s = Status.read(ctx)
        val peers = JSONArray()
        for (p in s.peers) {
            val links = JSONArray()
            for (k in p.links) links.put(JSONObject().put("id", k.id).put("lan", k.lan).put("limit", k.limit))
            peers.put(JSONObject().put("id", p.id).put("name", p.name).put("lan", p.lan).put("limit", p.limit)
                    .put("persistent", p.persistent).put("battery", p.battery).put("links", links))
        }
        return JSONObject()
                .put("id", Node.id())
                .put("name", Node.name())
                .put("internet", TestHooks.spec())
                .put("max_file", Node.maxFile)
                .put("max_file_local", Node.maxFileLocal)
                .put("state", s.state)
                .put("peers", peers)
                .put("share", ShareJob.state.value?.toString())
                .put("progress", CopyProgress.state.value?.toString())
    }
}

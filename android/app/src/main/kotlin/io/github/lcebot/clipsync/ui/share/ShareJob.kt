package io.github.lcebot.clipsync.ui.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.SyncService
import io.github.lcebot.clipsync.base.FileGroup
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.config.Setting
import io.github.lcebot.clipsync.files.CopyProgress
import io.github.lcebot.clipsync.files.ProviderFiles
import io.github.lcebot.clipsync.service.Status
import io.github.lcebot.clipsync.sync.ClipboardBridge
import io.github.lcebot.clipsync.sync.SharedFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One copy from the share sheet, from the question about the limits to the last byte reaching the
 * last device.
 *
 * Process-wide rather than tied to the sheet, because the user may send the sheet to the background
 * and the copy has to carry on without it; the sheet only shows [state] and passes on the user's
 * answers. A newer share replaces the copy in progress.
 */
internal object ShareJob {

    /** What the sheet shows. */
    sealed interface Ui {
        /** The files are being sized, which takes a moment and asks nothing yet. */
        data class Reading(val files: Int) : Ui

        /** Over the limit of every device it could go to, or of the one limit they all share. */
        data class OverLimit(val total: Long, val limit: Long) : Ui

        /** Over the limit of some devices only; with none connected, the devices are left out. */
        data class SomeOver(val total: Long, val devices: List<Device>) : Ui

        /**
         * Copying into this app's cache and on to the devices, as one run from 0 to [total].
         * [devices] is how many it is going to, 0 when none is connected. [stopped] once the copy
         * ended short of them, because a newer clip took its place or the user called it off: there
         * is no outcome to tell, so the sheet leaves as it stands.
         */
        data class Copying(
            val files: Int,
            val devices: Int,
            val done: Long,
            val total: Long,
            val current: String?,
            val stopped: Boolean = false,
        ) : Ui

        data class Copied(val devices: Int, val files: Int) : Ui

        /** On this device's clipboard, with no device connected to take it now. */
        data class Local(val files: Int) : Ui

        data class Unreadable(val name: String) : Ui
    }

    /**
     * A device in the question, with the link the copy takes last and the smallest limit along the
     * way. [relayed] devices fetch through the device listed above them.
     */
    data class Device(val name: String, val lan: Boolean, val limit: Long, val over: Boolean, val relayed: Boolean)

    /** The answers to the limit question that go ahead with the copy; [cancel] is the one that does not. */
    enum class Choice { SKIP_OVER, ALL }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ui = MutableStateFlow<Ui?>(null)
    val state: StateFlow<Ui?> = ui

    /** Which share the state is about, so a sheet left over from an earlier one can close. */
    @Volatile var id = 0L
        private set

    /** The user sent the sheet away, so the outcome is told in a toast. */
    @Volatile var background = false

    private var job: Job? = null
    private var asked: Request? = null

    private class Request(
        val ctx: Context,
        val uris: List<Uri>,
        val names: List<String>,
        val total: Long,
        val routes: List<Routes.Route>,
        val alive: Boolean,
        val lan: Long,
        val internet: Long,
    )

    @Synchronized
    fun start(ctx: Context, uris: List<Uri>): Long {
        job?.cancel()
        asked = null
        background = false
        CopyProgress.clear()
        ui.value = Ui.Reading(uris.size)
        val mine = ++id
        job = scope.launch { size(ctx.applicationContext, uris) }
        return mine
    }

    /**
     * The user called the copy off. It stops at once, while [state] keeps what it was, for the sheet
     * to show as it slides away.
     */
    @Synchronized
    fun cancel() {
        job?.cancel()
        asked = null
        (ui.value as? Ui.Copying)?.let { ui.value = it.copy(stopped = true) }
    }

    @Synchronized
    fun answer(choice: Choice) {
        val r = asked ?: return
        asked = null
        job = scope.launch { copy(r, waived = choice == Choice.ALL) }
    }

    /**
     * Shows [next] on behalf of [job], unless that job was called off: what the sheet shows from then
     * on is not its to change. Under the lock [cancel] and [start] hold, so it cannot slip in after them.
     */
    @Synchronized
    private fun show(job: Job, next: Ui) {
        job.ensureActive()
        ui.value = next
    }

    /**
     * Size the files and decide whether to ask. With devices connected only their limits count; with
     * none, both do, since either kind may connect later and a device must never be dropped without
     * the user having chosen it.
     */
    private suspend fun size(ctx: Context, uris: List<Uri>) {
        val described = uris.map { ProviderFiles.describe(ctx, it) }
        val total = described.sumOf { Math.max(0L, it.second) }
        val p = Config.raw(ctx)
        val internet = Setting.MAX_FILE_BYTES.of(p)
        val lan = Setting.MAX_FILE_BYTES_LOCAL.of(p)
        val status = Status.read(ctx)
        val alive = status.alive()
        val peers = if (alive) status.peers else emptyList()
        val routes = Routes.plan(ctx, peers, total)
        val r = Request(ctx, uris, described.map { it.first }, total, routes, alive, lan, internet)

        val question: Ui? = if (routes.isNotEmpty()) {
            val over = routes.count { it.over }
            when {
                over == 0 -> null
                over == routes.size || routes.map { it.limit }.distinct().size == 1 ->
                    Ui.OverLimit(total, routes.maxOf { it.limit })
                else -> Ui.SomeOver(total, tree(routes))
            }
        } else when {
            total <= internet -> null
            total <= lan -> Ui.SomeOver(total, emptyList())
            else -> Ui.OverLimit(total, Math.max(lan, internet))
        }
        if (question == null) {
            copy(r, waived = false)
            return
        }
        val job = currentCoroutineContext().job
        synchronized(this) {
            show(job, question)
            asked = r
        }
    }

    /** The devices in the order the sheet lists them: each relay followed by the devices it serves. */
    private fun tree(routes: List<Routes.Route>): List<Device> {
        val out = ArrayList<Device>()
        val placed = HashSet<String?>()
        fun place(rt: Routes.Route) {
            if (!placed.add(rt.peer.session)) return
            // The last leg of a relayed copy is the relay's LAN, which is how it was chosen.
            out.add(Device(rt.peer.name ?: "?", rt.via != null || rt.peer.lan, rt.limit, rt.over, rt.via != null))
            for (c in routes) if (c.via != null && c.via == rt.peer.session) place(c)
        }
        for (rt in routes) if (rt.via == null || routes.none { it.peer.session == rt.via }) place(rt)
        // Whatever a loop in stale rosters left out still gets a row.
        for (rt in routes) place(rt)
        return out
    }

    /** Copy the files into this app's cache, put them on the clipboard, and follow them out. */
    private suspend fun copy(r: Request, waived: Boolean) {
        val ctx = r.ctx
        val going = r.routes.count { waived || !it.over }
        // While the files are copied here and while they go out are one run, so the bar fills once:
        // the two halves of it, when there is anywhere for them to go.
        val halves = if (going > 0) 2 else 1
        val job = currentCoroutineContext().job
        val clipboard = ctx.getSystemService(ClipboardManager::class.java)
        var unreadable = ""
        // Null once a file turned out unreadable: all of them go, or none.
        val shared = SharedFiles.begin(ctx).use { files ->
            var done = 0L
            var shown = 0L
            for ((i, uri) in r.uris.withIndex()) {
                val name = r.names[i]
                show(job, Ui.Copying(r.uris.size, going, done / halves, r.total, name))
                try {
                    files.copy(uri, name, ProviderFiles.mimeOf(ctx, uri, name)) { n ->
                        job.ensureActive()
                        done += n
                        val now = System.nanoTime()
                        if (now - shown > FRAME_NS) {
                            shown = now
                            show(job, Ui.Copying(r.uris.size, going, done / halves, Math.max(r.total, done), name))
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Logger.w("share: cannot read $name: $e")
                    unreadable = name
                    return@use null
                }
            }
            val refs = try {
                files.finish()
            } catch (e: Exception) {
                Logger.w("share: cannot keep the copies: $e")
                unreadable = r.names[0]
                return@use null
            }
            // First file first: an app that pastes a single item takes that one.
            val cd = ClipData.newUri(ctx.contentResolver, refs[0].name, refs[0].uri)
            for (f in refs.drop(1)) cd.addItem(ctx.contentResolver, ClipData.Item(f.uri))
            // Published before the clipboard holds the clip, so the service's listener can never meet
            // the clip without knowing it is a share: it would read and hash the files again, and drop
            // the user's answer about the limits. Before the import closes as well, since from here on
            // this is what keeps the files.
            ClipboardBridge.Shared(refs, waived, cd).also { ClipboardBridge.shared = it }
        }
        if (shared == null) {
            end(ctx, Ui.Unreadable(unreadable))
            return
        }
        val refs = shared.refs
        val total = refs.sumOf { it.size }
        val cd = shared.clip
        withContext(Dispatchers.Main) { clipboard?.setPrimaryClip(cd) }
        // Read back for the system's stamp, which lets the clipboard code tell this delivery from the
        // listener's; only an app in front may read, so a sheet already sent away keeps its own.
        val held = try { clipboard?.primaryClip } catch (e: Exception) { null }
        if (held != null) shared.clip = held
        // The id the copy goes out under: a single file is offered as itself, several as a group.
        val sha = if (refs.size == 1) refs[0].sha256 else FileGroup.idOf(refs.map { it.sha256 })

        if (!r.alive) {
            // No service to let go of the shares before this one, and none that uses them.
            SharedFiles.sweep(ctx) { emptySet() }
            end(ctx, Ui.Local(refs.size))
            return
        }
        try {
            ctx.startService(Intent(ctx, SyncService::class.java)
                    .setAction(SyncService.ACTION_CLIP).putExtra(SyncService.EXTRA_SHARE, true))
        } catch (e: Exception) {
            // The service's own clipboard listener still sees the clip; this only makes it prompt.
            Logger.i("share: could not hand the clip to the service: $e")
        }
        val start = withTimeoutOrNull(HANDOFF_MS) { CopyProgress.state.filterNotNull().first { it.sha == sha } }
        if (start == null) {
            end(ctx, Ui.Local(refs.size))
            return
        }
        var last = start
        val _ = CopyProgress.state.takeWhile { it?.sha == sha }.filterNotNull().firstOrNull { s ->
            last = s
            val running = s.outcome == CopyProgress.Outcome.RUNNING
            if (running) {
                // Of all the files, the way the bar counts them: a content that is in the share twice
                // travels once, so the devices need fewer bytes than were copied here.
                val done = if (s.total > 0) (s.done.toDouble() / s.total * total).toLong() else total
                val sent = if (halves == 2) (total + done) / 2 else done
                show(job, Ui.Copying(refs.size, s.devices, sent, total, s.current))
            }
            !running
        }
        if (last.outcome != CopyProgress.Outcome.DONE) {
            // A newer clip took over, and may be in the progress already without this one having been
            // seen to end. The user who copied it knows, so this one goes without a word or a toast.
            (ui.value as? Ui.Copying)?.let { show(job, it.copy(stopped = true)) }
            return
        }
        end(ctx, if (last.devices == 0) Ui.Local(refs.size) else Ui.Copied(last.devices, refs.size))
    }

    private suspend fun end(ctx: Context, outcome: Ui) {
        show(currentCoroutineContext().job, outcome)
        if (!background) return
        val text = when (outcome) {
            is Ui.Copied -> ctx.getString(R.string.share_line,
                    ctx.resources.getQuantityString(R.plurals.share_copied, outcome.devices, outcome.devices),
                    ctx.resources.getQuantityString(R.plurals.share_files, outcome.files, outcome.files))
            is Ui.Local -> ctx.getString(R.string.share_local_title)
            is Ui.Unreadable -> ctx.getString(R.string.share_unreadable_body, outcome.name)
            else -> return
        }
        withContext(Dispatchers.Main) { Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show() }
    }

    /** How often the bar moves while copying here: about a frame, so a fast copy is not a flood. */
    private const val FRAME_NS = 16_000_000L

    /**
     * How long the service may take to pick the clip up before the sheet stops waiting for it and
     * says it is on this device. Normally a moment; the clip still goes out whenever it is taken.
     */
    private const val HANDOFF_MS = 10_000L
}

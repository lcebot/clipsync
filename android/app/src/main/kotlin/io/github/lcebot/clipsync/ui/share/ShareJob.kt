package io.github.lcebot.clipsync.ui.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.SyncService
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.FileGroup
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.ConfigFile
import io.github.lcebot.clipsync.config.Setting
import io.github.lcebot.clipsync.files.CopyProgress
import io.github.lcebot.clipsync.files.ProviderFiles
import io.github.lcebot.clipsync.service.Status
import io.github.lcebot.clipsync.sync.ClipboardBridge
import io.github.lcebot.clipsync.sync.SharedFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
 * One copy from the share sheet, from sizing the files to the last byte reaching the last device.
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
        data class OverLimit(val total: Amount, val limit: Amount) : Ui

        /** Over the limit of some devices only; with none connected, the devices are left out. */
        data class SomeOver(val total: Amount, val devices: List<Device>) : Ui

        /**
         * Over [Amount.MOST], which nobody can lift. [cut] when the copying stopped there, so that what it
         * comes to in all is not known.
         */
        data class TooMuch(val total: Amount, val cut: Boolean = false) : Ui

        /**
         * Copying into this app's cache and on to the devices, as one run from 0 to [total].
         * While an app has not said how large its file is, or was wrong about it, [total] is 0 and [done]
         * what has been copied here.
         * [devices] is how many it is going to, 0 when none is connected. [stopped] once the copy
         * ended short of them, because a newer clip took its place: there is no outcome to tell, so
         * the sheet leaves as it stands.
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
    data class Device(val name: String, val lan: Boolean, val limit: Amount, val relayed: Boolean)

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
        private set

    private var job: Job? = null

    /** The question on screen, waiting for its answer. */
    private var asked: CompletableDeferred<Choice>? = null

    /** Where a copy of [total] can go, as things stand. */
    private class Plan(
        val total: Amount,
        val routes: List<Routes.Route>,
        val alive: Boolean,
        val lan: Amount,
        val internet: Amount,
    ) {
        /** Whom the limits keep the copy from: devices, or kinds of link while no device is connected. */
        val refused: Set<String?> =
            if (routes.isNotEmpty()) routes.filter { it.over }.mapTo(HashSet()) { it.peer.device }
            else setOfNotNull("lan".takeIf { !total.within(lan) }, "internet".takeIf { !total.within(internet) })
    }

    /** `mayRead` tells whether the app that shared a URI may read it itself. Asked off the main thread. */
    @Synchronized
    fun start(ctx: Context, uris: List<Uri>, mayRead: (Uri) -> Boolean): Long {
        job?.cancel()
        asked = null
        background = false
        CopyProgress.clear()
        ui.value = Ui.Reading(uris.size)
        val mine = ++id
        val app = ctx.applicationContext
        job = scope.launch {
            try {
                run(app, uris, mayRead)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // A provider or the system can fail in ways nothing below expects. Uncaught here it would
                // take the process with it, and the sync service runs in the same one.
                Logger.w("share: failed", e)
                end(app, Ui.Unreadable(nameOf(uris[0])))
            }
        }
        return mine
    }

    /** The user called the copy off, and the sheet is gone. */
    @Synchronized
    fun cancel() {
        job?.cancel()
        asked = null
    }

    @Synchronized
    fun answer(choice: Choice) {
        asked?.complete(choice)
        asked = null
    }

    /** The sheet goes behind the app it came from, where it can ask nothing any more. */
    @Synchronized
    fun toBackground() {
        background = true
        answer(Choice.SKIP_OVER)
    }

    /**
     * Put `question` to the user and wait for the answer. With the sheet in the background nobody would
     * see it, and the limits hold.
     */
    private suspend fun ask(question: Ui): Choice {
        val job = currentCoroutineContext().job
        val answer = CompletableDeferred<Choice>()
        synchronized(this) {
            if (background) return Choice.SKIP_OVER
            show(job, question)
            asked = answer
        }
        return answer.await()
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

    /** Size the files, ask about the limits if need be, and copy. */
    private suspend fun run(ctx: Context, uris: List<Uri>, mayRead: (Uri) -> Boolean) {
        // Before anything is asked about each of them.
        if (uris.size > Amount.MOST.files) {
            end(ctx, Ui.TooMuch(Amount(0, uris.size)))
            return
        }
        val foreign = uris.firstOrNull { !mayRead(it) }
        if (foreign != null) {
            Logger.w("share: refused, the app that shared $foreign may not read it itself")
            end(ctx, Ui.Unreadable(nameOf(foreign)))
            return
        }
        val described = uris.map { ProviderFiles.describe(ctx, it) }
        val total = Amount(described.sumOf { Math.max(0L, it.second) }, uris.size)
        if (!total.within(Amount.MOST)) {
            end(ctx, Ui.TooMuch(total))
            return
        }
        val p = planFor(ctx, total)
        val waived = question(p)?.let { ask(it) } == Choice.ALL
        copy(ctx, uris, described.map { it.first }, p, sized = described.all { it.second >= 0 }, waived)
    }

    /** What to call a file whose provider is not to be asked. */
    private fun nameOf(uri: Uri): String = uri.lastPathSegment?.substringAfterLast('/') ?: "?"

    private fun planFor(ctx: Context, total: Amount): Plan {
        val p = ConfigFile.raw(ctx)
        val status = Status.read(ctx)
        val alive = status.alive()
        val peers = if (alive) status.peers else emptyList()
        val files = Setting.MAX_FILES.of(p)
        return Plan(total, Routes.plan(ctx, peers, total), alive, Amount(Setting.MAX_FILE_BYTES_LOCAL.of(p), files),
                Amount(Setting.MAX_FILE_BYTES.of(p), files))
    }

    /**
     * What to ask about the limits, or null when the copy is within all of them. With devices connected
     * only their limits count; with none, both do, since either kind may connect later and a device must
     * never be dropped without the user having chosen it.
     */
    private fun question(p: Plan): Ui? = if (p.routes.isNotEmpty()) {
        val over = p.routes.count { it.over }
        when {
            over == 0 -> null
            over == p.routes.size || p.routes.map { it.limit }.distinct().size == 1 ->
                Ui.OverLimit(p.total, inTheWay(p.total, p.routes.map { it.limit }))
            else -> Ui.SomeOver(p.total, tree(p.routes))
        }
    } else when {
        p.total.within(p.internet) -> null
        p.total.within(p.lan) -> Ui.SomeOver(p.total, emptyList())
        else -> Ui.OverLimit(p.total, inTheWay(p.total, listOf(p.lan, p.internet)))
    }

    /**
     * The one limit to name when a copy is over all of `limits`: the most that any of them takes.
     *
     * A copy can be within that and still go nowhere, too many files for one device and too large for
     * another. Then it is the largest of those it is over, of either kind.
     */
    private fun inTheWay(total: Amount, limits: List<Amount>): Amount {
        val most = Amount(limits.maxOf { it.bytes }, limits.maxOf { it.files })
        if (!total.within(most)) return most
        return Amount(limits.map { it.bytes }.filter { it < total.bytes }.maxOrNull() ?: most.bytes,
                limits.map { it.files }.filter { it < total.files }.maxOrNull() ?: most.files)
    }

    /** The devices in the order the sheet lists them: each relay followed by the devices it serves. */
    private fun tree(routes: List<Routes.Route>): List<Device> {
        val out = ArrayList<Device>()
        val placed = HashSet<String?>()
        fun place(rt: Routes.Route) {
            if (!placed.add(rt.peer.device)) return
            // The last leg of a relayed copy is the relay's LAN, which is how it was chosen.
            out.add(Device(rt.peer.name ?: "?", rt.via != null || rt.peer.lan, rt.limit, rt.via != null))
            for (c in routes) if (c.via != null && c.via == rt.peer.device) place(c)
        }
        for (rt in routes) if (rt.via == null || routes.none { it.peer.device == rt.via }) place(rt)
        // Whatever a loop in stale rosters left out still gets a row.
        for (rt in routes) place(rt)
        return out
    }

    /** Copy the files into this app's cache, put them on the clipboard, and follow them out. */
    private suspend fun copy(ctx: Context, uris: List<Uri>, names: List<String>, planned: Plan, sized: Boolean,
                             agreed: Boolean) {
        var plan = planned
        var waived = agreed
        var going = plan.routes.count { waived || !it.over }
        // While the files are copied here and while they go out are one run, so the bar fills once:
        // the two halves of it, when there is anywhere for them to go. Otherwise the copying here is all of
        // it, and the bar stays full for a device that connects before that is done.
        var halves = if (going > 0) 2 else 1
        val job = currentCoroutineContext().job
        val clipboard = ctx.getSystemService(ClipboardManager::class.java)
        var failure: Ui? = null
        // Null once there is a failure: all of them go, or none.
        val shared = SharedFiles.begin(ctx).use { files ->
            var done = 0L
            var shown = 0L
            fun moving(name: String) =
                if (sized && done <= plan.total.bytes) Ui.Copying(uris.size, going, done / halves, plan.total.bytes, name)
                else Ui.Copying(uris.size, going, done, 0, name)
            for ((i, uri) in uris.withIndex()) {
                val name = names[i]
                show(job, moving(name))
                try {
                    files.copy(uri, name, ProviderFiles.mimeOf(ctx, uri, name)) { n ->
                        job.ensureActive()
                        done += n
                        // No later than this, because a file of unknown size may fill the storage.
                        if (done > Amount.MOST.bytes) throw ProviderFiles.TooLarge(name, Amount.MOST.bytes)
                        val now = Clock.sinceBoot()
                        if (now - shown > FRAME_MS) {
                            shown = now
                            show(job, moving(name))
                        }
                    }
                } catch (e: ProviderFiles.TooLarge) {
                    failure = Ui.TooMuch(Amount(done, uris.size), cut = true)
                    return@use null
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Logger.w("share: cannot read $name: $e")
                    failure = Ui.Unreadable(name)
                    return@use null
                }
            }
            // An app that shares a file may not say how large it is, or be wrong about it. The copies
            // tell, and when they are kept from anyone the user has not been asked about, ask now.
            // Before the copies are kept, so that calling it off here leaves nothing behind.
            val copied = Amount(files.bytes, uris.size)
            if (!waived && copied != plan.total) {
                val real = planFor(ctx, copied)
                if (!plan.refused.containsAll(real.refused)) waived = question(real)?.let { ask(it) } == Choice.ALL
                plan = real
                going = plan.routes.count { waived || !it.over }
                // A bar that has shown the copying here as all of it does not go back to half.
                halves = if (going > 0 && !(sized && halves == 1)) 2 else 1
            }
            show(job, Ui.Copying(uris.size, going, done / halves, copied.bytes, names.last()))
            val refs = try {
                files.finish()
            } catch (e: Exception) {
                Logger.w("share: cannot keep the copies: $e")
                failure = Ui.Unreadable(names[0])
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
            end(ctx, failure ?: Ui.Unreadable(names[0]))
            return
        }
        val refs = shared.refs
        val total = refs.sumOf { it.size }
        val cd = shared.clip
        var placed = false
        try {
            withContext(Dispatchers.Main) {
                clipboard?.setPrimaryClip(cd)
                placed = true
            }
        } finally {
            // Refused by the system, or called off before it was asked. The service would otherwise take the
            // share for a clip that is on the clipboard when it next starts, and send it.
            if (!placed && ClipboardBridge.shared === shared) ClipboardBridge.shared = null
        }
        // Read back for the system's stamp, which lets the clipboard code tell this delivery from the
        // listener's; only an app in front may read, so a sheet already sent away keeps its own.
        val held = try { clipboard?.primaryClip } catch (e: Exception) { null }
        if (held != null) shared.clip = held
        // The id the copy goes out under: a single file is offered as itself, several as a group.
        val sha = if (refs.size == 1) refs[0].sha256 else FileGroup.idOf(refs.map { it.sha256 })

        if (!plan.alive) {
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
        val here = total / halves
        var reached = here
        val _ = CopyProgress.state.takeWhile { it?.sha == sha }.filterNotNull().firstOrNull { s ->
            last = s
            val running = s.outcome == CopyProgress.Outcome.RUNNING
            if (running) {
                // Of all the files, the way the bar counts them: a content that is in the share twice
                // travels once, so the devices need fewer bytes than were copied here.
                val share = if (s.total > 0) s.done.toDouble() / s.total else 1.0
                // The average falls when the device that has the most goes away, and the bar waits for the others.
                reached = maxOf(reached, here + ((total - here) * share).toLong())
                show(job, Ui.Copying(refs.size, s.devices, reached, total, s.current))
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
            is Ui.TooMuch -> ctx.getString(overTitle(outcome.total, Amount.MOST))
            else -> return
        }
        withContext(Dispatchers.Main) { Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show() }
    }

    /** How often the bar moves while copying here: about a frame, so a fast copy is not a flood. */
    private const val FRAME_MS = 16L

    /**
     * How long the service may take to pick the clip up before the sheet stops waiting for it and
     * says it is on this device. Normally a moment; the clip still goes out whenever it is taken.
     */
    private const val HANDOFF_MS = 10_000L
}

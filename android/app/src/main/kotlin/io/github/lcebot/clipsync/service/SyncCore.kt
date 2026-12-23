@file:Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")

package io.github.lcebot.clipsync.service

import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.os.PowerManager
import io.github.lcebot.clipsync.base.Clip
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.files.FileCache
import io.github.lcebot.clipsync.files.FileTimer
import io.github.lcebot.clipsync.network.ActivityClock
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.KeyRotation
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.security.TrustList
import io.github.lcebot.clipsync.sync.ClipboardBridge
import io.github.lcebot.clipsync.sync.FileExchange
import io.github.lcebot.clipsync.sync.FrameRouter
import io.github.lcebot.clipsync.sync.HeldFiles
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Everything that runs while the service does, on a configuration that is valid: the parts, assembled in
 * one go, and what starts, reloads and stops them.
 *
 * Each subject lives behind an explicit interface back to this class rather than a reach into its fields:
 *
 * - [ClipboardBridge]: what this device holds, and what it is still trying to hand to its
 *   peers;
 * - [FileExchange]: OFFER/WANT/CHUNK and everything that serves or receives a file,
 *   including `RelayWaits` and `RelayServing`, which it owns;
 * - [PeerRegistry]: the live link to each peer, the rosters they report, and letting a peer go;
 * - [KeyRotation]: the key schedule, and agreeing on it with every peer;
 * - [StatusPublisher]: what the UI is told, and when it is worth telling it again;
 * - [NetworkWatch]: which network the device is on, and when that changes;
 * - [Listener]: the listening socket and its advertisement on the LAN;
 * - [Discovery]: the targets and the LAN browse, with one [Dialer] per target that has its own
 *   back-off;
 * - [FrameRouter]: which of them a frame on a control connection is for;
 * - [Heartbeat]: the PINGs, and the end of a link whose peer takes nothing any more;
 * - [SleepKeeper]: when the links are closed once the screen is off;
 * - [Sessions]: every link from its first frame to its end, whichever end opened it;
 * - [Link]: one session.
 *
 * What remains here is the one thing that is genuinely per-device because the device has exactly one of
 * it, which is its screen, and what follows from a change of network or of the settings.
 *
 * **The order.** Each part is declared after those it is handed, because properties initialise in the order
 * they are written. Two parts that need each other are a real cycle, and one of them then asks for the
 * other through its `Host`, when it needs it.
 *
 * **The lock.** The parts share exactly one, [lock], held here and handed to [ClipboardBridge] and
 * [Discovery] at construction, because the two halves of what it guards are one invariant: a
 * dialer sleeps on this monitor until there is work, and "is there work" is a question about whom
 * the current clip is still owed to. [FileExchange] and what it owns do not take it at all, because
 * every clipboard question they have goes through a method of ClipboardBridge or its PendingClip that
 * takes it for them, so there is no lock ordering to get wrong; the other parts have no clipboard question to ask.
 *
 * @param initial the configuration to begin on, which [reload] replaces
 */
internal class SyncCore(private val service: Service, initial: Config) {
    private companion object {
        /** How this device looks for peers, for one line of log: the two switches and what they hold. */
        fun targets(cfg: Config): String {
            val sb = StringBuilder()
            if (!cfg.peers.isEmpty()) sb.append(cfg.peers.joinToString(", ")).append(":").append(cfg.port)
            else sb.append("no addresses listed")
            if (cfg.discovery) sb.append(" + discovery (browse ").append(cfg.mdnsTimeoutMs).append(" ms)")
            return sb.toString()
        }

        /**
         * How often the retention settings are applied to the received files. Receiving one applies
         * them too; this is for the device that receives none for days.
         */
        const val PRUNE_MS = 3_600_000L
    }

    @Volatile
    private var cfg: Config = initial
    @Volatile
    private var running = true
    @Volatile
    private var screenOn = true

    /**
     * The device's one monitor.
     *
     * It guards two things that are really one: the clipboard state in [ClipboardBridge],
     * and the gate every [Dialer] sleeps on. The gate's condition reads the pending clip,
     * so publishing a clip and waking the diallers has to happen under the same monitor or a dialler
     * can go to sleep a microsecond before the work it was waiting for appears. That is why it is
     * created here and passed in rather than living inside the clipboard: the sleeper is on this
     * side of the boundary and the condition is on the other.
     */
    private val lock = Any()
    private val clipboard = checkNotNull(service.getSystemService(ClipboardManager::class.java)) { "no ClipboardManager" }
    private val power = checkNotNull(service.getSystemService(PowerManager::class.java)) { "no PowerManager" }

    // ------------------------------------------------------------------ threads

    // The clipboard listener runs on the main thread; reading a 10 MB image there would freeze
    // MainActivity, so the work is handed to a single worker (serialised: order is preserved)
    private val clipWorker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        val t = Thread(r, "clipsync-clip")
        t.isDaemon = true
        t
    }

    /**
     * What must not run on the caller's thread, which is the main one or the heartbeat's: starting over
     * on a new configuration, and what writes or deletes files. Daemon, so none of it can keep the
     * process alive.
     */
    private val worker: ExecutorService = Executors.newCachedThreadPool { r ->
        val t = Thread(r, "clipsync-worker")
        t.isDaemon = true
        t
    }

    /** Where delayed file work runs; see [FileTimer]. */
    private val fileTimer = FileTimer()

    // ------------------------------------------------------------------ the parts

    /** When something last moved between this device and any peer. */
    private val activity = ActivityClock()

    private val network: NetworkWatch = NetworkWatch(service, object : NetworkWatch.Host {
        override fun moved() {
            // Our advertisement belongs to the network it was registered on. Without this, a
            // phone that changes Wi-Fi goes on browsing successfully and is never found by
            // anybody again: no exception, no log line, nothing to notice.
            listener.republish("after a network change")
        }

        override fun changed() {
            discovery.resetBackoff()   // a new network is a new chance for every target at once
            // A different network is a different LAN with different peers on it, so what was
            // discovered on the old one is not merely stale, it is about somewhere else. Before the
            // links are dropped, so that one still being opened there is not kept either.
            discovery.forget()
            sessions.close()           // a session bound to the old network is dead anyway
            discovery.rebrowse()
            wake()
            status.refresh()           // no link may end or come up here to say that there is a network
        }

        override fun lost(n: Network) {
            // Only the links that were on it. With several links, "the network went" and "this
            // connection is dead" are different statements, and a link riding a network that is
            // still up has no reason to be torn down. Sockets are bound to the network they were
            // dialled on (LinkConnection.network), which is what makes the question answerable at all.
            //
            // Forget first, so that a link still being opened there is not kept once it is up. Publish
            // last: "no network" beside a peer list that is about to be emptied lists dead peers as live
            // to a sheet opened in that window.
            discovery.forget()     // that LAN's peers are not reachable from wherever we are next
            sessions.close(n)
            status.refresh()
        }
    })

    /** The facts about the device that every part reads, implemented once. */
    private val device = object : DeviceState {
        override fun config(): Config { return cfg }

        override fun isRunning(): Boolean { return running }

        override fun isScreenOn(): Boolean { return screenOn }

        override fun hasNetwork(): Boolean { return network.hasNetwork }
    }

    private val peers = PeerRegistry({ cfg }, ::peerGone)

    /** A function, because an initialiser may not name a property that is declared after it. */
    private fun peerGone(pid: String) { sessions.peerGone(pid) }

    private val status = StatusPublisher(service, peers, device, object : StatusPublisher.Host {
        override fun relayingCount(): Int { return files.relayServing.relayingCount() }

        override fun dialers(): List<Dialer> { return discovery.snapshotDialers() }

        override fun foundNone(): Boolean = discovery.foundNone
    })

    /** Which devices have connected with which key; see [TrustList]. */
    private val trust = TrustList.of(service)

    private val keys = KeyRotation(service, device, object : KeyRotation.Host {
        override fun adopt(cfg: Config) { this@SyncCore.cfg = cfg }

        override fun links(): Iterable<Link> { return peers.links() }
    })

    private val cache = FileCache(service, fileTimer)

    /** What this device holds on its clipboard, and what it still owes its peers. */
    private val clip: ClipboardBridge = ClipboardBridge(service, clipboard, lock, device, peers, object : ClipboardBridge.Host {
        override fun supersede(except: Set<String>) { files.supersede(except) }

        override fun wake() { this@SyncCore.wake() }

        override fun reaches(l: Link, content: Content): Boolean { return files.reaches(l, content) }

        override fun stopOlder(clip: Clip) { files.stopOlder(clip) }

        override fun clipReplaced() { files.sweepSoon() }
    })

    /** OFFER/WANT/CHUNK, and the relay coordination that rides on them. */
    private val files: FileExchange =
        FileExchange(service, HeldFiles(service, cache, clip, fileTimer), clip, device, peers, activity, fileTimer) {
            background { status.refresh() }      // it writes a file, and this can be the thread of a link
        }

    /** Which part each control frame is for. */
    private val frames = FrameRouter(clip, files, peers, keys, status::refresh)

    /** Closes the links once the screen is off and nothing moves. */
    private val sleep = SleepKeeper(service, device, peers, activity, object : SleepKeeper.Host {
        override fun outstanding(): FileExchange.Outstanding { return files.outstanding() }

        override fun sleeping() { cache.save() }
    })

    /** Every link from its first frame to its end. */
    private val sessions: Sessions = Sessions(service, device, peers, activity, clip, files, frames, keys, trust, sleep,
            object : Sessions.Host {
        override val discovery: Discovery get() = this@SyncCore.discovery

        override fun refreshStatus() { status.refresh() }
    })

    private val listener: Listener = Listener(service, sessions.server, device)

    private val discovery: Discovery = Discovery(service, lock, peers, sessions.owner, device,
            object : Discovery.Host {
        override fun onLan(): Boolean { return network.onLan }

        override fun activeNetwork(): Network? { return network.active() }

        override fun advertiseIfAllowed() { listener.advertiseIfAllowed() }

        override fun worthWaking(peer: String?): Boolean { return clip.pending.worthWaking(peer) }

        override fun teardown(l: Link) { sessions.end(l) }

        override fun refreshStatus() { status.refresh() }
    })

    private val heartbeat = Heartbeat(device, peers, object : Heartbeat.Host {
        /** On [Clock.sinceBoot]. */
        private var nextPrune = 0L

        override fun onLan(): Boolean { return network.onLan }

        override fun frozen() { status.noteFrozen() }

        override fun beat() {
            // Here rather than where the window lapses, because nothing runs there: the window
            // lapsing is the *absence* of an event. The heartbeat notices within one interval, in
            // practice on the first tick after the phone wakes, which is when someone is there to read
            // the log.
            clip.pending.reportStale()
            status.refresh()
            background(keys::checkRotation)
            val now = Clock.sinceBoot()
            if (now >= nextPrune) {
                nextPrune = now + PRUNE_MS
                background { files.prune() }
            }
        }
    })

    // ------------------------------------------------------------------ from start to stop

    fun start() {
        // In the background, as everything here that may write a file, because this is the main thread, on
        // which the share sheet draws.
        background {
            trust.prune(cfg.keys)
            keys.recordKeyAge()
        }
        startupReport()

        clipboard.addPrimaryClipChangedListener(clipListener)
        // A share that came in while the service was not running yet: it is the newest clip.
        takeShared()
        // What an earlier process left. Off the main thread, because deleting a large file takes a while.
        clipWorker.execute(files::sweepShares)

        val f = IntentFilter()
        f.addAction(Intent.ACTION_SCREEN_ON)
        f.addAction(Intent.ACTION_SCREEN_OFF)
        service.registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)   // system broadcasts only
        screenOn = power.isInteractive

        network.start()
        discovery.syncDialers()
        listener.start()
        heartbeat.start()
        discovery.startBrowsing()
        background { status.refresh() }
        // root: whitelist + app-ops + standby bucket, so vendor battery managers leave us alone
        val ka = Thread({ Logger.i(Root.keepAlive(service.packageName)) }, "clipsync-root")
        ka.isDaemon = true
        ka.start()
        Logger.i("service started, " + targets(cfg))
    }

    fun stop() {
        running = false
        clipboard.removePrimaryClipChangedListener(clipListener)
        service.unregisterReceiver(screenReceiver)
        network.stop()
        discovery.cancelDialers()
        listener.stop()
        sessions.close()
        heartbeat.stop()
        discovery.stopBrowsing()
        synchronized(lock) { (lock as Object).notifyAll() }
        status.set(Status.State.STOPPED)
        Logger.i("service stopped")
        clipWorker.shutdownNow()
        worker.shutdownNow()
        fileTimer.shutdown()
        cache.save()
    }

    /**
     * Read the configuration again and run on it; an invalid one leaves this one in use.
     *
     * In the background, because it waits for its turn and for the key schedule, and deletes files, and the
     * caller is on the main thread.
     */
    fun reload() = background(this::startOver)

    /** One [startOver] at a time: two reloads close together would undo each other's half of it. */
    private val startingOver = Any()

    /**
     * Drop everything that runs on the configuration as it was, and begin again on the one that is stored.
     * The peers of a transfer that is cut short are told before the links are closed.
     */
    private fun startOver() {
        synchronized(startingOver) {
            try {
                keys.reload()
            } catch (e: RuntimeException) {
                Logger.w("reload: invalid config, keeping the old one (" + e.message + ")")
                return
            }
            Node.freeze(service, cfg.relayOptOut)
            Node.setLimits(cfg)
            Logger.i("config reloaded: " + targets(cfg) +
                    ", " + cfg.threads + " streams, files in " + cfg.filesDir)
            // A key typed in or paired since the last read replaces the schedule the lists belong to.
            trust.prune(cfg.keys)
            files.abortAll("configuration changed")
            // The limits may be exactly what just changed, so a clip already reported as stuck
            // deserves to be judged again rather than stay silently written off.
            clip.pending.forgetStaleReport()
            discovery.forget()
            sessions.finish()                // the dialers reconnect with the new settings
            discovery.syncDialers()          // ... and the set of targets may itself have changed
            listener.start()       // the port or the discovery switch may have changed too
            // The service may have been stopped since this was queued, and have closed its listener
            // before the line above opened another.
            if (!running) listener.stop()
            discovery.rebrowse()
            wake()
            files.prune()                    // the retention settings may have changed as well
        }
    }

    /**
     * One line at startup saying what this run is actually configured to do.
     *
     * Every setting named here is one that fails quietly when it is wrong: a key whose age is
     * being re-guessed at each launch never rotates, a ring that silently lost a member starts
     * refusing peers, discovery being off looks exactly like a network problem, and a files
     * directory that has grown past its budget looks exactly like a transfer bug. None of them
     * raise anything. Printing them costs one line and turns "it does not work" into a question
     * with an answer. The Windows service prints the same line for the same reason.
     */
    private fun startupReport() {
        val s = cfg.keys
        val age: Long = if (s.psk.isEmpty()) 0L else Math.max(0L, Clock.timeOfDay() - s.since)
        val b = StringBuilder("config: ")
        b.append(if (s.psk.isEmpty()) "no key (not paired)" else "key " + Node.shortKey(s.psk) +
                " age " + (age / 3_600_000) + "h" + (age / 60_000 % 60) + "m")
        b.append(", rotate ").append(if (cfg.rotate) "on" else "off")
        if (!s.next.isEmpty()) b.append(", next ").append(Node.shortKey(s.next))
        b.append(", ring ").append(s.accepted().size).append(" key(s)")
        b.append("; listening :").append(cfg.port)
        b.append(", data_out true")           // this end always opens its own data connections
        b.append(", discovery ").append(if (cfg.discovery) "browse+advertise" else "off")
        b.append(", direct ").append(if (cfg.direct) "on" else "off")
        val used = cache.usage()
        b.append("; files ").append(used[1]).append(" / ").append(used[0] / (1024 * 1024)).append(" MB")
        b.append(", keep ").append(cfg.keepHours).append("h")
        b.append(if (cfg.keepMaxBytes > 0) " / " + cfg.keepMaxBytes / (1024 * 1024) + " MB" else " / unlimited")
        Logger.i(b.toString())
    }

    // ------------------------------------------------------------------ the clipboard

    /** A clip the system_server hook pushed. */
    fun clipPushed(cd: ClipData) = onClipWorker { clip.handleClip(cd, "push") }

    /** Hand the clip the share sheet put on the clipboard to the clipboard code, if there is one. */
    fun takeShared() {
        val sh = ClipboardBridge.shared ?: return
        if (sh.taken.get()) return
        onClipWorker { clip.handleClip(sh.clip, ClipboardBridge.SOURCE_SHARE) }
    }

    /** Read the clipboard itself: it changed, or holds a clip too big for the hook to push. */
    fun readClipboard() = onClipWorker(clip::readLocalClip)

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { readClipboard() }

    /** Run `work` on [clipWorker], unless the service is shutting down. */
    private fun onClipWorker(work: () -> Unit) {
        try {
            clipWorker.execute(work)
        } catch (ignored: java.util.concurrent.RejectedExecutionException) {
        }
    }

    // ------------------------------------------------------------------ the screen, and waking up

    private val screenReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (Intent.ACTION_SCREEN_ON == i.action) {
                screenOn = true
                // Like a network arriving: the user picking the phone up is a real new chance, and
                // without this a target that had climbed to a 60 s back-off makes them wait it out
                // while they are looking at the screen. wake() alone cannot do it, because it notifies
                // the gate, deliberately not the back-off.
                discovery.resetBackoff()
                discovery.rebrowse()   // the LAN may be a different one since the screen went off
                wake()
                background { status.refresh() }      // it writes a file, and this is the main thread
            } else if (Intent.ACTION_SCREEN_OFF == i.action) {
                screenOn = false
                sleep.fallAsleep()
                // Also when there is no link whose end would say so.
                background { status.refresh() }
            }
        }
    }

    private fun wake() {
        synchronized(lock) {
            (lock as Object).notifyAll()
        }
        // Every live link, not the one: a clip has to reach every peer. Each decides for itself
        // whether it has already sent this one, so calling them all is safe however often it happens.
        //
        // On each link's own thread: this is called on the main one from the screen receiver.
        for (l in peers.links()) l.deliverSoon()
    }

    /** Run `work` on [worker], unless the service is shutting down. */
    private fun background(work: () -> Unit) {
        try {
            worker.execute(work)
        } catch (ignored: java.util.concurrent.RejectedExecutionException) {
        }
    }
}

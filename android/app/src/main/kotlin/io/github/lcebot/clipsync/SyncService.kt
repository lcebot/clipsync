@file:Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")

package io.github.lcebot.clipsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import io.github.lcebot.clipsync.base.Clip
import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.files.CopyProgress
import io.github.lcebot.clipsync.files.FileCache
import io.github.lcebot.clipsync.files.FileTimer
import io.github.lcebot.clipsync.network.ActivityClock
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Introduction
import io.github.lcebot.clipsync.network.KeyRotation
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.network.SecureChannel
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.security.TrustList
import io.github.lcebot.clipsync.service.Discovery
import io.github.lcebot.clipsync.service.Heartbeat
import io.github.lcebot.clipsync.service.Root
import io.github.lcebot.clipsync.service.Server
import io.github.lcebot.clipsync.service.ServiceControl
import io.github.lcebot.clipsync.service.SleepKeeper
import io.github.lcebot.clipsync.service.Status
import io.github.lcebot.clipsync.service.StatusPublisher
import io.github.lcebot.clipsync.sync.ClipboardBridge
import io.github.lcebot.clipsync.sync.FileExchange
import io.github.lcebot.clipsync.sync.FrameRouter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Foreground service (specialUse) that keeps one connection to each peer while the screen is on.
 * Clipboard access in background works because Entry hooks ClipboardService in system_server.
 *
 * **What is left in here, and what is not.** Each subject lives behind an explicit interface
 * back to this class rather than a reach into its fields:
 *
 * - [ClipboardBridge]: what this device holds, and what it is still trying to hand to its
 *   peers;
 * - [FileExchange]: OFFER/WANT/CHUNK and everything that serves or receives a file,
 *   including `RelayWaits` and `RelayServing`, which it owns;
 * - [PeerRegistry]: the live link to each peer, the rosters they report, and letting a peer go;
 * - [KeyRotation]: the key schedule, and agreeing on it with every peer;
 * - [StatusPublisher]: what the UI is told, and when it is worth telling it again;
 * - [Discovery]: the listening socket, the LAN browse and advertisement, and one
 *   [Discovery.Dialer] per target with its own back-off;
 * - [FrameRouter]: which of them a frame on a control connection is for;
 * - [Heartbeat]: the PINGs, and the end of a link whose peer takes nothing any more;
 * - [SleepKeeper]: when the links are closed once the screen is off;
 * - [Link]: one session.
 *
 * What remains is the service itself: the Android lifecycle, the assembly of those parts, the
 * things that are genuinely per-device because the device has exactly one of them, which are its
 * network and its screen; and the end of a link, which most of the parts have a stake in.
 *
 * **The packages.** `base`, `config`, `security`, `network`, `files`, `sync` and `service`, each of which
 * imports only from those before it. This class stays outside them, because the system and the Xposed
 * module know it by name.
 *
 * **The lock.** The parts share exactly one, [lock], held here and handed to [ClipboardBridge] and
 * [Discovery] at construction, because the two halves of what it guards are one invariant: a
 * dialer sleeps on this monitor until there is work, and "is there work" is a question about the
 * clipboard's pending slot. [FileExchange] and what it owns do not take it at all, because
 * every clipboard question they have goes through a ClipboardBridge method that takes it for them,
 * so there is no lock ordering to get wrong; the other parts have no clipboard question to ask.
 */
class SyncService : Service() {
    companion object {
        private const val CHANNEL = "clipsync"

        /** How this device looks for peers, for one line of log: the two switches and what they hold. */
        private fun targets(cfg: Config): String {
            val sb = StringBuilder()
            if (!cfg.peers.isEmpty()) sb.append(cfg.peers.joinToString(", ")).append(":").append(cfg.port)
            else sb.append("no addresses listed")
            if (cfg.discovery) sb.append(" + discovery (browse ").append(cfg.mdnsTimeoutMs).append(" ms)")
            return sb.toString()
        }

        /** Clips pushed by the system_server hook (xposed.Entry): the ClipData rides in the intent. */
        const val ACTION_CLIP = "io.github.lcebot.clipsync.CLIP"

        /** On ACTION_CLIP: the clip is the one [ClipboardBridge.shared] holds, from the share sheet. */
        const val EXTRA_SHARE = "share"

        /** Re-read files/clipsync.conf and reconnect, in place (no service restart, no process churn). */
        const val ACTION_RELOAD = "io.github.lcebot.clipsync.RELOAD"

        /**
         * Does this link survive the loss of `gone`?
         *
         * Only if it is demonstrably on another network. A link whose network is unknown is closed
         * with the rest, because the failure that costs something here is keeping a dead link, which
         * looks connected until a read times out ninety seconds later, and not closing a live one,
         * which costs a reconnect.
         */
        private fun spared(l: Link, gone: Network?): Boolean {
            val on = l.connection().network
            return gone != null && on != null && gone != on
        }

        /**
         * How often the retention settings are applied to the received files. Receiving one applies
         * them too; this is for the device that receives none for days.
         */
        private const val PRUNE_MS = 3_600_000L
    }

    /**
     * How many files this device is actually relaying, for the UI's "Relay (n)".
     *
     * Guarded, because the status is written once before the parts are assembled: an invalid
     * configuration is reported and the service stops before [files] exists.
     */
    private fun relayingCount(): Int {
        return if (!::files.isInitialized) 0 else files.relayServing.relayingCount()
    }

    @Volatile
    private lateinit var cfg: Config
    private lateinit var cache: FileCache
    private lateinit var clipboard: ClipboardManager
    private lateinit var power: PowerManager
    private lateinit var connectivity: ConnectivityManager

    /** What this device holds on its clipboard, and what it still owes its peers. */
    private lateinit var clip: ClipboardBridge
    /** OFFER/WANT/CHUNK, and the relay coordination that rides on them. */
    private lateinit var files: FileExchange
    /** Which part each control frame is for. */
    private lateinit var frames: FrameRouter

    /** Where delayed file work runs; see [FileTimer]. */
    private val fileTimer = FileTimer()

    /** When something last moved between this device and any peer. */
    private val activity = ActivityClock()

    /**
     * The device's one monitor.
     *
     * It guards two things that are really one: the clipboard state in [ClipboardBridge],
     * and the gate every [Discovery.Dialer] sleeps on. The gate's condition reads the pending clip,
     * so publishing a clip and waking the diallers has to happen under the same monitor or a dialler
     * can go to sleep a microsecond before the work it was waiting for appears. That is why it is
     * created here and passed in rather than living inside the clipboard: the sleeper is on this
     * side of the boundary and the condition is on the other.
     */
    private val lock = Any()
    @Volatile
    private var running = true
    private var started = false
    @Volatile
    private var screenOn = true
    @Volatile
    private var hasNetwork = true  // default network validated (internet) or at least present
    @Volatile
    private var onLan = false      // active network is Wi-Fi or Ethernet

    // ------------------------------------------------------------------ lifecycle
    override fun onCreate() {
        super.onCreate()
        // First line of every run. The session is per-process (see Node), so this line is what ties
        // every later "connected" line to the run it belongs to. The identity is loaded here, before
        // anything that publishes the status or opens a connection asks for it.
        val me = Node.identity(this)
        Logger.i("ClipSync " + Node.name() + ", session " + Node.shortId(Node.session()) +
                ", device " + Node.shortId(me.device) + " (protocol " + Wire.PROTOCOL_VERSION + ")")
        startForegroundQuiet()             // must happen promptly after startForegroundService()
        try {
            cfg = Config.load(this)
            Node.freeze(this, cfg.relayOptOut)
            Node.setLimits(cfg)
        } catch (e: RuntimeException) {
            Logger.w("invalid config: " + e.message + "; open the app and fix it")
            status.set(Status.State.STOPPED, "invalid config")
            disableAutoStart()
            stopSelf()
            return
        }
        started = true
        trust.prune(cfg.keys)
        keys.recordKeyAge()
        cache = FileCache(this)
        startupReport()
        clipboard = getSystemService(ClipboardManager::class.java)
                ?: throw NullPointerException("ClipboardManager")
        power = getSystemService(PowerManager::class.java)
                ?: throw NullPointerException("PowerManager")
        connectivity = getSystemService(ConnectivityManager::class.java)
                ?: throw NullPointerException("ConnectivityManager")

        // Assembled before the clipboard listener is registered, because the listener's first fire
        // goes straight into ClipboardBridge.
        clip = ClipboardBridge(this, clipboard, lock, device, peers, clipHost)
        files = FileExchange(this, cache, clip, device, peers, activity, fileTimer)
        frames = FrameRouter(clip, files, peers, keys, status::refresh)

        clipboard.addPrimaryClipChangedListener(clipListener)
        // A share that came in while the service was not running yet: it is the newest clip.
        takeShared()
        // What an earlier process left. Off the main thread, because deleting a large file takes a while.
        clipWorker.execute(files::sweepShares)

        val f = IntentFilter()
        f.addAction(Intent.ACTION_SCREEN_ON)
        f.addAction(Intent.ACTION_SCREEN_OFF)
        registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)   // system broadcasts only
        screenOn = power.isInteractive

        // The handle is seeded here, before the callback exists, and that ordering is the whole
        // point. registerDefaultNetworkCallback delivers the current network immediately, so an
        // unseeded netHandle (0) would make that first delivery look like a network change and
        // trigger a re-advertisement on top of the one startListening() just made. NsdManager's
        // unregister is asynchronous, so the two registrations would race, mDNS would resolve the
        // name collision by suffixing, and the device would end up advertising as both "NAME" and
        // "NAME (2)", finding both, building a dialer for each, and recognising itself twice.
        val active = connectivity.activeNetwork
        netHandle = if (active == null) 0 else active.networkHandle
        readNetwork(connectivity.getNetworkCapabilities(active))
        connectivity.registerDefaultNetworkCallback(netCallback)

        discovery.syncDialers()
        discovery.startListening()
        heartbeat.start()
        discovery.startBrowsing()
        status.set(Status.State.CONNECTING)
        // root: whitelist + app-ops + standby bucket, so vendor battery managers leave us alone
        val ka = Thread({ Logger.i(Root.keepAlive(packageName)) }, "clipsync-root")
        ka.isDaemon = true
        ka.start()
        Logger.i("service started, " + targets(cfg))
    }

    /**
     * Break the restart loop an unusable configuration would otherwise put the device in.
     *
     * Stopping ourselves is not enough. The xposed watchdog (see `xposed.Common`) polls
     * "is auto-start wanted and is the service not running?" every minute, and "wanted" means only
     * that the [BootReceiver] component is enabled; it has no way to know that the last start
     * died on its own configuration. So an invalid config would give a process launch once a poll,
     * forever, with nothing but the log to say why.
     *
     * Disabling the component is the one signal the watchdog does read, and it is the same switch
     * the Stop button uses, so the state is not a new one: the app shows auto-start off, and Apply
     * turns it back on once the configuration parses. Never called for a runtime failure, only for
     * a configuration that cannot start, which is exactly the case a retry cannot fix.
     */
    private fun disableAutoStart() {
        try {
            ServiceControl(this).setAutoStart(false)
            Logger.i("auto-start disabled so the watchdog stops relaunching us; Apply re-enables it")
        } catch (e: RuntimeException) {
            Logger.w("could not disable auto-start: $e")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (started && intent != null && ACTION_RELOAD == intent.action) {
            reload()
            return START_STICKY
        }
        // the hook uses plain startService(): no startForeground obligation
        if (started && intent != null && ACTION_CLIP == intent.action) {
            val cd: ClipData? = intent.clipData
            try {
                if (intent.getBooleanExtra(EXTRA_SHARE, false)) takeShared()
                else if (cd != null) clipWorker.execute { clip.handleClip(cd, "push") }
                else if (intent.getBooleanExtra("fetch", false)) {
                    clipWorker.execute(clip::readLocalClip)   // clip too big for binder
                }
            } catch (ignored: java.util.concurrent.RejectedExecutionException) {
            }
        }
        return START_STICKY
    }

    /** Hand the clip the share sheet put on the clipboard to the clipboard code, if there is one. */
    private fun takeShared() {
        val sh = ClipboardBridge.shared ?: return
        if (sh.taken.get()) return
        try {
            clipWorker.execute { clip.handleClip(sh.clip, ClipboardBridge.SOURCE_SHARE) }
        } catch (ignored: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun reload() {
        try {
            keys.reload()
        } catch (e: RuntimeException) {
            Logger.w("reload: invalid config, keeping the old one (" + e.message + ")")
            return
        }
        Node.freeze(this, cfg.relayOptOut)
        Node.setLimits(cfg)
        Logger.i("config reloaded: " + targets(cfg) +
                ", " + cfg.threads + " streams, files in " + cfg.filesDir)
        background(this::startOver)
    }

    /** One [startOver] at a time: two reloads close together would undo each other's half of it. */
    private val startingOver = Any()

    /**
     * Drop everything that runs on the configuration as it was, and begin again on [cfg].
     *
     * In the background, because it waits for its turn and deletes files, and [reload] is on the main
     * thread. The peers of a transfer that is cut short are told before the links are closed.
     */
    private fun startOver() {
        synchronized(startingOver) {
            // A key typed in or paired since the last read replaces the schedule the lists belong to.
            trust.prune(cfg.keys)
            files.abortAll("configuration changed")
            // The size limits may be exactly what just changed, so a clip already reported as stuck
            // deserves to be judged again rather than stay silently written off.
            clip.forgetStaleReport()
            discovery.forget()
            closeLinks(null, Link::finish)   // the dialers reconnect with the new settings
            discovery.syncDialers()          // ... and the set of targets may itself have changed
            discovery.startListening()       // the port or the discovery switch may have changed too
            // The service may have been stopped since this was queued, and have closed its listener
            // before the line above opened another.
            if (!running) discovery.stopListening()
            discovery.rebrowse()
            wake()
            files.prune()                    // the retention settings may have changed as well
        }
    }

    override fun onDestroy() {
        running = false
        if (started) {
            clipboard.removePrimaryClipChangedListener(clipListener)
            unregisterReceiver(screenReceiver)
            try { connectivity.unregisterNetworkCallback(netCallback) } catch (ignored: Exception) {}
            discovery.cancelDialers()
            discovery.stopListening()
            dropConnection()
            heartbeat.stop()
            discovery.stopBrowsing()
            synchronized(lock) { (lock as Object).notifyAll() }
            status.set(Status.State.STOPPED)
            Logger.i("service stopped")
        }
        clipWorker.shutdownNow()
        worker.shutdownNow()
        fileTimer.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    private fun startForegroundQuiet() {
        val nm = getSystemService(NotificationManager::class.java)
                ?: throw NullPointerException("NotificationManager")
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "ClipSync", NotificationManager.IMPORTANCE_LOW))
        // startForeground needs one, so it gets the least that is valid: a channel and a small icon.
        // Without the notification permission, which the app does not ask for, it is not shown.
        val n: Notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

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
                status.refresh()
            } else if (Intent.ACTION_SCREEN_OFF == i.action) {
                screenOn = false
                sleep.fallAsleep()
                // Also when there is no link whose end would say so, and off the main thread.
                background { status.refresh() }
            }
        }
    }

    // ------------------------------------------------------------------ network state
    /** Derive hasNetwork/onLan from the default network; returns true if the LAN-ness changed. */
    private fun readNetwork(nc: NetworkCapabilities?): Boolean {
        val lan = nc != null && (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        val net = nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val changed = lan != onLan || net != hasNetwork
        onLan = lan
        hasNetwork = net
        return changed
    }

    private val netCallback: ConnectivityManager.NetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, nc: NetworkCapabilities) {
            // The handle, not the capabilities: this callback fires on signal strength and on
            // metered-ness, several times a minute on a moving phone, and tearing down the mDNS
            // registration that often would make the device invisible more than it made it visible.
            // A different handle is a different network, which is the only thing that matters here.
            //
            // This fires once with the current network as soon as the callback is registered, so
            // netHandle is seeded in onCreate before that happens: an unseeded 0 would make the very
            // first delivery look like a move and trigger a duplicate advertisement.
            val handle = n.networkHandle
            val moved = handle != netHandle
            netHandle = handle
            if (moved) {
                // Our advertisement belongs to the network it was registered on. Without this, a
                // phone that changes Wi-Fi goes on browsing successfully and is never found by
                // anybody again: no exception, no log line, nothing to notice.
                discovery.republishAdvert("after a network change")
            }
            if (readNetwork(nc) || moved) {
                Logger.i("network: " + (if (onLan) "lan" else "mobile") + (if (hasNetwork) "" else " (no internet)"))
                discovery.resetBackoff()   // a new network is a new chance for every target at once
                // A different network is a different LAN with different peers on it, so what was
                // discovered on the old one is not merely stale, it is about somewhere else. Before the
                // links are dropped, so that one still being opened there is not kept either.
                discovery.forget()
                dropConnection()           // a session bound to the old network is dead anyway
                discovery.rebrowse()
                wake()
            }
        }

        override fun onLost(n: Network) {
            hasNetwork = false
            onLan = false
            Logger.i("network lost")
            // Only the links that were on it. With several links, "the network went" and "this
            // connection is dead" are different statements, and a link riding a network that is
            // still up has no reason to be torn down. Sockets are bound to the network they were
            // dialled on (LinkConnection.network), which is what makes the question answerable at all.
            //
            // Forget first, so that a link still being opened there is not kept once it is up. Publish
            // last: "no network" beside a peer list that is about to be emptied lists dead peers as live
            // to a sheet opened in that window.
            discovery.forget()     // that LAN's peers are not reachable from wherever we are next
            dropConnection(n)
            status.refresh()
        }
    }

    /** The network the links and the advertisement currently belong to; 0 before there is one. */
    @Volatile
    private var netHandle: Long = 0

    // ------------------------------------------------------------------ the clipboard's thread
    // the clipboard listener runs on the main thread; reading a 10 MB image there would freeze
    // MainActivity, so the work is handed to a single worker (serialised: order is preserved)
    private val clipWorker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        val t = Thread(r, "clipsync-clip")
        t.isDaemon = true
        t
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        try {
            clipWorker.execute(clip::readLocalClip)
        } catch (ignored: java.util.concurrent.RejectedExecutionException) {
            // service is shutting down
        }
    }

    /** What [ClipboardBridge] may ask of the device. */
    private val clipHost: ClipboardBridge.Host = object : ClipboardBridge.Host {
        override fun sendClip(l: Link, clip: Clip) { this@SyncService.sendClip(l, clip) }

        override fun supersede(except: Set<String>) { files.supersede(except) }

        override fun wake() { this@SyncService.wake() }

        override fun reaches(l: Link, size: Long, waived: Boolean): Boolean { return files.reaches(l, size, waived) }

        override fun clipReplaced() { files.sweepShares() }
    }

    /**
     * Put one clip on one link.
     *
     * Two kinds, two paths, and they diverge here rather than sharing a method that would have to
     * branch on the type twice over: text goes out whole in a CLIP frame and is compared by version,
     * a file, or each file of a group, is announced by hash in an OFFER and its bytes only move if
     * the peer answers WANT.
     */
    private fun sendClip(link: Link, c: Clip) {
        when (val content = c.content) {
            is Content.Text -> clip.sendText(link, c, content)
            is Content.File, is Content.Group -> files.offer(link, c)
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
        val age: Long = if (s.psk.isEmpty()) 0L else Math.max(0L, System.currentTimeMillis() - s.since)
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

    // ------------------------------------------------------------------ network loop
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

    /** Run `work` on [worker], unless the service is shutting down. */
    private fun background(work: () -> Unit) {
        try {
            worker.execute(work)
        } catch (ignored: java.util.concurrent.RejectedExecutionException) {
        }
    }

    /** Close every live link at once. A changed network and shutdown both mean this. */
    private fun dropConnection() {
        dropConnection(null)
    }

    /** Close the links on one network at once, or every link when `gone` is null. */
    private fun dropConnection(gone: Network?) {
        closeLinks(gone, Link::close)
    }

    /**
     * Close the links on one network, or every link when `gone` is null, each the way `close` does.
     *
     * Inbound links count as being on the network they were accepted from, which is the active
     * one at that moment, near enough, and the alternative is to leave a link the peer cannot reach
     * us on looking alive until its read times out.
     */
    private fun closeLinks(gone: Network?, close: (Link) -> Unit) {
        // Every link closed before any is released, so the roster each release() broadcasts goes
        // only to the links that stay, not to the ones about to close.
        val dropped = ArrayList<Link>()
        for (l in peers.links()) {
            if (spared(l, gone)) continue
            close(l)
            dropped.add(l)
        }
        for (l in dropped) peers.release(l)
        for (d in discovery.snapshotDialers()) {
            val l = d.live
            if (l == null || spared(l, gone)) continue
            close(l)
        }
    }

    /** What a [Link] may ask of the service: state that belongs to the device, not to a peer. */
    private val linkOwner: Link.Owner = object : Link.Owner {
        override fun onFrame(link: Link, frame: SecureChannel.Frame) {
            frames.handle(link, frame)
        }

        override fun onConnected(link: Link) {
            val c = link.connection()
            val what = (if (c.peerInfo.lan) "LAN link" else "internet link") +
                    ", file limit " + c.fileLimit(cfg) / (1024 * 1024) + " MB"
            Logger.i("connected via " + c.via + " to " + c.peer + " [" +
                    Node.shortId(c.peerInfo.session) + ", device " + Node.shortId(c.peerDevice) + "] (" + what + ")")
            // The device completed a link with this key, so the key stays open to it once it moves
            // into the ring.
            trust.record(c.matchedSecret, c.peerDevice)
            // Tell the peer our key schedule, so it can align its successor with ours. Both ends
            // send one if rotation is on; the frame is harmless either way (a peer without rotation
            // simply ignores it), so it goes out unconditionally when the schedule has anything to
            // say, which is whenever a successor exists, because that is news the peer needs
            // whether or not it is rotating itself.
            keys.sendKeys(c)
            peers.announcePeers()
            // Both halves of the handshake carry clip_ts / clip_sha, so this runs on a link we
            // dialled and on one we accepted alike, which is the point: the peer that is behind is
            // as often the one that called us as the one we called.
            clip.catchUp(link)
            status.refresh()
        }

        override fun currentClip(): Clip? { return clip.current() }

        override fun pendingClip(): Clip? { return clip.pendingClip() }

        override fun send(link: Link, clip: Clip) {
            // A file that waited while its peer copied something newer elsewhere. The two clocks are
            // known only so well right after the handshake, and a text costs next to nothing, so that
            // goes out either way and the peer compares the versions.
            if (clip.content is Content.Text || this@SyncService.clip.newsTo(link, clip)) {
                sendClip(link, clip)
                return
            }
            CopyProgress.drop(link.peerSession())
            Logger.i("not sending " + clip.content + " to " + link.connection().peerInfo.label +
                    ": it holds a newer clip")
        }

        override fun delivered(link: Link, clip: Clip) { this@SyncService.clip.releasePending(clip) }

        override fun isRunning(): Boolean { return running }

        override fun isScreenOn(): Boolean { return screenOn }

        override fun fallAsleep() { sleep.fallAsleep() }

        override fun config(): Config { return cfg }

        override fun activity(): ActivityClock { return activity }
    }

    private val serverHandler: Server.Handler = object : Server.Handler {
        override fun onControl(c: SecureChannel, who: Introduction, era: Int) { serveInbound(c, who, era) }

        override fun onData(c: SecureChannel, who: Introduction) {
            // A data connection rides on a live link: the session it names has to be one, and the
            // identity it proved has to be that link's. Server closes it on return.
            val l = peers.linkTo(who.info.session)
            if (l == null || !l.isOpen() || !l.connection().remoteStatic.contentEquals(c.remoteStatic)) {
                Logger.i("data connection from " + c.peer + " names no live link of device " +
                        Node.shortId(c.peerDevice) + ", closed")
                return
            }
            files.serving.serve(c, who)
        }

        override fun era(): Int { return discovery.era }

        override fun config(): Config { return cfg }

        override fun trust(): TrustList { return trust }

        override fun activity(): ActivityClock { return activity }
    }

    // ------------------------------------------------------------------ the parts
    // Declared after the hosts and handlers they are handed, because properties initialise in the
    // order they are written and an object handed over before its own initialiser has run is null.

    private val peers = PeerRegistry({ cfg }, { pid -> peerGone(pid) })

    /** The last link to a peer is closed and out of the registry. */
    private fun peerGone(session: String) {
        CopyProgress.drop(session)
        files.relayWaits.onPeerGone(session)
        // A target that deferred to that link may dial again.
        discovery.linkReleased(session)
    }

    /** The facts about the device that every part reads, implemented once. */
    private val device = object : DeviceState {
        override fun config(): Config { return cfg }

        override fun isRunning(): Boolean { return running }

        override fun isScreenOn(): Boolean { return screenOn }

        override fun hasNetwork(): Boolean { return hasNetwork }
    }

    /** Closes the links once the screen is off and nothing moves. */
    private val sleep = SleepKeeper(this, device, peers, activity, object : SleepKeeper.Host {
        override fun outstanding(): FileExchange.Outstanding { return files.outstanding() }
    })

    /** Which devices have connected with which key; see [TrustList]. */
    private val trust: TrustList by lazy { TrustList.of(this) }

    private val keys = KeyRotation(this, device, object : KeyRotation.Host {
        override fun adopt(cfg: Config) { this@SyncService.cfg = cfg }

        override fun links(): Iterable<Link> { return peers.links() }
    })

    private val discovery: Discovery = Discovery(this, lock, peers, serverHandler, linkOwner, device,
            object : Discovery.Host {
        override fun onLan(): Boolean { return onLan }

        override fun activeNetwork(): Network? { return connectivity.activeNetwork }

        override fun worthWaking(): Boolean { return clip.worthWaking() }

        override fun teardown(l: Link) { this@SyncService.teardown(l) }

        override fun refreshStatus() { status.refresh() }
    })

    private val status = StatusPublisher(this, peers, device, object : StatusPublisher.Host {
        override fun relayingCount(): Int { return this@SyncService.relayingCount() }

        override fun dialers(): List<Discovery.Dialer> { return discovery.snapshotDialers() }

        override fun discoveryState(): String? { return discovery.state() }
    })

    /**
     * One session with a peer that dialled us.
     *
     * The mirror of [Discovery.Dialer]'s body with everything about retrying removed, because there
     * is nothing to retry: we did not choose this link and cannot rebuild it. Past the handshake the
     * two are the same thing, using the same [Link], the same registry, and the same
     * broadcast, which is the
     * property that makes a peer a peer regardless of who reached whom.
     */
    private fun serveInbound(c: SecureChannel, who: Introduction, era: Int) {
        val l = Link.accepted(this, linkOwner, c, who)
        try {
            val winner = peers.register(l)
            if (winner != null) return      // a duplicate; register() has already said goodbye
            // Once registered, so that a change from here on finds the link and closes it.
            if (era != discovery.era) {
                Logger.i("inbound " + c.peer + ": closed, the network or the settings changed while it was connecting")
                return
            }
            l.run()
        } finally {
            teardown(l)
            status.refresh()
        }
    }

    /**
     * After a link's owner is done with it: stop whatever it was carrying, release it, and keep what
     * can be resumed.
     *
     * Called once per link, from the `finally` of the one thread that owns it, which is what makes
     * the per-link part run exactly once. Usually in this order: stop the transfers that were riding
     * this link, which puts an undelivered file back into the pending slot, then let the peer go if
     * nobody has yet. A heartbeat or a network change may have let the peer go already, before the
     * transfers here were stopped; nothing in that clean-up depends on them.
     */
    private fun teardown(l: Link) {
        l.close()
        files.linkGone(l)
        peers.release(l)
        // Stop counting this link as a waiter for anything we were relaying to it, and ask again
        // over the peer's other link for a file that was coming over this one. A release() that let
        // the peer go, here or earlier, has already walked past it, so nothing here asks it again.
        files.relayWaits.onLinkGone(l)
        files.relayServing.onLinkGone(l)
    }

    private val heartbeat = Heartbeat(device, peers, object : Heartbeat.Host {
        /** On [SystemClock.elapsedRealtime]. */
        private var nextPrune = 0L

        override fun onLan(): Boolean { return onLan }

        override fun frozen() { status.noteFrozen() }

        override fun beat() {
            // Here rather than where the window lapses, because nothing runs there: the window
            // lapsing is the *absence* of an event. The heartbeat notices within one interval, in
            // practice on the first tick after the phone wakes, which is when someone is there to read
            // the log.
            clip.reportStalePending()
            status.refresh()
            background(keys::checkRotation)
            val now = SystemClock.elapsedRealtime()
            if (now >= nextPrune) {
                nextPrune = now + PRUNE_MS
                background { files.prune() }
            }
        }
    })
}

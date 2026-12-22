package io.github.lcebot.clipsync.sync

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.PersistableBundle
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.base.Clip
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.FileGroup
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.files.CopyProgress
import io.github.lcebot.clipsync.files.ProviderFiles
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.security.Node

import org.json.JSONArray
import org.json.JSONObject

import java.nio.charset.StandardCharsets

/**
 * This device's clipboard, and the whole of what the rest of the app is allowed to know about it.
 *
 * It owns five things that are really one subject:
 *
 * - **the system clipboard**: reading a [ClipData] down to one [Content], and writing an accepted
 *   remote clip back;
 * - **telling its own writes apart**: a clip it puts there for a peer carries a mark
 *   ([FROM_PEER]), so a delivery of it back to this app is recognised by what the clipboard holds
 *   and never by which content passed through lately;
 * - **the current clip**: one [Clip], replaced as a whole, with its version;
 * - **versioning**: `(ts, from)` compared lexicographically, read into the local clock through each
 *   link's measured offset, plus the bounded seen-set that makes a clip arriving twice by two routes
 *   harmless;
 * - **the pending slot**: what this device is still trying to hand to its peers, which is
 *   also what decides whether the radio may sleep.
 *
 * **What it does not do.** It sends nothing but a text's CLIP frame, it
 * knows nothing about chunks, offers or relays, and it does not decide when to dial. It holds no
 * link state: which peer has already been given a clip is [Link]'s answer, and the pending
 * slot deliberately does not track it.
 *
 * **Locking.** The monitor is *not* this object's: it is the one `SyncService`
 * holds and every dialler waits on, passed in at construction. That is deliberate
 * and must not be "tidied" into a private lock. The gate a dialler sleeps on asks
 * `(!screenOn && !worthWaking()) || !hasNetwork`, and [worthWaking] reads the pending
 * slot, so the state in here and the condition out there are one invariant, and waking the sleeper
 * requires notifying the monitor that guards what it is waiting for. Two monitors would be two
 * chances to publish a new clip to a thread that is asleep on the other one.
 *
 * The seen-set keeps its own small monitor: it is a self-contained bounded cache with no invariant
 * shared with anything else, and taking the device lock to answer "have I seen this" would put a
 * frame-rate operation behind the clipboard. [writing] orders the writes to the system clipboard
 * alone, and is never held together with the device lock.
 */
internal class ClipboardBridge internal constructor(
    private val ctx: Context,
    private val clipboard: ClipboardManager,
    /** The device's monitor, shared with the dialler gate. See the class note on locking. */
    private val lock: Any,
    private val device: DeviceState,
    private val peers: PeerRegistry,
    private val host: Host,
) {

    /**
     * Files the share sheet has just put on the clipboard, already copied and hashed, and whether
     * the user lifted the limits for them.
     *
     * @param clip the clip as the sheet built it, until the sheet reads back the one the clipboard
     *             holds, which carries the system's stamp
     */
    internal class Shared(val refs: List<FileRef>, val waived: Boolean, @Volatile var clip: ClipData) {
        /** Taken by the first of the clip's deliveries to reach [handleClip]. */
        val taken = java.util.concurrent.atomic.AtomicBoolean(false)

        /** It is the current clip, whose files are kept as such; until then this keeps them. */
        @Volatile var adopted = false
    }

    /** What the clipboard sets off elsewhere in the service. */
    internal interface Host {
        /** Put one clip on one link: text as a CLIP frame, a file or a group as OFFERs. */
        fun sendClip(l: Link, clip: Clip)

        /**
         * A newer clip has just been captured: stop any transfer it supersedes and withdraw the
         * offers that are now about stale content. `except` is the new clip's own file hashes.
         */
        fun supersede(except: Set<String>)

        /** Notify the dialler gate and hand the new clip to every live link. */
        fun wake()

        /** May `content` go to the peer at `l`: within its link's limit, or through a relay. */
        fun reaches(l: Link, content: Content): Boolean

        /** Another clip is the current one, so what the last one kept may go. Called outside the lock. */
        fun clipReplaced()
    }

    // ------------------------------------------------------------------ the current clip
    /**
     * What this device holds, or null until the first clip. Replaced under [lock], and read without
     * it by whoever needs one consistent clip and does not mind a newer one arriving a moment later.
     *
     * The clip itself and not only its hash, so that a peer found to be behind can be given it: the
     * pending slot is released as soon as every live link has taken the clip, and so cannot be
     * relied on once a peer reconnects later. See [catchUp].
     */
    @Volatile private var current: Clip? = null

    internal fun current(): Clip? {
        return current
    }

    /** The file hashes of the current clip, which retention must not delete. */
    internal fun currentShas(): Set<String> {
        return current?.content?.files.orEmpty().mapTo(HashSet()) { it.sha256 }
    }

    /** The files of the current clip and of the one still waiting to be sent. */
    internal fun heldFiles(): List<FileRef> {
        synchronized(lock) {
            return listOfNotNull(current, pending?.clip).flatMap { it.content.files }
        }
    }

    /**
     * The last 64 `ts:from:sha256` triples seen, for duplicate suppression in any topology.
     *
     * Identical clips arriving by two routes are dropped here whatever path they took, which is
     * what makes forwarding safe in a network that is not a tree. **Files use it too**, keyed by
     * the OFFER's `seq` in place of a clip's `ts`, because without it a
     * device reconnecting and re-offering an old file could put it back on everyone's clipboard,
     * over whatever the user had copied since.
     *
     * Bounded, so the cost per incoming frame is one lookup in a small map and the memory is
     * fixed however long the process runs.
     */
    private val seenSet = object : java.util.LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Boolean>?): Boolean {
            return size > 64
        }
    }

    /**
     * Record this (version, origin, content) triple and say whether it had already been seen.
     *
     * @param version the clip's `ts` for text, the OFFER's `seq` for a file
     */
    internal fun seen(version: Long, from: String, sha: String): Boolean {
        val key = "$version:$from:$sha"
        synchronized(seenSet) {
            return seenSet.put(key, true) != null
        }
    }

    // ------------------------------------------------------------------ the pending slot
    /**
     * The newest local clip still to be delivered, or null.
     *
     * **Not consumed.** Taking the clip on the first flush would be wrong with more than one
     * peer, since the first connection to send it would take it away from the rest. Instead each link
     * records what it has delivered ([Link.hasDelivered]), so this stays put until a newer clip, from
     * here or from a peer, replaces it, and a peer that connects a minute later still gets it.
     */
    @Volatile private var pending: Pending? = null

    /** What was last let go of by [releasePending], so [requeue] can keep its [Pending.since]. */
    private var released: Pending? = null

    /** The clip already reported as stuck, so the diagnosis is one line per clip and not one per heartbeat. */
    @Volatile private var staleReported: Clip? = null

    /** The newest local clip, or null. Not consumed: every link delivers it once. */
    internal fun pendingClip(): Clip? {
        return pending?.clip
    }

    /** Is there a clip recent enough to justify waking the radio for it? See [PENDING_WAKE_MS]. */
    internal fun worthWaking(): Boolean {
        val p = pending ?: return false
        return Clock.sinceBoot() - p.since < PENDING_WAKE_MS
    }

    /**
     * The limits may be exactly what just changed, so a clip already reported as stuck
     * deserves to be judged again rather than stay silently written off. Called on reload.
     */
    internal fun forgetStaleReport() {
        staleReported = null
    }

    // ------------------------------------------------------------------ local clipboard to peers
    private var lastClipStamp: Long = -1

    internal fun readLocalClip() {
        val cd: ClipData? = try {
            clipboard.primaryClip
        } catch (t: Throwable) {
            Logger.w("clipboard listener: getPrimaryClip failed", t)
            return
        }
        if (cd == null) {
            Logger.i("clipboard listener fired but getPrimaryClip() returned null (access denied in background?)")
            return
        }
        handleClip(cd, "listener")
    }

    /**
     * Common path for the in-app listener, for clips pushed by the system_server hook, and for the
     * share sheet. A clip the share sheet put on the clipboard is recognised by its files whichever
     * of the three delivers it first, and keeps the user's answer about the limits.
     *
     * Whatever gets through is a new clip with a new version, also when this device has sent or
     * received the same content before: copying something again is the user asking for it again.
     */
    internal fun handleClip(cd: ClipData, source: String) {
        val cfg = device.config()
        try {
            if (cd.itemCount == 0) return
            val desc = cd.description
            if (desc?.extras?.getBoolean(FROM_PEER) == true) return       // written here for a peer
            // In the foreground both the listener and the hook deliver the same clip. The system
            // stamps every clip; dropping the second delivery here saves a full re-read (and
            // re-hash) of a possibly 100 MB file. The stamp is recorded only once a delivery has
            // yielded something usable, below, so a delivery that cannot read the clip (one whose
            // URI grant is missing, say) leaves the other free to try.
            //
            // A slightly older stamp is the second delivery of the copy before the last one, which
            // comes late when two copies are made in quick succession. The clock is past the last
            // stamp by then. While it is not, it has been set back since, and what looks older is a
            // copy the user has just made.
            val stamp: Long = if (desc != null) desc.timestamp else 0
            val handled = synchronized(lock) {
                val behind = lastClipStamp - stamp
                stamp > 0 && (behind == 0L ||
                        (behind in 1..LATE_DELIVERY_MS && Clock.timeOfDay() >= lastClipStamp))
            }
            // A clip can carry several items and each item text and/or a URI. Every item that is a
            // readable file goes (images copied from a gallery, files from a file manager, files
            // shared to us), as one clip; otherwise the first non-empty text. A URI we cannot read
            // is not sent as its "content://..." string, because that is useless on the PC.
            val uris = ArrayList<Uri>()
            for (k in 0 until cd.itemCount) cd.getItemAt(k).uri?.let { uris.add(it) }
            val sh = shared
            val isShare = sh != null && sh.refs.map { it.uri } == uris
            if (handled) {
                Logger.i("clip ($source): this copy or a later one is already handled, skipped")   // proves the path is alive
                if (isShare && sh.taken.compareAndSet(false, true)) {
                    // The user copied something else before this share was taken, so it goes nowhere:
                    // its files may go, and the sheet has nothing to follow.
                    sh.adopted = true
                    CopyProgress.overtaken(contentOf(sh.refs, sh.waived))
                    host.clipReplaced()
                }
                return
            }
            if (isShare) {
                // The listener, the hook and the sheet's own hand-off all deliver this clip, and
                // the first is the one that counts; the clip the sheet holds may lack the system's
                // stamp, so the stamp check above cannot be relied on to stop the others.
                if (!sh.taken.compareAndSet(false, true)) {
                    Logger.i("clip ($source): shared clip already handled, skipped")
                    return
                }
            }
            // All or nothing: over the larger limit, the one for the LAN, no peer could take the whole clip, and a part of
            // it is not what the user copied. Unless the user lifted the limits, which only the share
            // sheet asks about, and whose files are already copied and hashed.
            val waived = isShare && sh.waived
            val refs: List<FileRef> = if (isShare) sh.refs else readFiles(uris, cfg.fileLimit(lan = true), source) ?: return
            val content: Content? = if (refs.isEmpty()) readText(cd, cfg) else contentOf(refs, waived)
            if (content == null) {
                Logger.i("clip ($source): nothing usable in it")
                return
            }
            // Before the clip is published below, because a link may deliver it the next moment, and
            // an answer that comes before the sheet's count has started would be lost to it.
            if (isShare) CopyProgress.deliver(content.sha, content.files, recipients(content))
            synchronized(lock) {
                lastClipStamp = stamp
                // The same content delivered again, under another stamp or set back by another app. From
                // files of its own it does count, because those of the current clip may be gone by now. A
                // share is asked for in so many words, so it goes out even then: a peer that still
                // holds it answers HAVE.
                if (!isShare && content.sha == current?.sha && !addsToCurrentLocked(content)) return
                val now = Clock.timeOfDay()
                val c = Clip(content, now, Node.device())
                current = c
                pending = Pending(c, Clock.sinceBoot())
                if (isShare) sh.adopted = true
            }
            Logger.i("clip ($source): $content")
            // copying something new while a file is still moving: stop that transfer first, and
            // withdraw the offers that are now about content nobody wants
            host.supersede(content.files.mapTo(HashSet()) { it.sha256 })
            host.clipReplaced()
            if (!isShare) CopyProgress.superseded(content.sha)
            host.wake()                                // send now (reconnect if needed)
        } catch (t: Throwable) {
            Logger.w("read clipboard failed", t)
        }
    }

    /** What a clip of these files is: the one file, or all of them as a group. */
    private fun contentOf(refs: List<FileRef>, waived: Boolean): Content {
        if (refs.size > 1) return Content.Group(FileGroup(refs, waived))
        refs[0].limitWaived = waived
        return Content.File(refs[0])
    }

    /**
     * The first non-empty text of a clip that holds no readable file, or null.
     *
     * Only the text the clip carries. Having the system turn an item into text would open the file
     * behind its URI and take what is in it, which is not what was copied.
     */
    private fun readText(cd: ClipData, cfg: Config): Content.Text? {
        val sensitive = cd.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        for (i in 0 until cd.itemCount) {
            val item = cd.getItemAt(i)
            val cs: CharSequence = item.text ?: continue
            if (cs.isEmpty()) continue
            val itemUri: Uri? = item.uri
            if (itemUri != null && cs.toString() == itemUri.toString()) continue   // just the URI as text
            val text = Content.Text(cs.toString(), sensitive)
            if (text.bytes <= cfg.maxBytes) return text
            Logger.i("text too long, skipped ($text)")
        }
        return null
    }

    // ------------------------------------------------------------------ text on the wire

    /**
     * Put one text clip on one link, at its own version.
     *
     * The file half of the same job is `FileExchange.offer`: a file is announced by hash and
     * only crosses the wire if the peer answers WANT, so the two do not share a code path past this
     * point.
     */
    internal fun sendText(link: Link, clip: Clip, text: Content.Text) {
        val payload = frame(clip, text, peers.directPeers(), false)
        if (tooLongFor(link, text, payload)) return
        link.connection().send(Wire.T_CLIP, payload)
        Logger.i("sent local clip to remote ($text)")
    }

    /**
     * Is `text`, or the `payload` it is sent as, more than the peer at `link` takes? Sending it anyway would
     * break the link on the peer's frame limit, and again on every reconnect for as long as it is the
     * current clip.
     */
    private fun tooLongFor(link: Link, text: Content.Text, payload: ByteArray): Boolean {
        val c = link.connection()
        val max = c.peerInfo.maxText
        val frame = payload.size.toLong() + Wire.FRAME_OVERHEAD
        val maxFrame = Config.frameLimit(max)
        if (text.bytes <= max && frame <= maxFrame) return false
        Logger.i("not sending $text to " + c.peerInfo.label + ": " +
                if (text.bytes > max) text.bytes.toString() + " bytes, over the " + max + " it takes"
                else frame.toString() + " bytes once encoded, over the " + maxFrame + " of the largest frame it takes")
        return true
    }

    /** A CLIP frame's payload. */
    private fun frame(clip: Clip, text: Content.Text, to: Collection<String>, forwarded: Boolean): ByteArray {
        val j = JSONObject()
        j.put("ts", clip.ts)
        j.put("from", clip.from)
        j.put("to", JSONArray(to))
        j.put("forwarded", forwarded)
        j.put("mime", "text/plain")
        j.put("sha256", text.sha)
        j.put("data", text.text)
        if (text.sensitive) j.put("sensitive", true)
        return j.toString().toByteArray(StandardCharsets.UTF_8)
    }

    // ------------------------------------------------------------------ peers to local clipboard

    internal fun onRemoteClip(l: Link, msg: JSONObject) {
        // Null only when the key is absent, as optString(key, null) would give; opt() says that
        // without passing null where org.json declares a non-null fallback.
        val data: String? = if (msg.opt("data") == null) null else msg.optString("data")
        if (data == null || "text/plain" != msg.optString("mime", "text/plain")) return
        val text = Content.Text(data, msg.optBoolean("sensitive", false))
        val max = device.config().maxBytes
        if (text.bytes > max) {
            Logger.i("$text from " + l.connection().peerInfo.label + " dropped: " + text.bytes + " bytes, over the " +
                    max + " this device takes")
            return
        }
        if (text.sha != msg.optString("sha256")) {
            // Worth a line rather than a silent drop: the two ends hash the *normalised* text, so a
            // mismatch means the two rules disagree or something rewrote the payload. From the outside
            // that looks like "text just does not arrive from that one device," with nothing to explain
            // why. Windows logs the same event.
            Logger.w("clip from " + Node.shortId(l.peerDevice()) + ": hash mismatch, dropping")
            return
        }

        val remoteTs = msg.optLong("ts", 0)
        val remoteFrom = msg.optString("from", "")

        // Drop it if we have already processed this exact (ts, from, sha) triple, whichever route it
        // came by. The sha belongs in the key: two different clips made in the same millisecond by
        // the same device would otherwise share the same (ts, from) and the second would be dropped
        // as a false duplicate.
        if (seen(remoteTs, remoteFrom, text.sha)) return

        // Read into the local clock through the offset HELLO and PING/PONG measured.
        val clip = Clip(text, l.localTs(remoteTs), remoteFrom)
        if (!receive(clip)) return

        // Forwarding: pass it on to peers the sender could not reach, exactly one hop. The copy
        // goes out marked forwarded, and a copy that arrives marked forwarded is not passed on;
        // that is the whole of the loop protection, and it is why the chain is one hop and not two.
        if (msg.optBoolean("forwarded", false)) return
        val toArr: JSONArray? = msg.optJSONArray("to")
        val recipients = mutableSetOf<String>()
        if (toArr != null) {
            for (i in 0 until toArr.length()) recipients.add(toArr.optString(i, ""))
        }
        recipients.add(remoteFrom)          // the originator already has it
        recipients.add(Node.device())           // we have it now too

        for (peer in peers.links()) {
            if (!peer.isOpen()) continue
            val pid = peer.peerDevice()
            if (recipients.contains(pid)) continue
            if (peer === l) continue             // don't send back to the link it came from
            val payload = frame(clip, text, recipients + pid, true)
            if (tooLongFor(peer, text, payload)) continue
            try {
                // At its version in this device's clock, because the next hop has an offset for us
                // and none for the originator. Its seen-set key differs from the originator's with
                // it; a copy that reaches it by two routes is still stopped by the digest and version
                // checks, which it runs too. `to` names everyone the originator listed, us and the
                // peer it goes to.
                peer.connection().send(Wire.T_CLIP, payload)
                Logger.i("forwarded clip to " + peer.connection().peer)
            } catch (e: Exception) {
                Logger.i("forward to " + peer.connection().peer + " failed: " + e)
            }
        }
    }

    /**
     * Is a clip of version (`ts`, `from`), in this device's clock, newer than the current one? Under
     * [lock]. Only a strictly newer clip replaces what is there, so a file that finishes after a
     * newer clip arrived stays in the received files folder and off the clipboard.
     */
    private fun newerLocked(ts: Long, from: String): Boolean {
        val now = current
        return now == null || Clip.compareVersion(ts, from, now.ts, now.from) > 0
    }

    /** Would a clip of this version replace the current one? */
    internal fun newer(ts: Long, from: String): Boolean {
        synchronized(lock) { return newerLocked(ts, from) }
    }

    /**
     * Is `sha` the content of the current clip? Then there is nothing to fetch or to write, and the
     * version offered with it is taken over when it is the newer one, so that both ends agree about
     * how old their clip is.
     */
    internal fun agrees(sha: String, ts: Long, from: String): Boolean {
        synchronized(lock) { return agreesLocked(sha, ts, from) }
    }

    private fun agreesLocked(sha: String, ts: Long, from: String): Boolean {
        val now = current
        if (now == null || now.sha != sha) return false
        if (newerLocked(ts, from)) current = Clip(now.content, ts, from)
        return true
    }

    /**
     * Has `content`, when it is the current clip's, something that the clipboard lacks? It then counts as
     * a new clip. A text may be marked sensitive while the one held is not, which the other devices have to
     * hear of as well. And files that had to be fetched are here under other URIs, because those the
     * clipboard names have been changed or deleted since.
     */
    private fun addsToCurrentLocked(content: Content): Boolean {
        val held = current?.content ?: return false
        if (content is Content.Text) return content.sensitive && !(held is Content.Text && held.sensitive)
        return content.files.map { it.uri } != held.files.map { it.uri }
    }

    /**
     * What happens to a clip a peer gave this device, whichever kind it is and however its bytes got
     * here: a text as it arrives, a file or a group once all of it is here, which it may have been
     * all along. A text or a file offered by itself that was seen before does not get here.
     *
     * Only a newer clip counts. One with the content already held is an [agrees], and any other
     * becomes the current clip and goes onto the clipboard. The clip waiting to go out is older than
     * it then, and no peer would take it, so the pending slot is let go of.
     *
     * @return true when it became the current clip, which is when the caller passes it on; an older
     *         clip, or a repeat of what is held, goes no further
     */
    internal fun receive(clip: Clip): Boolean {
        val applied = synchronized(lock) {
            if (!addsToCurrentLocked(clip.content) && agreesLocked(clip.sha, clip.ts, clip.from)) return false
            val news = newerLocked(clip.ts, clip.from)
            if (news) {
                current = clip
                pending = null
            }
            news
        }
        if (!applied) {
            if (clip.content !is Content.Text)
                Logger.i("received " + clip.content + ", older than the current clip, so kept off the clipboard")
            return false
        }
        write(clip)
        host.clipReplaced()
        CopyProgress.superseded(clip.sha)
        return true
    }

    /** Held while the system clipboard is written, so that of two clips the later one is written last. */
    private val writing = Any()

    /**
     * Put a received clip on the system clipboard, unless a newer one took its place in the meantime.
     *
     * A group goes on whole, first file first. An app that pastes several items takes them all; one
     * that pastes a single item takes the first, and the rest are in the received files folder.
     *
     * The write can fail, for a text near the binder transaction limit above all. That costs this
     * clip and not the link it came over, so it ends here.
     */
    private fun write(clip: Clip) {
        val content = clip.content
        val cd = if (content is Content.Text) ClipData.newPlainText("clipsync", content.text) else {
            val first = content.files[0]
            ClipData.newUri(ctx.contentResolver, first.name, first.uri)
        }
        for (m in content.files.drop(1)) cd.addItem(ctx.contentResolver, ClipData.Item(m.uri))
        cd.description.extras = PersistableBundle().apply {
            putBoolean(FROM_PEER, true)
            // The system then keeps the text out of the preview it shows for a new clip.
            if (content is Content.Text && content.sensitive) putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        synchronized(writing) {
            // By content, because agreeing with a peer gives the current clip another version.
            if (current?.content !== content) return
            try {
                clipboard.setPrimaryClip(cd)
            } catch (e: Exception) {
                Logger.w("cannot put the remote clip on the clipboard ($content): $e")
                return
            }
        }
        Logger.i("applied remote clip locally ($content)")
    }

    /**
     * A file's transfer died with the offer unanswered: the clip it belongs to goes back into the
     * pending slot.
     *
     * Only if it is still the current clip and nothing else is waiting: a clip copied here or received
     * from a peer while the transfer was dying is the one that should win.
     */
    internal fun requeue(sha: String) {
        synchronized(lock) {
            val c = current ?: return
            if (pending != null || c.content.files.none { it.sha256 == sha }) return
            pending = released?.takeIf { it.clip.sameVersion(c) } ?: Pending(c, Clock.sinceBoot())
        }
    }

    /**
     * Describe and hash the readable files of a clip. Null when together they are over `limit`, which is
     * not the same as there being none: such a clip goes nowhere, and must not be taken for a text.
     *
     * Counted before a provider is asked anything, and sized from the providers before anything is read,
     * so a copy too large to go anywhere costs a query rather than a full read; then sized again from the
     * hashed bytes, which are the truth.
     */
    private fun readFiles(uris: List<Uri>, most: Amount, source: String): List<FileRef>? {
        if (uris.isEmpty()) return emptyList()
        // What is no file is left out further down, and is none too many here either.
        val count = uris.count { it.scheme == ContentResolver.SCHEME_CONTENT }
        if (count > most.files) {
            Logger.i("clip ($source): $count files, over the limit of ${most.files}, skipped")
            return null
        }
        val limit = most.bytes
        val guess = uris.sumOf { Math.max(0L, ProviderFiles.describe(ctx, it).second) }
        if (guess > limit) {
            Logger.i("clip ($source): " + uris.size + " file(s), " + guess + " bytes, over every limit, skipped")
            return null
        }
        val refs = ArrayList<FileRef>()
        try {
            for (u in uris) ProviderFiles.stat(ctx, u, limit - refs.sumOf { it.size })?.let { refs.add(it) }
        } catch (e: ProviderFiles.TooLarge) {
            Logger.i("clip ($source): " + uris.size + " file(s), over every limit of " + limit + " bytes, skipped")
            return null
        }
        return refs
    }

    /**
     * The devices a clip is going to now: every connected one it reaches, within its link's limit or
     * through a relay, or every one when the user lifted the limits. What the share sheet counts its
     * progress over; each one is done when its receipt arrives.
     */
    private fun recipients(content: Content): Set<String> {
        val out = HashSet<String>()
        for (l in peers.links()) {
            if (l.isOpen() && host.reaches(l, content)) out.add(l.peerDevice())
        }
        return out
    }

    /**
     * Let go of the pending clip once every live link has it.
     *
     * **This is what keeps the radio asleep.** With the screen off, a dialer or a browse runs only
     * while [worthWaking] says so (a `Discovery` dialer waits on `(!screenOn && !worthWaking()) || !hasNetwork`),
     * and [worthWaking] is true while the slot holds a clip that entered it less than [PENDING_WAKE_MS] ago. This
     * method is what empties it once delivery is actually done, rather than on the first
     * flush, since the clip is a broadcast to every link and not something a single flush consumes.
     * Without a release every copy would keep the radio waking for the whole of [PENDING_WAKE_MS]:
     * screen off drops the links, the gate passes, each dialer reconnects, runs a burst, returns
     * "success" so skips its back-off, and does it again, with the same clip re-sent every cycle
     * because each new link starts having delivered nothing.
     *
     * Delivered to every live link is the condition, rather than "to one": a clip that has reached
     * the PC but not the tablet is not delivered while both are connected. A peer that is not
     * connected at all does not hold the slot: it catches up by version when it next connects
     * ([catchUp]), and [PENDING_WAKE_MS] bounds how long an unreachable peer can keep the radio
     * waking anyway. With no live link at all nothing is released, since nothing has been
     * delivered.
     */
    internal fun releasePending(clip: Clip) {
        var live = 0
        for (l in peers.links()) {
            if (!l.isOpen()) continue
            live++
            if (!l.hasDelivered(clip)) return
        }
        if (live == 0) return
        synchronized(lock) {
            val p = pending
            if (p != null && p.clip.sameVersion(clip)) {
                released = p
                pending = null
            }
        }
    }

    // ------------------------------------------------------------------ catch-up

    /**
     * Is `clip` newer than what the peer at `l` declared to hold when it connected? If not, sending it
     * would push the network backwards, and for a file it would cost the peer a download of something
     * that never reaches its clipboard.
     *
     * HELLO does not say whose clip the peer holds, so its own `device` stands in as the tie-break.
     */
    internal fun newsTo(l: Link, clip: Clip): Boolean {
        val theirs = l.localTs(l.peerHello().clipTs)
        return theirs <= 0 || clip.newerThan(theirs, l.peerDevice())
    }

    /**
     * Give a peer what it is missing, the moment the handshake says it is missing something.
     *
     * Delivery cannot depend on the pending slot alone: that slot is released as soon as
     * every *currently live* link has taken the clip, which is correct for its own job of
     * deciding when the radio may sleep but useless as a record of what this device holds. Without
     * this method, a tablet offline when the phone copied something would reconnect to a phone with
     * an empty slot and simply stay behind, with nothing to retry.
     *
     * Three reasons to say nothing, in the order they are cheapest to check:
     *
     * - the peer's hash already matches ours, so it has this exact content;
     * - the pending slot still holds it, in which case [Link.deliver] is about to send
     *   it anyway and this would only make it arrive twice. Compared by content, because agreeing with
     *   a peer gives the current clip a newer version than the waiting one has. A waiting file that is
     *   old news to this peer at its own version is not going to be sent, so it does not count;
     * - the peer's version is newer or equal ([newsTo]), for a file as for a text.
     */
    internal fun catchUp(l: Link) {
        val clip = current ?: return
        if (l.peerHello().clipSha == clip.sha) return
        val waiting = pending?.clip
        if (waiting != null && waiting.sha == clip.sha && newsTo(l, waiting)) return
        if (!newsTo(l, clip)) return
        Logger.i("catching " + l.connection().peerInfo.label + " up with " + clip.content)
        try {
            host.sendClip(l, clip)
        } catch (e: Exception) {
            Logger.i("catch-up to " + l.connection().peerInfo.label + " failed: " + e)
        }
    }

    // ------------------------------------------------------------------ diagnosis

    /**
     * Say once, when a clip has been waiting long enough to stop justifying wake-ups, why it has not
     * gone out.
     *
     * This diagnosis is easy to mistake for a frozen-process warning, so it is worth being clear
     * about the distinction. A phone does not
     * reach deep sleep until it has been locked for some time, so a clip still retrying by then is
     * not evidence that the system is interfering; the system suspending an idle process is the
     * system being right. It is evidence that **delivery is failing**, and the three ways it can
     * fail want three different things from the user, which is why this branches rather than printing
     * one line:
     *
     * - **no peer connected**: a reachability problem; the sheet already says why each target
     *   is down, so this only points at it;
     * - **connected, but the clip never went out**: sends are failing, and the log above this
     *   line has the exception;
     * - **connected and offered, and still here**: the transfer started and did not finish.
     *   For a file this is almost always the interesting one: a link that drops before the file
     *   is through will retry for as long as the clip is on the clipboard, and the fix is the
     *   size limit, not the battery settings.
     */
    internal fun reportStalePending() {
        val p = pending ?: return
        val clip = p.clip
        val age = Clock.sinceBoot() - p.since
        if (age < PENDING_WAKE_MS) return
        if (clip.sameVersion(staleReported)) return
        staleReported = clip

        val mins = Math.max(1L, age / 60_000)
        var live = 0
        var owing = 0
        var limit = Long.MAX_VALUE
        for (l in peers.links()) {
            if (!l.isOpen()) continue
            live++
            limit = Math.min(limit, l.connection().fileLimit(device.config()).bytes)
            if (!l.hasDelivered(clip)) owing++
        }
        val head = clip.content.toString() + " has not been delivered in $mins min"
        if (live == 0) {
            Logger.w(head + ": no peer has been connected. It stops waking the radio now and goes out" +
                    " as soon as one is; open the app's peer list to see why each target is down.")
        } else if (owing > 0) {
            Logger.w(head + ": " + owing + " of " + live + " connected peer(s) never received it, so a" +
                    " send is failing, and the reason is in the lines above this one.")
        } else if (clip.content !is Content.Text) {
            Logger.w(head + ": every peer was offered it and no transfer finished. A link that drops" +
                    " before the whole file is through will keep retrying for as long as this file is" +
                    " on the clipboard; the limit in use on these link(s) is " + mb(limit) + " MB, and" +
                    " lowering it is what ends this. Not a battery-optimisation problem: a system" +
                    " that suspends an idle app is behaving correctly.")
        } else {
            Logger.w(head + ": every peer took it, yet it is still queued. This should not happen;" +
                    " please report it with the log.")
        }
    }

    internal companion object {
        /**
         * How long an undelivered clip may keep the radio awake with the screen off.
         *
         * Without a bound this is a permanent cost, not a transient one: the slot is released only
         * when a live link has taken the clip, so with no peer reachable at all it never clears, the
         * screen-off gate never closes, and every dialer goes on dialling, once a minute each once the
         * back-off ladder tops out, for as long as the phone is locked. A peer that is simply switched
         * off would otherwise drain the phone all night.
         *
         * The clip is **not** discarded when this expires. It stops being a reason to wake the
         * radio, and is still delivered the moment a link comes up for any other reason, which is the
         * honest split: undelivered is not the same as unwanted.
         *
         * It is also the moment the device has learned something worth saying, so it is where
         * [reportStalePending] speaks. Measuring [Pending.since] from the clip's
         * *first* entry into the slot, rather than each re-entry, is what makes this reachable even
         * for a file that re-enters the slot on every failed transfer.
         */
        private const val PENDING_WAKE_MS: Long = 5 * 60_000L

        /** How much older than the last copy handled a delivery may be and still belong to an earlier one. */
        private const val LATE_DELIVERY_MS: Long = 5_000

        /** Where [handleClip] is told the clip came from the share sheet. */
        internal const val SOURCE_SHARE = "share"

        /**
         * Process-wide, because the sheet is an activity and the clipboard code lives in the service,
         * which may not be running yet: the service takes it from here when it starts. The sheet runs
         * in the service's process so that both see this one value.
         */
        @Volatile internal var shared: Shared? = null

        /**
         * The mark, in the clip description's extras, on every clip written here for a peer. It comes
         * back with the clip by either route, the listener's or the hook's, since both hand over the
         * ClipData the clipboard holds. A share-sheet clip has none, because that one is to be sent.
         */
        private const val FROM_PEER = "io.github.lcebot.clipsync.from_peer"

        private fun mb(bytes: Long): Long {
            return bytes / (1024 * 1024)
        }
    }
}

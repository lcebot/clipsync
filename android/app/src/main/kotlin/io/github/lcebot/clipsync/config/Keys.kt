package io.github.lcebot.clipsync.config

import io.github.lcebot.clipsync.base.Clock

import java.util.ArrayList
import java.util.Collections
import java.util.Properties

/**
 * The PSK's life: when it is replaced, what replaces it, and what is still accepted meanwhile.
 *
 * The schedule is pure arithmetic and string handling, with no I/O, no sockets, no Android; beside it are
 * only the functions that turn it into the fields of the settings file and back. Everything about rotation
 * that can be reasoned about by reading lives here, so that the parts which cannot be (the handshake
 * accepting two keys at once, the frame that carries a schedule between devices) have nothing to
 * decide for themselves.
 *
 * ## The schedule
 *
 * ```
 *   0h        a key becomes active
 *   12h       PRE-RETIRED: a successor is generated, announced to every peer, and accepted
 *   24h       RETIRED: the successor becomes the key, but only if some peer has agreed
 *             +12h at a time, if none has
 * ```
 *
 * Both ends of a link accept the successor as soon as either has generated one, which is what
 * makes the changeover invisible: there are twelve hours in which a device may be using either key
 * and every peer will still talk to it.
 *
 * ## Two things the specification does not say, and why they are these
 *
 * **Which successor wins** when two devices were offline from each other, both passed 12h, and
 * both generated one. The rule is **the larger key, compared as text**. Not the earlier or the
 * later: that needs a clock the whole group shares, and there is none. A link estimates the offset
 * between its own two ends (`Link.clockOffset`), which says nothing about a third device, and a
 * verdict that depends on an estimate can differ from one device to the next. Comparing the key
 * material needs no clock, no extra state and no round trip, gives a total order, and has every device
 * reach the same verdict from what it already holds. The loser's key is discarded unused, which costs
 * nothing: neither had been adopted.
 *
 * **A keyring, not one superseded key.** With a daily cycle, a tablet left in a drawer for a
 * few days comes back several keys behind, and accepting only the immediately preceding one would
 * lock it out after a single missed rotation. [KEYRING] past keys stay acceptable to a device that
 * already connected with them (the trust list, `TrustList`), so a device of the user's own may miss
 * that many rotations and still be let in, at which point its peer teaches it the current
 * schedule and it catches up. A leaked old key alone lets nobody in. Being locked out is recoverable, since the device can be paired again
 * from scratch (see `Pairing`), but it is a
 * thing the user has to notice and act on, and a week in a drawer should not require it.
 *
 * ## What this cannot do
 *
 * There is **no clock the group agrees on**, only the offset each link estimates between its two ends,
 * so every deadline here is measured against the device's own clock. The consequence is bounded on
 * purpose: a device is never told "retire at this instant", only "here is a successor",
 * and it retires on its own schedule while still accepting the old key for [KEYRING]
 * rotations. Two devices whose clocks differ by hours therefore rotate hours apart and never notice.
 */
object Keys {
    /** Age at which a successor is generated and announced. */
    internal const val PRE_RETIRE_MS = 12 * 3600_000L

    /** Age at which the successor takes over, if any peer has agreed to it. */
    internal const val RETIRE_MS = 24 * 3600_000L

    /** Added to the deadline each time it arrives with no peer having agreed. */
    internal const val EXTEND_MS = 12 * 3600_000L

    /**
     * How many superseded keys stay acceptable.
     *
     * Seven, which with a key current for about a day is seven more rotations, about a week: longer
     * than a holiday away, shorter than "this key is never really gone". Each one is tried only for
     * a device on its trust list, as an extra decryption of the third handshake message, so the cost
     * of the ring is a few microseconds per connection and the benefit is a device that can be away
     * for a week.
     */
    internal const val KEYRING = 7

    /** What a device should be doing about its key right now. */
    enum class Phase {
        /** Young enough to leave alone. */
        ACTIVE,

        /** Past 12h: a successor exists, both keys are accepted, peers are being told. */
        PRE_RETIRED,

        /** Past the deadline with a peer's agreement: the successor becomes the key. */
        DUE,

        /**
         * Past the deadline with nobody having agreed.
         *
         * Not a promotion: swapping keys while no peer has ever acknowledged the successor is how
         * a device rotates itself out of its own network. The deadline moves instead, as described at
         * [EXTEND_MS], and keeps moving until something connects, however long that is.
         */
        STRANDED,
    }

    /**
     * One device's view of its own key schedule. Immutable; [promoted] and the other builders make
     * the next one.
     *
     * Deliberately not a `data class`: it holds the PSK, and a generated `toString` would print it.
     */
    class Schedule internal constructor(
        psk: String?,
        next: String?,
        old: List<String>?,
        since: Long,
        retireAt: Long,
        agreedAt: Long,
    ) {
        internal val psk: String

        /** The successor, or "" until one is generated. */
        internal val next: String

        /** Superseded keys still accepted, newest first. */
        internal val old: List<String>

        /** When [psk] became active, by this device's clock. */
        internal val since: Long

        /** When [next] is due to take over; 0 while none is scheduled. */
        internal val retireAt: Long

        /** When a peer last agreed to [next]; 0 if none has. */
        internal val agreedAt: Long

        init {
            this.psk = psk ?: ""
            this.next = next ?: ""
            this.old = old?.toList() ?: emptyList()
            this.since = since
            this.retireAt = retireAt
            this.agreedAt = agreedAt
        }

        /**
         * Every key this device still holds, in the order an inbound connection tries them.
         *
         * Current first, because almost every connection uses it; then the successor, because a
         * peer that has already promoted will be using it; then the ring, oldest last. The ring keys
         * are tried only for a device on their trust list (`TrustList.candidates`).
         */
        internal fun accepted(): List<String> {
            val all: MutableList<String> = ArrayList()
            if (!psk.isEmpty()) all.add(psk)
            if (!next.isEmpty()) all.add(next)
            all.addAll(old)
            return Collections.unmodifiableList(all)
        }

        internal fun phase(now: Long): Phase {
            if (psk.isEmpty()) return Phase.ACTIVE             // nothing to rotate yet
            if (now - since < PRE_RETIRE_MS) return Phase.ACTIVE
            if (next.isEmpty()) return Phase.PRE_RETIRED        // caller generates one
            if (retireAt == 0L || now < retireAt) return Phase.PRE_RETIRED
            return if (isAgreed) Phase.DUE else Phase.STRANDED
        }

        /** Has a peer agreed to the successor of this key? An agreement older than the key was to another one. */
        private val isAgreed: Boolean get() = agreedAt > since

        /** Enter pre-retirement with this successor, due [RETIRE_MS] after activation. */
        internal fun withNext(successor: String): Schedule {
            return Schedule(psk, successor, old, since, since + RETIRE_MS, agreedAt)
        }

        /**
         * A peer has acknowledged the successor, so the deadline may be honoured.
         *
         * Idempotent, and that is not a micro-optimisation: without it, every T_KEYS frame would
         * produce a schedule differing from the last only in `agreedAt`, which the caller reads
         * as "something changed", which means persisting the whole configuration and announcing it to every peer,
         * which would do the same back, so two devices whose successors already match would rewrite
         * the one file that carries the PSK once per round trip for as long as they stayed connected.
         * Recording a second agreement says nothing the first did not.
         */
        internal fun agreed(now: Long): Schedule {
            if (isAgreed) return this
            return Schedule(psk, next, old, since, retireAt, now)
        }

        /** Nobody agreed in time: wait another [EXTEND_MS] rather than leave the network. */
        internal fun extended(): Schedule {
            return Schedule(psk, next, old, since, retireAt + EXTEND_MS, agreedAt)
        }

        /** The successor becomes the key; the old one joins the ring. */
        internal fun promoted(now: Long): Schedule {
            val ring = ArrayList<String>()
            ring.add(psk)
            ring.addAll(old)
            while (ring.size > KEYRING) ring.removeAt(ring.size - 1)
            return Schedule(next, "", ring, now, 0, 0)
        }

        /**
         * Adopt a key learned from a peer as the active one, keeping ours in the ring.
         *
         * For the device that is behind: a peer authenticated with something we had only as a
         * successor or had not seen at all, which means it has already rotated and we have not.
         * Following it is the only way back into the network.
         *
         * Only ever reached for a peer that authenticated with the **current key or the
         * successor**; see [reconcile]'s `trusted`. "The peer holds a key, so it is
         * as trusted as we are" is true of the current key and false of a superseded one: rotation
         * exists precisely because an old key may have leaked, and letting a leaked key nominate the
         * network's next key turns a temporary compromise into a permanent takeover.
         */
        internal fun adopt(key: String, now: Long): Schedule {
            if (key == psk) return this
            val ring = ArrayList<String>()
            if (!psk.isEmpty()) ring.add(psk)
            for (k in old) if (k != key) ring.add(k)
            while (ring.size > KEYRING) ring.removeAt(ring.size - 1)
            return Schedule(key, "", ring, now, 0, 0)
        }

        /**
         * Reconcile this schedule with a peer's reported state.
         *
         * Called when a T_KEYS frame arrives. The peer says "my current key is `theirPsk`
         * and my successor is `theirNext`"; this returns the schedule we should hold after
         * hearing that. Pure, since nothing is persisted here.
         *
         * Two things can happen:
         *
         * - **The current key changes.** The peer is on our successor (it promoted before we
         *   did) or on a key we have never seen (it rotated past us). Either way we follow.
         * - **The successor is aligned.** Both ends generated one independently; the one that
         *   compares larger wins ([Keys.betterNext]). A peer acknowledging ours counts as
         *   an agreement, which is what unlocks promotion at the deadline.
         *
         * @param trusted whether the connection this report arrived on authenticated with the key
         *                this device currently holds, or with its successor. Only such a peer may
         *                move us onto a key we have never seen; see [adopt]. A peer let in on
         *                a superseded ring key, which the trust list allows only for a device that
         *                connected with that key before, is still a peer; it is only its right to
         *                *lead* that is withheld, and the "peer is behind" branch below teaches it
         *                instead, so the current key reaches only devices the trust list admitted.
         * @return the reconciled schedule (may be `this` when nothing changed)
         */
        internal fun reconcile(theirPsk: String, theirNext: String?, now: Long, trusted: Boolean): Schedule {
            var s = this

            // Step 1: align the current key.
            if (!next.isEmpty() && theirPsk == next) {
                // The peer has promoted to our successor. Agreement is in hand, and if the deadline has
                // passed, this is the trigger to promote ourselves.
                s = s.agreed(now)
                if (s.phase(now) == Phase.DUE) s = s.promoted(now)
            } else if (trusted && wouldAdopt(theirPsk)) {
                // Completely unknown key: the peer rotated past us. Adopt it.
                s = s.adopt(theirPsk, now)
            }
            // If theirPsk is in old: the peer is behind; our T_KEYS will teach it.

            // Step 2: align successors (only meaningful when we agree on the current key).
            if (theirPsk == s.psk && theirNext != null && !theirNext.isEmpty()) {
                if (s.next.isEmpty()) {
                    // We have no successor, peer does. Accept it.
                    s = s.withNext(theirNext)
                } else if (s.next != theirNext) {
                    // Both generated independently. The larger one wins (no clock needed).
                    val winner = betterNext(s.next, theirNext)
                    if (winner != s.next) s = s.withNext(winner)
                }
                // Peer acknowledges the (now-agreed) successor.
                if (s.next == theirNext) s = s.agreed(now)
            }

            return s
        }

        /**
         * Would a report of `theirPsk` move this device onto a key it has never seen?
         *
         * Exists so that [reconcile] and the caller that logs a refusal ask the same
         * question of the same code rather than each spelling the condition out.
         */
        internal fun wouldAdopt(theirPsk: String): Boolean {
            if (!next.isEmpty() && theirPsk == next) return false   // that is a promotion, not an adoption
            return theirPsk != psk && !old.contains(theirPsk)
        }

        /** The schedule as the fields a configuration file holds, for [ConfigFile.saveIf]. */
        internal fun toProperties(): Properties {
            val v = Properties()
            v.setProperty(Setting.PSK.key, psk)
            v.setProperty(Setting.PSK_NEXT.key, next)
            v.setProperty(Setting.PSK_OLD.key, ConfigChecks.storePeers(old))
            v.setProperty(Setting.PSK_SINCE.key, since.toString())
            v.setProperty(Setting.PSK_RETIRE.key, retireAt.toString())
            v.setProperty(Setting.PSK_AGREED.key, agreedAt.toString())
            return v
        }

        /**
         * Equal when nothing sets the two apart that is worth storing or announcing: the keys, the
         * deadlines, and whether a peer has agreed.
         *
         * When a peer agreed is left out, because a second agreement says nothing the first did not. That
         * one has is not: it is what lets the successor take over, and forgotten at a restart, the key
         * would be extended instead.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Schedule) return false
            val s = other
            return since == s.since && retireAt == s.retireAt && isAgreed == s.isAgreed &&
                psk == s.psk && next == s.next && old == s.old
        }

        override fun hashCode(): Int {
            return java.util.Objects.hash(psk, next, old, since, retireAt, isAgreed)
        }

        companion object {
            /**
             * Read the key schedule, treating a missing activation time as **now**.
             *
             * Not as zero, which is what a missing number would otherwise mean and which would make any
             * key with no recorded activation time 55 years old, pre-retired on the first read, and rotated
             * out from under a household that had not asked for any of this. "I do not know when this key
             * started" has exactly one safe reading, and it is the generous one.
             *
             * **Generous is not the same as amnesiac, and that distinction is the whole of
             * [unknownAge].** Reading a missing activation time as *now* makes the key's
             * age restart-proof in the wrong direction: every launch re-decides it, so a device that is
             * restarted more often than the rotation deadline never reaches the deadline at all, and the
             * key is immortal by accident. The service writes the answer down the first time it sees the
             * gap, which closes the hole, but only if that write lands, and a fallback whose correctness
             * depends on a write having succeeded is not a fallback.
             *
             * So the anchor is the configuration file's own modification time, not the clock. It is
             * already on disk, it survives restarts because nothing here rewrites it for fun, and it is
             * conservative in the direction that matters: the key cannot be newer than the file that holds
             * it. A device restarted hourly therefore ages its key by an hour each time rather than by
             * nothing.
             */
            internal fun from(p: Properties): Schedule {
                val since = Setting.PSK_SINCE.of(p)
                return Schedule(
                    Setting.PSK.of(p),
                    Setting.PSK_NEXT.of(p),
                    Setting.PSK_OLD.of(p),
                    if (since > 0) since else unknownAge(),
                    Setting.PSK_RETIRE.of(p),
                    Setting.PSK_AGREED.of(p),
                )
            }

            /**
             * When to say a key started, when the file does not say.
             *
             * The file's own mtime, falling back to the clock only when there is no file, which is a first
             * run, where "now" is exactly right because the key is about to be written for the first time.
             */
            private fun unknownAge(): Long {
                val stamp = ConfigFile.stamp
                return if (stamp > 0) stamp else Clock.timeOfDay()
            }
        }
    }

    /**
     * Record a key as newly in service: its clock starts now, and any schedule around the old one
     * is cleared.
     *
     * Every way a key arrives goes through here, whether typed, generated, or taken from a peer
     * while pairing, because [ConfigFile.save] merges over what is stored, so a caller that sets only
     * `psk` inherits the *previous* key's activation time and successor. The key would then be
     * pre-retired on the strength of how long the one it replaced had been in use, which for a key
     * twelve hours old is within minutes of being written.
     */
    fun freshKey(v: Properties, pskHex: String) {
        v.setProperty(Setting.PSK.key, pskHex)
        v.setProperty(Setting.PSK_SINCE.key, Clock.timeOfDay().toString())
        for (s in listOf(Setting.PSK_NEXT, Setting.PSK_OLD, Setting.PSK_RETIRE, Setting.PSK_AGREED))
            v.setProperty(s.key, s.default)
    }

    /**
     * Reconcile our successor with a peer's.
     *
     * The tie-break is the whole of the negotiation, and it is deliberately not a conversation:
     * both ends run this on the same two strings and reach the same answer, so no round trip is
     * needed and no state has to survive one.
     *
     * @return the successor both devices should keep
     */
    internal fun betterNext(ours: String?, theirs: String?): String {
        if (ours == null || ours.isEmpty()) return theirs ?: ""
        if (theirs == null || theirs.isEmpty()) return ours
        return if (ours.compareTo(theirs) >= 0) ours else theirs
    }
}

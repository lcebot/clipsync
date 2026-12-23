package io.github.lcebot.clipsync.base

/**
 * What both ends of the protocol have to agree on by number or by name: the frame types, the protocol
 * version and the size of a chunk. How a frame is sealed and laid out is `SecureChannel`'s.
 */
object Wire {
    // ---- frame types, grouped and numbered by purpose.

    // Session lifecycle.
    const val T_HELLO = 1

    /**
     * "I am closing this connection, and here is why", followed by `{reason}`.
     *
     * It exists because **a close without one becomes a loop**, and that failure needs no
     * network trouble to trigger. When a duplicate link is dropped, the far side sees nothing but a
     * disconnect, its reconnect logic fires, and it rebuilds exactly the link that was discarded, so
     * that link can then be discarded again. A peer that receives BYE does not schedule a redial.
     */
    const val T_BYE = 2
    const val T_PING = 3
    const val T_PONG = 4

    /**
     * The `BYE` reason a device sends as it goes to sleep, and the one that does not mean
     * "this link was redundant".
     *
     * The two must not be confused, because they ask for opposite things: a duplicate tells the
     * peer to defer to the link that won, while an idle peer has no winning link to defer to and
     * wants to be left alone until it dials out again. It lives here, beside the frame type, because
     * both ends compare against it and neither owns it.
     */
    const val BYE_IDLE = "idle"

    // Key rotation: the PSK is replaced on a schedule, and both ends accept the outgoing key for a
    // while so the changeover is invisible. Keys holds the arithmetic.
    /**
     * Sent after HELLO on a control connection, carrying this device's key and its successor: `{psk,
     * next}`. Both ends send one, whether or not rotation is on; the receiver reconciles with
     * `Keys.betterNext` and persists the result.
     */
    const val T_KEYS = 5

    // Peer roster exchange: a node tells each direct peer about its other direct peers, so every
    // node knows the 2-hop neighbourhood, which the relay election needs.
    const val T_PEERS = 6

    // A clip, a text in full or a file by its hash, and the answers to it. HAVE and SKIP answer for both, and
    // are what tells the sender that a clip is delivered; WANT asks for a file's bytes.
    const val T_CLIP = 7
    const val T_OFFER = 8
    const val T_HAVE = 9
    const val T_SKIP = 10
    const val T_WANT = 11

    // The bytes of a file, on data connections. An ABORT also goes over the link, for a file as a whole.
    const val T_PULL = 12
    const val T_CHUNK = 13
    const val T_END = 14
    const val T_ABORT = 15

    // Relay coordination: of the devices on one LAN that are offered a file, one fetches it from the
    // sender, and the others ask that one to offer it on.
    /**
     * The waiter sends `RELAY_ASK` to the relay, "I am waiting for this sha; offer it to me
     * when you have it." The relay sends `RELAY_OK` back to the waiter, "accepted." The relay
     * sends `RELAY_NO` back to the waiter, "declined", with a reason: `busy` (retryable)
     * or `refused` (final: opted out, over a limit, battery too low, or no
     * link to the file's origin). It sends one after
     * `RELAY_OK` too when its own fetch ends without the file: `failed` moves the waiter on to its
     * next source, and `aborted`, the source having called the file off, ends the wait.
     */
    const val T_RELAY_ASK = 16
    const val T_RELAY_OK = 17
    const val T_RELAY_NO = 18

    // Pairing: getting the PSK onto a second device without typing 64 hex characters into it. The
    // channel is an ordinary one keyed by a nine-digit code instead of the PSK; see Pairing.
    /**
     * The joiner sends `PAIR_ASK` to the provider, "give me the key", and the provider sends
     * `PAIR_KEY` back with it. What each end sends and when, and the rest of a pairing
     * window's rules, are the table beside `T_PAIR_ASK` in `windows/clipsync/network/channel.py`,
     * which `Pairing`, `PairProvider` and `PairJoiner` follow.
     *
     * Ordinary frames on an ordinary channel, reached after an ordinary handshake and an ordinary
     * `HELLO`; only the key differs. Nothing here is allowed to be parsed before a key has
     * been proven: a pairing frame sent instead of HELLO, ahead of any authentication, would open a
     * parsing path an unproven caller could reach on an open port. Varying the key and adding a role
     * costs nothing by comparison, and keeps that one rule intact.
     */
    const val T_PAIR_ASK = 19
    const val T_PAIR_KEY = 20

    /**
     * What a HELLO names as `v`. The two ends ship together, so a peer that names another version is
     * refused with a plain message, and nothing works around one.
     *
     * It changes whenever a peer that does not know of a change would do harm rather than do without.
     * Fields with a default can be such a change: without `data_out`, both ends would open data
     * connections and every file would move twice; without `bundle`, each member of a group would be
     * taken for a clip of its own and replace the one before. So can a value that both ends compute, as
     * the hash of a text is, over its newline-normalised form: a peer using another rule would drop
     * every clip with a Windows line ending as corrupt, and only its log would say so.
     */
    const val PROTOCOL_VERSION = 6

    /** Chunk size (CHUNK frames carry u32 index ‖ bytes); also the largest frame anyone buffers. */
    const val CHUNK = 512 * 1024

    /** What a frame's length counts beyond the payload: the type byte and the tag. */
    const val FRAME_OVERHEAD = 17

    fun chunks(size: Long): Int {
        return Math.max(1L, (size + CHUNK - 1) / CHUNK).toInt()
    }
}

package io.github.lcebot.clipsync.config

import android.content.Context
import io.github.lcebot.clipsync.base.AtomicFile
import io.github.lcebot.clipsync.base.Logger

import java.io.File
import java.io.IOException
import java.util.Properties

/**
 * The settings file, files/clipsync.conf, as text: the one place that reads it and the one that writes
 * it, for the settings screen in the main process and the service in `:sync` alike. What the text
 * means is [Config]'s.
 *
 * ## Why the PSK is still in a plain text file
 *
 * `psk`, `psk_next` and `psk_old` are the keys to the user's clipboard, and
 * they sit in this file as hex. The obvious hardening, `EncryptedSharedPreferences` or
 * wrapping the value with a Keystore key, was evaluated and **rejected on a constraint, not on
 * effort**: `SyncService` runs in its own `:sync` process and the UI runs in the main
 * one, and *both* read and write this file. `EncryptedSharedPreferences` is explicitly
 * not multi-process safe (neither is plain `SharedPreferences`); two processes with it open
 * lose writes and can corrupt the store, which for the file that carries the PSK means a device
 * that has to be paired again. Key rotation makes that worse, not better, because the service
 * rewrites the schedule whenever a peer reports one. A Keystore-wrapped blob inside this same file
 * would keep the atomic-rename write and survive the two processes, but it buys very little: what
 * it defends against is an attacker who can already read `/data/data/<pkg>/files`, which on a
 * non-rooted device is nobody, and on a rooted one is somebody who can also ask Keystore to
 * unwrap it as this app.
 *
 * So the protection is the three things that actually apply here: the file lives in the app's
 * private directory, `android:allowBackup="false"` keeps it out of cloud and adb backups,
 * and it is written through [AtomicFile.write] so it is never observed half-written. The key
 * material in `String` form is deliberately confined to this class, [Config],
 * [Keys.Schedule] and the pairing exchange; everywhere else it is a `byte[]` that can be, and is,
 * zeroed.
 */
object ConfigFile {
    const val NAME = "clipsync.conf"

    /** Guards the cached content of the file and its stamp, which [raw] fills and [invalidate] drops. */
    private val classLock = Any()

    /**
     * The configuration file's modification time as of the last read, or 0 if it does not exist.
     *
     * Kept beside the cache because [raw] already has to stat the file, so this costs
     * nothing, and because [Keys.Schedule.from] is handed a [Properties] and has
     * no file to ask.
     */
    @Volatile
    internal var stamp = 0L
        private set

    /**
     * The last parse of the file, and the stamp it was parsed at.
     *
     * [raw] is called from several places on the UI thread, including every keystroke validation
     * path, the PSK comparison and the pairing sheet, and without this each call would be a file
     * open, a parse and a close. The cache is keyed on the file's modification time *and* its
     * length, because either alone is guessable: mtime has one-second granularity on some
     * filesystems, and a rewrite that changes only a key's hex digits keeps the length. Together
     * they are enough for a file that is rewritten by a person, not by a loop.
     *
     * It has to be invalidated across processes, not just within one: the UI is in the main
     * process and `SyncService` is in `:sync`, and both write this file. That is why the
     * stamp is taken from the file rather than from a flag, because a write by the other process
     * moves the mtime, which is all a reader needs to see. [save] additionally clears it outright,
     * because a write and the read that follows it can land inside the same mtime tick.
     */
    private var cached: Properties? = null
    private var cachedStamp = -1L
    private var cachedLength = -1L

    /** Raw merged properties (defaults + file), without validation. */
    fun raw(ctx: Context): Properties {
        synchronized(classLock) {
            val f = File(ctx.filesDir, NAME)
            val modified = f.lastModified()
            val length = f.length()
            stamp = modified       // the anchor for a key whose activation time was never written
            // A copy every time, never the cached object: callers mutate what they get back (save()
            // merges into it, the UI overwrites fields before validating), and handing out the cache
            // itself would let one caller's edits become the next caller's file contents.
            val c = cached
            if (c != null && modified == cachedStamp && length == cachedLength) {
                val copy = Properties()
                copy.putAll(c)
                return copy
            }
            val p = parse(f)
            cached = p
            cachedStamp = modified
            cachedLength = length
            val copy = Properties()
            copy.putAll(p)
            return copy
        }
    }

    /** Forget this process's cached parse. [save] calls it on both sides of its write. */
    private fun invalidate() {
        synchronized(classLock) {
            cached = null
            cachedStamp = -1L
            cachedLength = -1L
        }
    }

    /** The defaults, then the file laid over them. The part [raw] caches. */
    private fun parse(f: File): Properties {
        val p = Properties()
        for (s in Setting.ALL) p.setProperty(s.key, s.default)
        if (f.exists()) {
            try {
                f.reader().use { inp -> p.load(inp) }
            } catch (e: Exception) {
                // Never silently: falling back to the defaults means falling back to psk="", which
                // fails validation, which the user sees as "invalid config" with nothing in the log
                // to say the file could not be read at all. The two have opposite fixes.
                Logger.w("config: cannot read $NAME, falling back to defaults: $e")
            }
        }
        return p
    }

    /** Validates, then writes files/clipsync.conf. Returns the parsed config. See [saveIf]. */
    @Throws(IOException::class)
    fun save(ctx: Context, values: Properties): Config = checkNotNull(saveIf(ctx, values) { true })

    /**
     * [save], if what is stored still is what the caller decided on: `still` looks at the stored
     * values, and nothing is written when it says no.
     *
     * Read, ask, merge and replace are one step under [AtomicFile.locked], because the settings screen and
     * the service both save and each keeps the other's values by merging over what it has read.
     * The read is a fresh one: the cache tells a change by stamp and length, and a rotation in the
     * other process can leave both as they were.
     *
     * Atomically, through [AtomicFile.write]: this file carries the PSK, it is rewritten
     * every time a peer reports a key schedule, and a process killed halfway through an in-place
     * rewrite leaves a key file that no longer parses, which the service reports as "invalid
     * config" and which survives every restart, so the only way out is to pair every device again.
     */
    @Throws(IOException::class)
    internal fun saveIf(ctx: Context, values: Properties, still: (Properties) -> Boolean): Config? {
        val file = File(ctx.filesDir, NAME)
        return AtomicFile.locked(file) {
            invalidate()
            val p = raw(ctx)
            if (!still(p)) return@locked null
            for (k in values.stringPropertyNames()) p.setProperty(k, values.getProperty(k).trim())
            val c = Config.from(p)                // throws before anything is written
            // Through a writer, which is UTF-8, as is the reader in parse. The forms that take a stream are
            // Latin-1. Storing flushes it.
            AtomicFile.write(file) { out -> p.store(out.writer(), "written by ClipSync") }
            invalidate()       // the next raw() must see what was just written, mtime tick or not
            c
        }
    }
}

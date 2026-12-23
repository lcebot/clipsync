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

    /**
     * The configuration file's modification time as of the last read, or 0 if it does not exist.
     *
     * Kept here because [Keys.Schedule.from] is handed a [Properties] and has no file to ask. It is the anchor
     * for a key whose activation time was never written.
     */
    @Volatile
    internal var stamp = 0L
        private set

    /**
     * The defaults, with the file laid over them, without validation. Read anew every time, because both
     * processes write the file. It is small, but a file all the same, so on a main thread only the start of
     * the service reads it.
     */
    fun raw(ctx: Context): Properties {
        val f = File(ctx.filesDir, NAME)
        stamp = f.lastModified()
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
            val p = raw(ctx)
            if (!still(p)) return@locked null
            for (k in values.stringPropertyNames()) p.setProperty(k, values.getProperty(k).trim())
            val c = Config.from(p)                // throws before anything is written
            // Through a writer, which is UTF-8, as is the reader in raw. The forms that take a stream are
            // Latin-1. Storing flushes it.
            AtomicFile.write(file) { out -> p.store(out.writer(), "written by ClipSync") }
            c
        }
    }
}

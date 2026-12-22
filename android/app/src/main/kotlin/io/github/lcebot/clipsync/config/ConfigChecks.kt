package io.github.lcebot.clipsync.config

/**
 * What a setting may hold: one check per field, null when the text is good, and the forms a value is
 * brought into. The settings screen runs these on every keystroke and [Config.from] on what is stored,
 * so the two cannot disagree. `clipsync.config.checks` on Windows holds the same rules.
 */
object ConfigChecks {
    val THREAD_STEPS = intArrayOf(1, 2, 4, 8, 16)
    val BROWSE_STEPS_MS = intArrayOf(1000, 2000, 3000, 4000, 6000, 8000, 10000)

    // ------------------------------------------------------------------ peers list
    /**
     * Splits the stored form. Comma-separated and not colon-separated for a reason: an IPv6 literal
     * is nothing but colons. Blanks are dropped and repeats collapse, so a list that round-trips
     * through the UI cannot grow empty rows.
     */
    fun peerList(stored: String): MutableList<String> {
        val out = LinkedHashSet<String>()
        for (s in stored.split(",")) {
            val t = normalisePeer(s)
            if (!t.isEmpty()) out.add(t)
        }
        return ArrayList(out)
    }

    fun storePeers(peers: List<String>): String {
        return peers.joinToString(",")
    }

    /** Trims, drops a bracketed IPv6's brackets, and lower-cases so duplicates compare equal. */
    fun normalisePeer(s: String): String {
        var t = s.trim()
        if (t.startsWith("[") && t.endsWith("]") && t.length > 2) t = t.substring(1, t.length - 1)
        return t.lowercase()
    }

    // ------------------------------------------------------------------ field checks (null = ok)
    /**
     * One entry of the peers list: a host name, an IPv4 literal or an IPv6 literal. The field does
     * not require dynamic DNS; a static address, a LAN address, a `.local` name or a VPN address
     * are all equally valid, and all are resolved the same way.
     */
    fun checkPeer(s: String): ConfigProblem? {
        val t = normalisePeer(s)
        if (t.isEmpty()) return ConfigProblem.Required
        if (t.contains("://")) return ConfigProblem.WithScheme
        if (t.contains("%")) return ConfigProblem.InterfaceName
        if (isIpLiteral(t)) return null                 // covers IPv4 and every IPv6 form
        // only now can a colon mean a port: an IPv6 literal is nothing but colons
        if (t.matches(Regex(".+:\\d+"))) return ConfigProblem.PortInAddress
        val h = if (t.endsWith(".")) t.substring(0, t.length - 1) else t   // a trailing dot is legal
        if (h.length > 253) return ConfigProblem.HostTooLong
        for (label in h.split(".")) {
            if (label.isEmpty() || label.length > 63) return ConfigProblem.BadHostName
            if (label.startsWith("-") || label.endsWith("-")) return ConfigProblem.BadHostName
            if (!label.matches(Regex("[a-z0-9-]+"))) return ConfigProblem.BadHostName
        }
        return null
    }

    /**
     * The whole peer list: every entry valid, no repeats, and at least one entry. An address of this
     * device is no problem: it cannot be told by its spelling, and the dialer finds out by the
     * `device` the handshake proves.
     */
    fun checkAddresses(stored: String): ConfigProblem? {
        val seen = ArrayList<String>()
        var any = false
        for (s in stored.split(",")) {
            if (s.trim().isEmpty()) continue
            any = true
            val problem = checkPeer(s)
            if (problem != null) return problem
            val t = normalisePeer(s)
            if (seen.contains(t)) return ConfigProblem.ListedTwice(t)
            seen.add(t)
        }
        if (!any) return ConfigProblem.NeedsAddress
        return null
    }

    /**
     * Literal address in any form the platform accepts: dotted quad, full or compressed IPv6,
     * with brackets already stripped.
     *
     * [android.net.InetAddresses.isNumericAddress] and not `InetAddress.getByName`:
     * the latter performs a DNS lookup for anything that is not a literal, and this runs on the UI
     * thread on every keystroke. "abc" is all hex digits and also a perfectly good host name, so no
     * amount of pattern-matching first makes that safe.
     */
    private fun isIpLiteral(s: String): Boolean {
        return try {
            android.net.InetAddresses.isNumericAddress(s)
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /**
     * A PC pairs on one of the eight ports after this one (clipsync.config.checks.PAIR_PORT_SPAN), and the port
     * travels with the key, so there is room for them on every device.
     */
    fun checkPort(s: String): ConfigProblem? {
        return checkRange(s, 1, 65535 - 8, "")
    }

    /** [checkPsk], but "no key" is a legal answer, which it is for a successor, not for a PSK. */
    fun checkPskOrEmpty(s: String): ConfigProblem? {
        return if (s.trim().isEmpty()) null else checkPsk(s)
    }

    fun checkPsk(s: String): ConfigProblem? {
        val t = s.trim()
        if (t.isEmpty()) return ConfigProblem.Required
        if (t.length != 64) return ConfigProblem.PskLength(t.length)
        if (!t.lowercase().matches(Regex("[0-9a-f]+"))) return ConfigProblem.PskNotHex
        return null
    }

    fun checkPath(s: String): ConfigProblem? {
        val t = s.trim()
        if (t.isEmpty()) return ConfigProblem.Required
        return resolvePath(t).second
    }

    /** Integer in [min, max]; unit only decorates the message. */
    fun checkRange(s: String, min: Long, max: Long, unit: String): ConfigProblem? {
        val t = s.trim()
        if (t.isEmpty()) return ConfigProblem.Required
        val v: Long
        try {
            v = t.toLong()
        } catch (e: NumberFormatException) {
            return ConfigProblem.NotWholeNumber
        }
        if (v < min || v > max) return ConfigProblem.OutOfRange(min, max, unit)
        return null
    }

    /** The LAN's file limit against the internet's, both in bytes and in range. See [ConfigProblem.BelowFileLimit]. */
    fun checkLanLimit(lan: Long, internet: Long): ConfigProblem? {
        return if (lan < internet) ConfigProblem.BelowFileLimit(internet / (1024 * 1024)) else null
    }

    /** Nearest of 1, 2, 4, 8, 16. */
    fun snapThreads(n: Int): Int {
        var best = THREAD_STEPS[0]
        for (s in THREAD_STEPS) if (Math.abs(s - n) < Math.abs(best - n)) best = s
        return best
    }

    /** Nearest of the browse-time steps. */
    fun snapBrowse(ms: Int): Int {
        var best = BROWSE_STEPS_MS[0]
        for (s in BROWSE_STEPS_MS) if (Math.abs(s - ms) < Math.abs(best - ms)) best = s
        return best
    }

    /**
     * "/storage/emulated/0/Download/ClipSync" becomes "Download/ClipSync". MediaStore can only create
     * files for us under the well-known top-level folders; for arbitrary content that means
     * Download/ or Documents/ (Pictures/, Movies/, Music/ reject non-matching MIME types).
     */
    fun relativePathOf(abs: String): String {
        val (path, problem) = resolvePath(abs)
        if (problem != null) throw IllegalArgumentException(problem.toString())
        return path
    }

    /** The relative path [relativePathOf] gives, or why there is none. */
    private fun resolvePath(abs: String): Pair<String, ConfigProblem?> {
        val root = android.os.Environment.getExternalStorageDirectory().path
        var s = abs.replace('\\', '/').trim()
        while (s.endsWith("/")) s = s.substring(0, s.length - 1)
        for (prefix in arrayOf("$root/", "/sdcard/", "/storage/emulated/0/", "/storage/self/primary/")) {
            if (s.startsWith(prefix)) { s = s.substring(prefix.length); break }
        }
        if (s.startsWith("/")) return s to ConfigProblem.NotInternalStorage(root)
        if (s.isEmpty() || s.contains("..")) return s to ConfigProblem.NotAFolder
        val top = if (s.contains("/")) s.substring(0, s.indexOf('/')) else s
        if (top != "Download" && top != "Documents") return s to ConfigProblem.NotDownloadOrDocuments
        return s to null
    }
}

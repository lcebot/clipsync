package io.github.lcebot.clipsync.config

/**
 * Why a setting is refused, kept as a value rather than a sentence so the screen can word it in the
 * reader's language while the log and the sync process keep the English of [toString].
 */
sealed interface ConfigProblem {
    data object Required : ConfigProblem {
        override fun toString() = "required"
    }

    data object NotWholeNumber : ConfigProblem {
        override fun toString() = "must be a whole number"
    }

    /** [unit] decorates the English only; the screen names the unit in the field's label. */
    data class OutOfRange(val min: Long, val max: Long, val unit: String) : ConfigProblem {
        override fun toString() = "must be $min to $max" + if (unit.isEmpty()) "" else " $unit"
    }

    data class PskLength(val given: Int) : ConfigProblem {
        override fun toString() = "must be 64 hex characters ($given given)"
    }

    data object PskNotHex : ConfigProblem {
        override fun toString() = "must be hex digits only (0-9, a-f)"
    }

    data object WithScheme : ConfigProblem {
        override fun toString() = "just the host or address, without http://"
    }

    data object InterfaceName : ConfigProblem {
        override fun toString() = "an interface name means nothing on another device"
    }

    data object PortInAddress : ConfigProblem {
        override fun toString() = "the port has its own field"
    }

    data object HostTooLong : ConfigProblem {
        override fun toString() = "too long for a host name"
    }

    data object BadHostName : ConfigProblem {
        override fun toString() = "not a valid host name"
    }

    data class ListedTwice(val address: String) : ConfigProblem {
        override fun toString() = "listed twice: $address"
    }

    data class IsSelf(val address: String) : ConfigProblem {
        override fun toString() = "that is this device: $address"
    }

    data object NeedsAddress : ConfigProblem {
        override fun toString() = "add an address, or turn direct connections off"
    }

    data object NoPath : ConfigProblem {
        override fun toString() = "turn on local network discovery or direct connections"
    }

    data class NotInternalStorage(val root: String) : ConfigProblem {
        override fun toString() = "must be on internal storage ($root/…)"
    }

    data object NotAFolder : ConfigProblem {
        override fun toString() = "must name a folder under Download/ or Documents/"
    }

    data object NotDownloadOrDocuments : ConfigProblem {
        override fun toString() = "must be under Download/ or Documents/"
    }

    /**
     * The LAN limit is below the internet one. A device on the LAN is never the one a copy is too
     * large for while a device over the internet takes it, and the share sheet's "Copy on LAN"
     * relies on that.
     */
    data class BelowFileLimit(val mb: Long) : ConfigProblem {
        override fun toString() = "can't be less than the File limit ($mb MB)"
    }
}

/**
 * A configuration refused by Config.from, naming the key that caused it. The message keeps the
 * "key: problem" form the log has always shown.
 */
class ConfigRefused(val key: String, val problem: ConfigProblem) : IllegalArgumentException("$key: $problem")

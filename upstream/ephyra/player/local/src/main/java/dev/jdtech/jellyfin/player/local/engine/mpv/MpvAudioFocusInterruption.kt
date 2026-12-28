package dev.jdtech.jellyfin.player.local.engine.mpv

/**
 * Application-thread state for one focus interruption. Duplicate losses are idempotent.
 * A duck notification cannot replace the stronger existing transient pause.
 */
internal class MpvAudioFocusInterruption {
    data class Previous(val ducked: Boolean, val suspended: Boolean)

    private var ducked = false
    private var suspended = false

    /** True only when one new attenuation must be queued. */
    fun duck(): Boolean {
        if (ducked || suspended) return false
        ducked = true
        return true
    }

    /** True only when a new transient pause must be queued. */
    fun suspendPlayback(): Boolean {
        if (suspended) return false
        suspended = true
        return true
    }

    /** Consume the restoration obligations before invoking external listeners. */
    fun clear(): Previous {
        val previous = Previous(ducked, suspended)
        ducked = false
        suspended = false
        return previous
    }
}

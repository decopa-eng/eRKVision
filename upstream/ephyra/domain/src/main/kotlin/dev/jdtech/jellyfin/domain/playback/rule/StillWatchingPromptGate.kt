package dev.jdtech.jellyfin.domain.playback.rule

/** One outstanding user decision. Identity and deadline are both required.
 * Confined to the player's event thread, like the other playback trackers.
 */
class StillWatchingPromptGate {
    data class Prompt(val id: String, val endsAtMs: Long)
    enum class Confirmation { STALE, EXPIRED, ACCEPTED }

    var active: Prompt? = null
        private set

    fun open(id: String, endsAtMs: Long): Prompt? {
        require(id.isNotBlank())
        if (active != null) return null
        return Prompt(id, endsAtMs).also { active = it }
    }

    fun confirm(id: String, nowMs: Long): Confirmation {
        val prompt = active ?: return Confirmation.STALE
        if (prompt.id != id) return Confirmation.STALE
        active = null
        return if (nowMs < prompt.endsAtMs) Confirmation.ACCEPTED else Confirmation.EXPIRED
    }

    fun dismiss(id: String): Boolean {
        if (active?.id != id) return false
        active = null
        return true
    }

    fun invalidate(): Boolean {
        if (active == null) return false
        active = null
        return true
    }
}

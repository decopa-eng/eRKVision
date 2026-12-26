package dev.jdtech.jellyfin.core.presentation.household

/** A terminal local playback failure cannot be reversed by a delayed renderer callback. */
internal enum class LocalRenderFailure { FIRST_FRAME_TIMEOUT, PLAYER_ERROR, SETUP_ERROR }

internal class LocalRenderState private constructor(
    val canRecord: Boolean,
    val failure: LocalRenderFailure?,
) {
    fun firstFrame(): LocalRenderState = if (failure != null) this else RENDERED
    fun fail(reason: LocalRenderFailure): LocalRenderState =
        if (failure != null) this else LocalRenderState(false, reason)

    companion object {
        val AWAITING = LocalRenderState(false, null)
        private val RENDERED = LocalRenderState(true, null)
    }
}

/** Monotonic first-frame budget. Only time spent with a foreground play request counts. */
internal class LocalFirstFrameBudget(timeoutMs: Long = 30_000L) {
    private var remainingMs = timeoutMs.also { require(it > 0) }
    private var activeSince: Long? = null

    fun setActive(active: Boolean, nowMs: Long) {
        val start = activeSince
        if (start != null) remainingMs = (remainingMs - elapsed(start, nowMs)).coerceAtLeast(0)
        activeSince = if (active) nowMs else null
    }

    /** Null means suspended, zero means exhausted, positive means remaining active time. */
    fun remainingActiveMs(nowMs: Long): Long? {
        if (remainingMs == 0L) return 0L
        return activeSince?.let { (remainingMs - elapsed(it, nowMs)).coerceAtLeast(0) }
    }

    fun expired(nowMs: Long): Boolean = remainingActiveMs(nowMs) == 0L

    private fun elapsed(start: Long, now: Long): Long = (now - start).coerceAtLeast(0)
}

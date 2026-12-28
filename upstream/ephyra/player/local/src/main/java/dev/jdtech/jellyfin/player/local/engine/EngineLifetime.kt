package dev.jdtech.jellyfin.player.local.engine

import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * One engine's lifetime inside the larger playback session. Called on the player application
 * thread. In particular, MPV's settings collector must not outlive the native player when
 * the session changes engines. Closing an engine does not cancel the surrounding session.
 */
internal class EngineLifetime private constructor(
    val enginePlayer: EnginePlayer,
    val engineId: PlayerEngineId,
    private val job: Job,
) {
    private var released = false

    /** Invalidate engine-owned work before releasing native resources; do this at most once. */
    fun release() {
        if (released) return
        released = true
        job.cancel()
        enginePlayer.player.release()
    }

    /** A malformed candidate aliases an already owned player. Cancel only its collectors. */
    fun abandonSharedPlayer() {
        if (released) return
        released = true
        job.cancel()
    }

    companion object {
        fun create(engine: PlayerEngine, config: PlayerEngineConfig): EngineLifetime {
            val parent = requireNotNull(config.scope.coroutineContext[Job]) {
                "An owned playback session job is required"
            }
            check(parent.isActive) { "Playback session has ended" }
            val job = SupervisorJob(parent)
            val scope = CoroutineScope(config.scope.coroutineContext + job)
            return try {
                EngineLifetime(engine.create(config.copy(scope = scope)), engine.id, job)
            } catch (error: Throwable) {
                job.cancel()
                throw error
            }
        }
    }
}

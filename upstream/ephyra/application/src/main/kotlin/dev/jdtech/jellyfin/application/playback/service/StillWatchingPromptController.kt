package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.domain.playback.rule.StillWatchingPromptGate
import dev.jdtech.jellyfin.domain.playback.rule.StillWatchingPromptGate.Confirmation
import dev.jdtech.jellyfin.domain.playback.rule.StillWatchingPromptGate.Prompt
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Owns the lifetime of a still-watching decision, including its scheduled expiration.
 * All calls and the supplied scope must use the same player event thread. The elapsed
 * clock, publication and pause/report operation are supplied by the presentation adapter.
 */
class StillWatchingPromptController(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val publish: (Prompt?) -> Unit,
    private val newId: () -> String = { Uuid.random().toString() },
    private val waitFor: suspend (Long) -> Unit = { delay(it) },
) {
    private val gate = StillWatchingPromptGate()
    private var timeout: Job? = null
    val hasActive: Boolean get() = gate.active != null

    /** Reserve first so synchronous player callbacks cannot open a second decision. */
    fun open(endsAtMs: Long, beforePublish: () -> Unit): Boolean {
        if (hasActive) return false
        val prompt = gate.open(newId(), endsAtMs) ?: return false
        try {
            beforePublish()
        } catch (error: Throwable) {
            dismiss(prompt.id)
            throw error
        }
        if (gate.active != prompt) return false
        // Pausing and reporting can consume the remaining decision interval.
        // Keep playback paused, but never publish an already expired decision.
        if (nowMs() >= prompt.endsAtMs) {
            dismiss(prompt.id)
            return false
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            while (gate.active == prompt) {
                val remaining = prompt.endsAtMs - nowMs()
                if (remaining <= 0L) {
                    dismiss(prompt.id)
                    break
                }
                waitFor(remaining)
            }
        }
        timeout = job
        publish(prompt)
        job.start()
        return true
    }

    /** Return the exact confirmation timestamp only for a timely, consumed decision. */
    fun confirm(id: String): Long? {
        val now = nowMs()
        return when (gate.confirm(id, now)) {
            Confirmation.STALE -> null
            Confirmation.EXPIRED -> {
                clear()
                null
            }
            Confirmation.ACCEPTED -> {
                clear()
                now
            }
        }
    }

    fun dismiss(id: String) {
        if (gate.dismiss(id)) clear()
    }

    fun invalidate() {
        if (gate.invalidate()) clear()
    }

    private fun clear() {
        timeout?.cancel()
        timeout = null
        publish(null)
    }
}

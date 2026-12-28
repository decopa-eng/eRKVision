package dev.jdtech.jellyfin.player.local.presentation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Serial ownership of user navigation on the player's application thread.
 * Launch in the session scope, not the preceding navigation's child scope, so
 * an episode lookup can replace itself with a fresh initial load.
 * Callers must check cancellation after suspended work before publishing results.
 */
internal class PlaybackNavigation(private val scope: CoroutineScope) {
    private var job: Job? = null
    private var closed = false
    val isActive: Boolean get() = job?.isActive == true

    fun launch(block: suspend CoroutineScope.() -> Unit) {
        if (closed) return
        val old = job
        // Publish the new owner before either cancellation callbacks or execution can reenter.
        val next = scope.launch(start = CoroutineStart.LAZY, block = block)
        job = next
        old?.cancel()
        next.start()
    }

    fun close() {
        closed = true
        val old = job
        job = null
        old?.cancel()
    }
}

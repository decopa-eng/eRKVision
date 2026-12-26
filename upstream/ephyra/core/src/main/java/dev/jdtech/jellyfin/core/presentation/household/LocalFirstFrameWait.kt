package dev.jdtech.jellyfin.core.presentation.household

import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Called on the main/player thread. The caller owns the render-state listener and player.
 * No automatic resume, no periodic inactive polling and no extension of the cumulative budget.
 */
internal suspend fun awaitLocalFirstFrame(
    player: Player,
    lifecycle: Lifecycle,
    timeoutMs: Long = 30_000L,
    renderState: () -> LocalRenderState,
): Boolean {
    val budget = LocalFirstFrameBudget(timeoutMs)
    val events = Channel<Unit>(Channel.CONFLATED)
    fun updateBudget() {
        budget.setActive(
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && player.playWhenReady,
            SystemClock.elapsedRealtime(),
        )
        events.trySend(Unit)
    }
    val observer = LifecycleEventObserver { _, _ -> updateBudget() }
    val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = updateBudget()
        override fun onRenderedFirstFrame() { events.trySend(Unit) }
        override fun onPlayerError(error: PlaybackException) { events.trySend(Unit) }
    }
    player.addListener(listener)
    try {
        lifecycle.addObserver(observer)
        updateBudget()
        while (renderState() == LocalRenderState.AWAITING && player.playerError == null) {
            val remaining = budget.remainingActiveMs(SystemClock.elapsedRealtime())
            if (remaining == 0L) break
            if (remaining == null) events.receive()
            else withTimeoutOrNull(remaining) { events.receive() }
        }
        return renderState().canRecord && player.playerError == null
    } finally {
        lifecycle.removeObserver(observer)
        player.removeListener(listener)
        events.close()
    }
}

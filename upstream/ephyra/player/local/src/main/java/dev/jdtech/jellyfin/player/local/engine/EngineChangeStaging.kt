package dev.jdtech.jellyfin.player.local.engine

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Prepare an isolated replacement on the application thread; never publish it or start playback.
 * The caller must authorize the exact fresh remote URL, output policy and both track inventories,
 * quiesce the original player, and invalidate ownership on every session/load/navigation change.
 * No user-facing fallback is enabled by this staging component.
 */
internal class EngineChangeStaging(
    private val timeoutMs: Long = 10_000L,
    private val pollMs: Long = 50L,
) {
    init {
        require(timeoutMs in 1L..30_000L && pollMs in 1L..1_000L)
    }

    /**
     * A non-null return transfers candidate lifetime ownership to the caller, with the attempt
     * still pending. Caller must consume the attempt and recheck all facts before publication,
     * or release the candidate. No suspension is permitted between final recheck and handoff.
     * Timeout, cancellation, rejection and exceptions release an allocated candidate here.
     */
    suspend fun prepare(
        admission: EngineChangeAdmission,
        attempt: EngineChangeAdmission.Attempt,
        snapshot: EngineChangePlaybackState,
        expected: MediaItem,
        engine: PlayerEngine,
        config: PlayerEngineConfig,
        observed: () -> EngineChangeAdmission.Identity?,
        inventoryComplete: (Player) -> Boolean,
        positionToleranceMs: Long,
    ): EngineLifetime? {
        var lifetime: EngineLifetime? = null
        var transferred = false
        var claimed = false
        fun owns(): Boolean = observed()?.let { admission.isPending(attempt, it) } == true
        try {
            currentCoroutineContext().ensureActive()
            val initial = observed() ?: return null
            if (!admission.beginPreparation(attempt, initial)) return null
            claimed = true
            val configuration = expected.localConfiguration ?: return null
            val uri = configuration.uri
            if (!owns() || snapshot.identity != attempt.identity ||
                expected.mediaId != snapshot.identity.itemId.asString() ||
                uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() ||
                uri.userInfo != null || configuration.drmConfiguration != null ||
                configuration.subtitleConfigurations.isNotEmpty() ||
                engine.id != PlayerEngineId.MPV || config.localDocumentOnly ||
                config.audioProcessing != SessionAudioProcessing.PRESERVE_OUTPUT ||
                config.audioDelayPreview != SessionAudioDelayPreview.DISABLED ||
                positionToleranceMs !in 0L..1_000L
            ) return null

            // Allocate outside the timeout result so cancellation cannot lose the resource.
            val candidate = EngineLifetime.create(engine, config.copy(deferInitialAudioFocus = true))
            lifetime = candidate
            val adapter = candidate.enginePlayer
            val player = adapter.player
            check(Looper.myLooper() === player.applicationLooper)
            val readback = adapter as? EngineChangeReadbackProvider ?: return null
            if (!owns() || !readback.beginEngineChangeStaging()) return null

            val verified = withTimeoutOrNull(timeoutMs) {
                player.playWhenReady = false
                player.setMediaItem(expected, snapshot.positionMs)
                player.prepare()
                var applied = false
                while (owns()) {
                    currentCoroutineContext().ensureActive()
                    if (player.playerError != null || player.playWhenReady || player.isPlaying ||
                        player.currentMediaItem != expected || player.mediaItemCount != 1 ||
                        player.currentMediaItemIndex != 0 || player.playbackState == Player.STATE_ENDED
                    ) {
                        Timber.tag("EngineStage").d("Candidate invalid: error=%s state=%d count=%d index=%d paused=%b",
                            player.playerError?.errorCode, player.playbackState, player.mediaItemCount,
                            player.currentMediaItemIndex, !player.playWhenReady)
                        return@withTimeoutOrNull false
                    }
                    if (player.playbackState == Player.STATE_READY && inventoryComplete(player)) {
                        if (!applied) {
                            val parameters = snapshot.replacementTrackParameters(
                                snapshot.identity, player.currentTracks, player.trackSelectionParameters, true,
                            ) ?: return@withTimeoutOrNull false
                            player.trackSelectionParameters = parameters
                            player.playbackParameters = PlaybackParameters(snapshot.speed)
                            adapter.setSubtitleDelayMs(snapshot.subtitleDelayMs)
                            applied = true
                        }
                        if (!owns()) return@withTimeoutOrNull false
                        // At most one native query in flight. A missing callback is bounded
                        // by the same timeout; a late callback completes only this private result.
                        val pending = CompletableDeferred<EngineChangeNativeReadback?>()
                        if (!readback.requestEngineChangeReadback(expected) { pending.complete(it) }) {
                            return@withTimeoutOrNull false
                        }
                        val native = pending.await() ?: run {
                            Timber.tag("EngineStage").d("Native readback unavailable")
                            return@withTimeoutOrNull false
                        }
                        if (!owns()) return@withTimeoutOrNull false
                        if (snapshot.verifiesPreparedReplacement(snapshot.identity, expected,
                                player, native, inventoryComplete(player), positionToleranceMs)) {
                            return@withTimeoutOrNull true
                        }
                    }
                    delay(pollMs)
                }
                false
            } == true
            currentCoroutineContext().ensureActive()
            if (!verified || !owns()) {
                Timber.tag("EngineStage").d("Candidate did not qualify")
                return null
            }
            transferred = true
            return candidate
        } finally {
            if (!transferred) {
                if (claimed) admission.cancel(attempt)
                try {
                    lifetime?.release()
                } catch (error: Exception) {
                    // Do not mask cancellation or the original preparation failure.
                    Timber.e("Replacement engine cleanup failed: %s", error.javaClass.simpleName)
                }
            }
        }
    }
}

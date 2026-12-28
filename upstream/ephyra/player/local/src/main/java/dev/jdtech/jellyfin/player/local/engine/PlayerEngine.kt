package dev.jdtech.jellyfin.player.local.engine

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient

/**
 * Session-scoped, mutually exclusive output intent. PRESERVE_OUTPUT leaves the engine's
 * existing output policy untouched; it does not certify encoded passthrough.
 * PCM modes are explicit opt-ins for eligible decoded stereo, not a downmix request.
 */
enum class SessionAudioProcessing { PRESERVE_OUTPUT, PCM_NIGHT, PCM_CENTRE }

/** Experimental session-local request, never a persisted preference or engine switch. */
enum class SessionAudioDelayPreview { DISABLED, LOCAL_FILE, LOCAL_FILE_AND_CONTENT }

/**
 * What an engine needs from the player session that builds it (#764). The engine reads its own
 * settings from `AppPreferences`; this holds the rest.
 *
 * @param httpClient the client media is streamed through (`MediaHttpClient`).
 * @param subtitleDelayUs the subtitle delay of the playing item, read on the playback thread.
 * @param itemDurationUs the playing item's duration, read on the playback thread.
 * @param subtitleDelayUsFor the subtitle delay of an item by its media id, read on the playback
 *   thread: only the playing item has one.
 * @param scope lives as long as the player session: the engine collects settings in it.
 */
data class PlayerEngineConfig(
    val httpClient: OkHttpClient,
    val subtitleDelayUs: () -> Long,
    val itemDurationUs: () -> Long,
    val subtitleDelayUsFor: (mediaId: String) -> Long,
    val scope: CoroutineScope,
    val audioProcessing: SessionAudioProcessing = SessionAudioProcessing.PRESERVE_OUTPUT,
    val audioDelayPreview: SessionAudioDelayPreview = SessionAudioDelayPreview.DISABLED,
    val localDocumentOnly: Boolean = false,
    /** A paused replacement must not acquire system audio focus during construction. */
    val deferInitialAudioFocus: Boolean = false,
) {
    /** The local-only transport guard exists in ExoEngine, not in native MPV.
     * Reject an unsupported backend before creating any player or starting a load. */
    internal fun requireLocalTransportSupport(engine: PlayerEngineId) {
        require(!localDocumentOnly || engine == PlayerEngineId.EXOPLAYER) {
            "Local document transport is not supported by this engine"
        }
    }

    init {
        require(audioDelayPreview == SessionAudioDelayPreview.DISABLED ||
            audioProcessing == SessionAudioProcessing.PRESERVE_OUTPUT) {
            "Experimental audio delay and PCM processing are mutually exclusive"
        }
    }
}

/** A running engine. [player] is what the rest of the player uses. */
interface EnginePlayer {
    val player: Player

    /** Evidence of processed nonempty stereo PCM since the processor's last flush/reset.
     * Not evidence of physical sound, current route, or original encoded output. */
    val stereoPcmProcessedSinceFlush: Boolean get() = false

    /** Shifts subtitles by [delayMs] (positive = later, negative = earlier). */
    fun setSubtitleDelayMs(delayMs: Int)

    /**
     * Experimental request on the player thread, for the current item only.
     * True means queued, not applied; a delivered value is native readback, null is
     * unavailable. Superseded or released requests may have no callback.
     * Unsupported engines reject synchronously without delivering a callback.
     */
    fun requestAudioDelayPreview(mediaId: String, delayMs: Int, result: (Int?) -> Unit): Boolean = false

    /**
     * CE (#870): whether replacing the playlist reports a media item transition also when the
     * playing item stays the same (a quality or transcode audio switch), as ExoPlayer does with
     * `MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED`. Without one, the caller reports the new
     * stream itself.
     */
    val transitionsOnReplacedPlaylist: Boolean
        get() = true

    /** Called when an item becomes ready, for settings the engine drops on load. */
    fun onItemReady() {}

    /**
     * Zooms the picture to fill the screen, or back to fit.
     *
     * @return `false` when the engine leaves the zoom to the view (the `PlayerView` resize mode).
     */
    fun setZoomMode(enabled: Boolean): Boolean = false

    /**
     * True when preparing the player again can recover from [error] (ExoPlayer has ruled out the
     * audio decoder that failed, or turned tunneling off for an audio track the tunnel output
     * refused, #924). The caller then calls `player.prepare()` and stops handling the error; the
     * engine does not retry itself. False for everything else.
     */
    fun onPlayerError(error: PlaybackException): Boolean = false

    /** Evidence of a current video renderer decoder failure, not permission to switch engines. */
    fun isCurrentVideoDecoderFailure(error: PlaybackException): Boolean = false

    /**
     * CE (#853): adds [subtitle], a local file, to the item that plays, without loading the item
     * again. False when the engine cannot: the caller then loads the item again with the file in
     * its media item (ExoPlayer, whose subtitle files are sources merged with the stream's).
     */
    fun addSubtitleFile(subtitle: MediaItem.SubtitleConfiguration): Boolean = false
}

/** Builds an engine. Hilt binds one per [PlayerEngineId] (`engine.di.EngineModule`). */
interface PlayerEngine {
    val id: PlayerEngineId

    /** Called once per player session: the [EnginePlayer.player] lives as long as the session. */
    fun create(config: PlayerEngineConfig): EnginePlayer
}

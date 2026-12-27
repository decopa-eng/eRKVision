package dev.jdtech.jellyfin.player.local.engine.exo

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import dev.jdtech.jellyfin.player.local.mapping.isEngineChangeDecoderCandidate

/**
 * Called on the player's application thread. Generic decoder error codes alone do not identify
 * video: require the current error object, a renderer failure, a video sample format and a valid
 * renderer index whose actual track type is video. Missing evidence means no candidate.
 * The caller still owns item/load generation, recovery precedence and all switch policy.
 */
internal fun isCurrentExoVideoDecoderFailure(player: ExoPlayer, error: PlaybackException): Boolean {
    val exoError = error as? ExoPlaybackException ?: return false
    if (player.playerError !== exoError || exoError.type != ExoPlaybackException.TYPE_RENDERER ||
        !isEngineChangeDecoderCandidate(exoError.errorCode, true) ||
        !MimeTypes.isVideo(exoError.rendererFormat?.sampleMimeType)
    ) return false
    val index = exoError.rendererIndex
    return index in 0 until player.rendererCount &&
        player.getRendererType(index) == C.TRACK_TYPE_VIDEO
}

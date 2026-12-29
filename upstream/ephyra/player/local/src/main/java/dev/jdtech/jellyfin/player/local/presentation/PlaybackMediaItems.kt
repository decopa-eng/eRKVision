package dev.jdtech.jellyfin.player.local.presentation

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.local.domain.ServerFrameRate
import dev.jdtech.jellyfin.player.local.mapping.mediaMetadata
import kotlinx.coroutines.CancellationException

/** Build without publishing a report; staging must never change the active stream's reporting. */
internal fun PlayerItem.buildPlaybackMediaItem(
    artwork: Uri?,
    subtitles: List<MediaItem.SubtitleConfiguration>,
): MediaItem = MediaItem.Builder()
    .setMediaId(itemId.asString())
    .setUri(mediaSourceUri)
    .setMediaMetadata(mediaMetadata(artwork))
    .setSubtitleConfigurations(subtitles)
    .setTag(videoFrameRate?.let(::ServerFrameRate))
    .apply { if (isTranscoded) setMimeType(MimeTypes.APPLICATION_M3U8) }
    .build()

/** An initial item must be built before publishing the new queue or starting the engine. */
internal fun stageInitialMediaItem(
    build: () -> MediaItem,
    onFailure: (Exception) -> Unit,
): MediaItem? = try {
    build()
} catch (error: CancellationException) {
    throw error
} catch (error: Exception) {
    onFailure(error)
    null
}

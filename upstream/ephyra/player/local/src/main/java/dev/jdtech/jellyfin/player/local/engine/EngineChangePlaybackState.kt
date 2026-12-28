package dev.jdtech.jellyfin.player.local.engine

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission
import kotlin.math.abs

/**
 * Snapshot and preparation only. Never reuse old backend track-group IDs. Require an authoritative
 * complete track inventory at both ends; an incomplete inventory during a decoder error is not
 * evidence that a track is absent. Exact metadata matching is deliberately conservative:
 * only explicitly known parser aliases are normalized, never ambiguous track identities.
 */
internal data class EngineChangePlaybackState private constructor(
    val identity: EngineChangeAdmission.Identity,
    val positionMs: Long,
    val playWhenReady: Boolean,
    val speed: Float,
    val subtitleDelayMs: Int,
    private val audio: TrackIntent,
    private val text: TrackIntent,
) {
    private sealed interface TrackIntent {
        data object Off : TrackIntent
        data class Selected(val key: TrackKey) : TrackIntent
    }

    private data class TrackKey(
        val label: String?,
        val language: String?,
        val mime: String,
        val codecs: String?,
        val channels: Int,
        val sampleRate: Int,
        val flags: Int,
        val roles: Int,
    )

    /**
     * Pure preparation; returns null before any setter is called if either track cannot be
     * uniquely identified. Only a caller that owns the current attempt may apply this result.
     * The new engine's unrelated track parameters remain untouched.
     */
    fun replacementTrackParameters(
        observed: EngineChangeAdmission.Identity,
        tracks: Tracks,
        parameters: TrackSelectionParameters,
        inventoryComplete: Boolean,
    ): TrackSelectionParameters? {
        if (identity != observed || !inventoryComplete) return null
        val builder = parameters.buildUpon()
        for ((type, intent) in listOf(C.TRACK_TYPE_AUDIO to audio, C.TRACK_TYPE_TEXT to text)) {
            builder.clearOverridesOfType(type)
            when (intent) {
                TrackIntent.Off -> builder.setTrackTypeDisabled(type, true)
                is TrackIntent.Selected -> {
                    val all = candidates(tracks, type)
                    val match = all.filter { it.key == intent.key }.singleOrNull() ?: return null
                    // MPV selects format(0).id, not a Media3 adaptive-group index.
                    val id = match.group.getTrackFormat(match.index).id
                    if (match.group.length != 1 || match.index != 0 || id.isNullOrBlank() ||
                        all.count { it.group.getTrackFormat(it.index).id == id } != 1 ||
                        !match.group.isTrackSupported(match.index)
                    ) return null
                    builder.setTrackTypeDisabled(type, false)
                    builder.setOverrideForType(TrackSelectionOverride(match.group.mediaTrackGroup, match.index))
                }
            }
        }
        return builder.build()
    }

    /**
     * Final readback gate for an exclusively owned, paused single-item candidate.
     * The caller still owns source authorization, generation, output policy and timeout.
     * Neither requested parameters nor cached Media3 position alone prove native application.
     */
    fun verifiesPreparedReplacement(
        observed: EngineChangeAdmission.Identity,
        expectedItem: MediaItem,
        player: Player,
        native: EngineChangeNativeReadback,
        inventoryComplete: Boolean,
        positionToleranceMs: Long,
    ): Boolean {
        val configuration = expectedItem.localConfiguration ?: return false
        val uri = configuration.uri
        if (identity != observed || !inventoryComplete ||
            expectedItem.mediaId != identity.itemId.asString() ||
            uri.scheme !in setOf("http", "https") ||
            configuration.drmConfiguration != null || configuration.subtitleConfigurations.isNotEmpty() ||
            player.currentMediaItem != expectedItem || player.mediaItemCount != 1 ||
            player.currentMediaItemIndex != 0 || player.playbackState != Player.STATE_READY ||
            player.playerError != null || player.playWhenReady || player.isPlaying ||
            !native.paused || !native.seekable || native.seeking || native.ended ||
            native.playlistCount != 1 || native.path != uri.toString() ||
            positionToleranceMs !in 0L..1_000L ||
            !native.positionSeconds.isFinite() || native.positionSeconds < 0.0 ||
            abs(native.positionSeconds * 1_000.0 - positionMs) > positionToleranceMs ||
            player.currentPosition < 0L ||
            abs(player.currentPosition.toDouble() - positionMs) > positionToleranceMs ||
            !native.speed.isFinite() || native.speed.toFloat() != speed ||
            player.playbackParameters.speed != speed || player.playbackParameters.pitch != 1f ||
            !native.subtitleDelaySeconds.isFinite() ||
            abs(native.subtitleDelaySeconds * 1_000.0 - subtitleDelayMs) > 0.5
        ) return false

        val tracks = player.currentTracks
        val parameters = player.trackSelectionParameters
        // Require the target's own uniquely identifiable selection, and actual native aid/sid.
        if (replacementTrackParameters(observed, tracks, parameters, true) != parameters) return false
        return verifiesTrack(tracks, parameters, C.TRACK_TYPE_AUDIO, audio, native.audioId) &&
            verifiesTrack(tracks, parameters, C.TRACK_TYPE_TEXT, text, native.textId)
    }

    private fun verifiesTrack(
        tracks: Tracks,
        parameters: TrackSelectionParameters,
        type: Int,
        intent: TrackIntent,
        nativeId: String,
    ): Boolean {
        if (captureIntent(tracks, parameters, type) != intent) return false
        return when (intent) {
            TrackIntent.Off -> type in parameters.disabledTrackTypes && nativeId == "no"
            is TrackIntent.Selected -> {
                val selected = candidates(tracks, type).singleOrNull {
                    it.group.isTrackSelected(it.index)
                } ?: return false
                val id = selected.group.getTrackFormat(selected.index).id
                id != null && id.toIntOrNull()?.let { it > 0 } == true && nativeId == id
            }
        }
    }

    companion object {
        /** Called on the owning player thread. The caller verifies source/version and generation. */
        fun capture(
            player: Player,
            identity: EngineChangeAdmission.Identity,
            subtitleDelayMs: Int,
            inventoryComplete: Boolean,
        ): EngineChangePlaybackState? {
            if (!inventoryComplete || identity.itemId.asString().isBlank() || identity.sourceId.asString().isBlank() ||
                identity.generation < 0 || player.currentMediaItem?.mediaId != identity.itemId.asString()
            ) return null
            val position = player.currentPosition
            val playback = player.playbackParameters
            val parameters = player.trackSelectionParameters
            // MPV currently applies speed but not arbitrary Media3 pitch. Do not silently lose it.
            if (position < 0 || !playback.speed.isFinite() || playback.speed <= 0f ||
                playback.pitch != 1f || subtitleDelayMs !in -180_000..180_000 ||
                C.TRACK_TYPE_VIDEO in parameters.disabledTrackTypes
            ) return null
            val tracks = player.currentTracks
            val audio = captureIntent(tracks, parameters, C.TRACK_TYPE_AUDIO) ?: return null
            val text = captureIntent(tracks, parameters, C.TRACK_TYPE_TEXT) ?: return null
            return EngineChangePlaybackState(identity, position, player.playWhenReady,
                playback.speed, subtitleDelayMs, audio, text)
        }

        private data class Candidate(val group: Tracks.Group, val index: Int, val key: TrackKey?)

        private fun candidates(tracks: Tracks, type: Int): List<Candidate> =
            tracks.groups.filter { it.type == type }.flatMap { group ->
                (0 until group.length).map { index ->
                    Candidate(group, index, group.getTrackFormat(index).key())
                }
            }

        private fun Format.key(): TrackKey? {
            val mime = sampleMimeType?.takeIf { it.isNotBlank() } ?: return null
            val codec = codecs?.takeIf { it.isNotBlank() }
            // Exo's container MIME and MPV's FFmpeg codec MIME differ for the same
            // elementary stream. This equivalence is for track identity only, not
            // decoder/profile/output capability. Keep all other identity fields exact.
            val family = when {
                mime == MimeTypes.AUDIO_AAC && codec in setOf(null, "aac", "mp4a.40.2") -> "aac"
                mime == "audio/aac" && codec == "aac" -> "aac"
                mime == MimeTypes.APPLICATION_SUBRIP && codec in setOf(null, "subrip", "srt") -> "subrip"
                mime == "text/subrip" && codec == "subrip" -> "subrip"
                else -> null
            }
            if (family == "aac" && (channelCount <= 0 || sampleRate <= 0)) return null
            val keyMime = when (family) {
                "aac" -> MimeTypes.AUDIO_AAC
                "subrip" -> MimeTypes.APPLICATION_SUBRIP
                else -> mime
            }
            return TrackKey(label, language, keyMime, family ?: codecs, channelCount, sampleRate,
                selectionFlags, roleFlags)
        }

        private fun captureIntent(
            tracks: Tracks,
            parameters: TrackSelectionParameters,
            type: Int,
        ): TrackIntent? {
            val all = candidates(tracks, type)
            val selected = all.filter { it.group.isTrackSelected(it.index) }
            if (type in parameters.disabledTrackTypes) {
                return if (selected.isEmpty()) TrackIntent.Off else null
            }
            if (selected.isEmpty()) {
                // With a complete inventory, preserve the absence of a selected track.
                // An audio track may not have been selected yet when video preparation failed.
                // Do not silently mute it. Explicit pending overrides are also not evidence.
                if (type == C.TRACK_TYPE_AUDIO && all.isNotEmpty()) return null
                return if (parameters.overrides.keys.none { it.type == type }) TrackIntent.Off else null
            }
            val active = selected.singleOrNull() ?: return null
            val key = active.key ?: return null
            if (!active.group.isTrackSupported(active.index) || all.count { it.key == key } != 1) return null
            val explicit = parameters.overrides.entries.filter { it.key.type == type }
            if (explicit.isNotEmpty() && (explicit.size != 1 ||
                    explicit.single().key != active.group.mediaTrackGroup ||
                    explicit.single().value.trackIndices != listOf(active.index))
            ) return null
            return TrackIntent.Selected(key)
        }
    }
}

/** Native values, not requested setters. Deliberately no data-class toString for the stream URL. */
internal class EngineChangeNativeReadback(
    val path: String,
    val playlistCount: Int,
    val paused: Boolean,
    val seekable: Boolean,
    val seeking: Boolean,
    val ended: Boolean,
    val positionSeconds: Double,
    val speed: Double,
    val subtitleDelaySeconds: Double,
    val audioId: String,
    val textId: String,
)

/** Optional staging-only port. No native readback means no automatic handoff. */
internal interface EngineChangeReadbackProvider {
    /** Establish a private paused video output before opening a candidate file. */
    fun beginEngineChangeStaging(): Boolean
    fun requestEngineChangeReadback(expected: MediaItem, result: (EngineChangeNativeReadback?) -> Unit): Boolean
}

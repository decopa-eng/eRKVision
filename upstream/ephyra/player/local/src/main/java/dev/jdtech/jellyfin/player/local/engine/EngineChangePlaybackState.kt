package dev.jdtech.jellyfin.player.local.engine

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import dev.jdtech.jellyfin.player.local.domain.EngineChangeAdmission

/**
 * Snapshot and preparation only. Never reuse old backend track-group IDs. Require an authoritative
 * complete track inventory at both ends; an incomplete inventory during a decoder error is not
 * evidence that a track is absent. Exact metadata matching is deliberately conservative: aliases
 * or ambiguous tracks must be explicitly resolved by a later, proven identity mapping.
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

    companion object {
        /** Called on the owning player thread. The caller verifies source/version and generation. */
        fun capture(
            player: Player,
            identity: EngineChangeAdmission.Identity,
            subtitleDelayMs: Int,
            inventoryComplete: Boolean,
        ): EngineChangePlaybackState? {
            if (!inventoryComplete || identity.itemId.isBlank() || identity.sourceId.isBlank() ||
                identity.generation < 0 || player.currentMediaItem?.mediaId != identity.itemId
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
            return TrackKey(label, language, mime, codecs, channelCount, sampleRate,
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
            val explicit = parameters.overrides.values.filter { it.trackGroup.type == type }
            if (explicit.isNotEmpty() && (explicit.size != 1 ||
                    explicit.single().trackGroup != active.group.mediaTrackGroup ||
                    explicit.single().trackIndices != listOf(active.index))
            ) return null
            return TrackIntent.Selected(key)
        }
    }
}

package dev.jdtech.jellyfin.player.local.mapping

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import dev.jdtech.jellyfin.application.playback.service.TrackKind

/**
 * CE (#596): what a track dialog lists: the [names] of the tracks in order, and the position of the
 * one that plays, -1 when the track type is off.
 */
data class TrackChoices(val names: List<String>, val selected: Int)

/** media3's track type of [TrackKind] (#970, step 16). */
val TrackKind.trackType: @C.TrackType Int
    get() =
        when (this) {
            TrackKind.AUDIO -> C.TRACK_TYPE_AUDIO
            TrackKind.SUBTITLE -> C.TRACK_TYPE_TEXT
        }

/** The kind of media3's [trackType], or null for a type the track choice does not keep. */
fun trackKindOf(trackType: @C.TrackType Int): TrackKind? =
    when (trackType) {
        C.TRACK_TYPE_AUDIO -> TrackKind.AUDIO
        C.TRACK_TYPE_TEXT -> TrackKind.SUBTITLE
        else -> null
    }

/**
 * Apply a displayed supported-track index to this exact player. None clears only the
 * requested type; an invalid index must not write parameters or remember a choice.
 */
internal fun Player.selectTrackAtIndex(trackType: @C.TrackType Int, index: Int): Boolean {
    if (index == -1) {
        trackSelectionParameters = trackSelectionParameters.buildUpon()
            .clearOverridesOfType(trackType)
            .setTrackTypeDisabled(trackType, true)
            .build()
    } else {
        val group = currentTracks.groups.filter { it.type == trackType && it.isSupported }
            .getOrNull(index) ?: return false
        trackSelectionParameters = trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            .setTrackTypeDisabled(trackType, false)
            .build()
    }
    return true
}

package dev.jdtech.jellyfin.core.presentation.household

import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import dev.jdtech.jellyfin.core.R

/** Match only actual ISO language metadata, never a filename or a dub claim. */
internal fun isLocalTurkishAudioTag(language: String?): Boolean =
    language?.trim()?.lowercase()?.substringBefore('-') in setOf("tr", "tur")

internal fun localTrackTitle(
    ordinal: Int,
    language: String?,
    label: String?,
    mime: String?,
    channels: Int,
): String {
    fun clean(value: String?) = value?.filterNot { it.isISOControl() }?.trim()?.take(80)
        ?.takeIf { it.isNotBlank() }
    return listOfNotNull(
        ordinal.toString(),
        clean(language)?.takeUnless { it.equals("und", ignoreCase = true) },
        clean(label),
        clean(mime),
        channels.takeIf { it > 0 }?.let { "$it ch" },
    ).joinToString(" · ")
}

@OptIn(UnstableApi::class)
private data class TrackChoice(val group: Tracks.Group, val index: Int, val title: String)

@OptIn(UnstableApi::class)
private fun choices(tracks: Tracks, type: Int): List<TrackChoice> = buildList {
    for (group in tracks.groups.filter { it.type == type }) {
        for (index in 0 until group.length) {
            if (!group.isTrackSupported(index)) continue
            val format = group.getTrackFormat(index)
            add(TrackChoice(group, index, localTrackTitle(
                size + 1, format.language, format.label, format.sampleMimeType,
                if (type == C.TRACK_TYPE_AUDIO) format.channelCount else 0,
            )))
        }
    }
}

/** Only actual supported local representations with known dimensions, not a bitrate preset. */
@OptIn(UnstableApi::class)
internal data class LocalVideoChoice(val group: Tracks.Group, val index: Int, val title: String)

@OptIn(UnstableApi::class)
internal fun localVideoChoices(tracks: Tracks): List<LocalVideoChoice> = buildList {
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_VIDEO) continue
        for (index in 0 until group.length) {
            val format = group.getTrackFormat(index)
            if (!group.isTrackSupported(index) || format.width <= 0 || format.height <= 0) continue
            val metadata = localTrackTitle(size + 1, null, format.label, format.sampleMimeType, 0)
            add(LocalVideoChoice(group, index, "$metadata · ${format.width} × ${format.height}"))
        }
    }
}

/** Revalidate a choice against current tracks before changing only the video override. */
@OptIn(UnstableApi::class)
internal fun localVideoSelection(
    parameters: TrackSelectionParameters,
    tracks: Tracks,
    choice: LocalVideoChoice?,
): TrackSelectionParameters? {
    val builder = parameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
    if (choice != null) {
        val current = localVideoChoices(tracks).filter {
            it.group.mediaTrackGroup == choice.group.mediaTrackGroup && it.index == choice.index
        }.singleOrNull() ?: return null
        if (C.TRACK_TYPE_VIDEO in parameters.disabledTrackTypes) return null
        builder.setOverrideForType(TrackSelectionOverride(current.group.mediaTrackGroup, current.index))
    }
    return builder.build()
}

/** Revalidate an explicit audio/text choice; a missing or ambiguous group must not change policy. */
@OptIn(UnstableApi::class)
internal fun localAudioTextSelection(
    parameters: TrackSelectionParameters,
    tracks: Tracks,
    type: Int,
    group: TrackGroup? = null,
    index: Int = 0,
    disabled: Boolean = false,
): TrackSelectionParameters? {
    if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_TEXT) return null
    val builder = parameters.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, disabled)
    if (group != null) {
        if (disabled) return null
        val current = tracks.groups.singleOrNull {
            it.type == type && it.mediaTrackGroup == group
        } ?: return null
        if (index !in 0 until current.length || !current.isTrackSupported(index)) return null
        builder.setOverrideForType(TrackSelectionOverride(current.mediaTrackGroup, index))
    }
    return builder.build()
}

/** Actual Media3 selection only: no external subtitle fetching or receiver-output claims. */
@OptIn(UnstableApi::class)
@Composable
internal fun LocalTrackControls(player: Player, subtitleDelayMs: Long, onDelayChange: (Long) -> Unit) {
    var open by remember(player) { mutableStateOf(false) }
    var videoOpen by remember(player) { mutableStateOf(false) }
    var videoFailure by remember(player) { mutableStateOf(false) }
    var tracks by remember(player) { mutableStateOf(player.currentTracks) }
    var failure by remember(player) { mutableStateOf(false) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(value: Tracks) { tracks = value }
        }
        player.addListener(listener)
        tracks = player.currentTracks
        onDispose { player.removeListener(listener) }
    }
    fun apply(type: Int, choice: TrackChoice? = null, disabled: Boolean = false) {
        failure = false
        try {
            check(player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS))
            val updated = localAudioTextSelection(player.trackSelectionParameters, player.currentTracks,
                type, choice?.group?.mediaTrackGroup, choice?.index ?: 0, disabled)
            check(updated != null)
            player.trackSelectionParameters = updated
        } catch (_: Exception) {
            failure = true
        }
    }
    TextButton(onClick = { failure = false; open = true }) {
        Text(stringResource(R.string.erk_tracks_open))
    }
    val video = localVideoChoices(tracks)
    if (video.isNotEmpty()) {
        TextButton(onClick = { videoFailure = false; videoOpen = true }) {
            Text(stringResource(R.string.erk_tracks_video_open))
        }
    }
    if (videoOpen) {
        fun chooseVideo(choice: LocalVideoChoice?) {
            videoFailure = false
            try {
                check(player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS))
                val updated = localVideoSelection(player.trackSelectionParameters, player.currentTracks, choice)
                check(updated != null)
                player.trackSelectionParameters = updated
            } catch (_: Exception) {
                videoFailure = true
            }
        }
        AlertDialog(
            onDismissRequest = { videoOpen = false },
            title = { Text(stringResource(R.string.erk_tracks_video_open)) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    TextButton(onClick = { chooseVideo(null) }) {
                        Text(stringResource(R.string.erk_tracks_video_auto))
                    }
                    if (video.isEmpty()) Text(stringResource(R.string.erk_tracks_none))
                    for (choice in video) {
                        TextButton(onClick = { chooseVideo(choice) }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (choice.group.isTrackSelected(choice.index))
                                stringResource(R.string.erk_household_selected, choice.title) else choice.title)
                        }
                    }
                    if (videoFailure) Text(stringResource(R.string.erk_tracks_error), color = MaterialTheme.colorScheme.error)
                    Text(stringResource(R.string.erk_tracks_video_scope), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { videoOpen = false }) { Text(stringResource(R.string.erk_tracks_done)) }
            },
        )
    }
    if (!open) return
    val audio = choices(tracks, C.TRACK_TYPE_AUDIO)
    val turkishAudio = audio.filter { isLocalTurkishAudioTag(it.group.getTrackFormat(it.index).language) }
        .let { matches -> matches.firstOrNull { it.group.isTrackSelected(it.index) } ?: matches.firstOrNull() }
    val subtitles = choices(tracks, C.TRACK_TYPE_TEXT)
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.erk_tracks_open)) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.erk_tracks_audio), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { apply(C.TRACK_TYPE_AUDIO) }) {
                    Text(stringResource(R.string.erk_tracks_audio_auto))
                }
                if (turkishAudio != null) {
                    TextButton(onClick = { apply(C.TRACK_TYPE_AUDIO, turkishAudio) }) {
                        Text(stringResource(R.string.erk_tracks_turkish_audio))
                    }
                }
                if (audio.isEmpty()) Text(stringResource(R.string.erk_tracks_none))
                for (choice in audio) {
                    TextButton(onClick = { apply(C.TRACK_TYPE_AUDIO, choice) }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (choice.group.isTrackSelected(choice.index))
                            stringResource(R.string.erk_household_selected, choice.title) else choice.title)
                    }
                }
                Text(stringResource(R.string.erk_tracks_subtitles), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { apply(C.TRACK_TYPE_TEXT, disabled = true) }) {
                    Text(stringResource(R.string.erk_tracks_subtitles_off))
                }
                TextButton(onClick = { apply(C.TRACK_TYPE_TEXT) }) {
                    Text(stringResource(R.string.erk_tracks_subtitles_auto))
                }
                if (subtitles.isEmpty()) Text(stringResource(R.string.erk_tracks_none))
                for (choice in subtitles) {
                    TextButton(onClick = { apply(C.TRACK_TYPE_TEXT, choice) }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (choice.group.isTrackSelected(choice.index))
                            stringResource(R.string.erk_household_selected, choice.title) else choice.title)
                    }
                }
                Text(stringResource(R.string.erk_subtitle_delay), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.erk_subtitle_delay_value, subtitleDelayMs))
                TextButton(
                    enabled = subtitleDelayMs > -LocalSubtitleTiming.MAX_DELAY_MS,
                    onClick = { onDelayChange(subtitleDelayMs - LocalSubtitleTiming.STEP_MS) },
                ) { Text(stringResource(R.string.erk_subtitle_earlier)) }
                TextButton(
                    enabled = subtitleDelayMs < LocalSubtitleTiming.MAX_DELAY_MS,
                    onClick = { onDelayChange(subtitleDelayMs + LocalSubtitleTiming.STEP_MS) },
                ) { Text(stringResource(R.string.erk_subtitle_later)) }
                TextButton(enabled = subtitleDelayMs != 0L, onClick = { onDelayChange(0L) }) {
                    Text(stringResource(R.string.erk_subtitle_reset))
                }
                Text(stringResource(R.string.erk_subtitle_delay_scope), style = MaterialTheme.typography.bodySmall)
                if (failure) Text(stringResource(R.string.erk_tracks_error), color = MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.erk_tracks_scope), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.erk_tracks_turkish_preference), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(R.string.erk_tracks_done)) }
        },
    )
}

package dev.jdtech.jellyfin.core.presentation.household

import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdAspect
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdPresentation
import dev.jdtech.jellyfin.domain.profiles.model.HouseholdSubtitleSize

internal typealias LocalAspect = HouseholdAspect
internal typealias LocalSubtitleSize = HouseholdSubtitleSize
internal typealias LocalPresentationSettings = HouseholdPresentation

/** Compare only the preferences this player can edit, not the local hub theme. */
internal fun LocalPresentationSettings.hasUnsavedPlaybackSettings(saved: LocalPresentationSettings?): Boolean =
    saved != null && (aspect != saved.aspect || subtitleSize != saved.subtitleSize ||
        captionPreset != saved.captionPreset || captionHeight != saved.captionHeight)

internal val LocalSubtitleSize.fraction: Float
    get() = when (this) {
        LocalSubtitleSize.SMALL -> 0.04f
        LocalSubtitleSize.NORMAL -> 0.0533f
        LocalSubtitleSize.LARGE -> 0.07f
    }

internal val localPlaybackSpeeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

@OptIn(UnstableApi::class)
internal fun LocalPresentationSettings.applyTo(view: PlayerView) {
    val mode = when (aspect) {
        LocalAspect.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        LocalAspect.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        LocalAspect.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
    if (view.resizeMode != mode) view.resizeMode = mode
    view.subtitleView?.let { subtitle ->
        subtitle.setFractionalTextSize(subtitleSize.fraction)
        applyLocalCaptionAppearance(subtitle)
    }
}

private fun aspectLabel(aspect: LocalAspect): Int = when (aspect) {
    LocalAspect.FIT -> R.string.erk_presentation_fit
    LocalAspect.ZOOM -> R.string.erk_presentation_zoom
    LocalAspect.STRETCH -> R.string.erk_presentation_stretch
}
private fun subtitleLabel(size: LocalSubtitleSize): Int = when (size) {
    LocalSubtitleSize.SMALL -> R.string.erk_presentation_small
    LocalSubtitleSize.NORMAL -> R.string.erk_presentation_normal
    LocalSubtitleSize.LARGE -> R.string.erk_presentation_large
}

internal fun speedLabel(speed: Float): String =
    speed.toString().trimEnd('0').trimEnd('.').replace('.', ',') + "×"

/** Speed is session-local. Aspect and subtitle size may be explicitly saved for this profile. */
@OptIn(UnstableApi::class)
@Composable
internal fun LocalPresentationControls(
    player: Player,
    settings: LocalPresentationSettings,
    onSettingsChange: (LocalPresentationSettings) -> Unit,
    savedSettings: LocalPresentationSettings?,
    saving: Boolean,
    saveFailed: Boolean,
    onSave: () -> Unit,
) {
    var open by remember(player) { mutableStateOf(false) }
    var appearanceOpen by remember(player) { mutableStateOf(false) }
    var speed by remember(player) { mutableStateOf(player.playbackParameters.speed) }
    var speedAvailable by remember(player) {
        mutableStateOf(player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH))
    }
    var failed by remember(player) { mutableStateOf(false) }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                speed = playbackParameters.speed
            }
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                speedAvailable = availableCommands.contains(Player.COMMAND_SET_SPEED_AND_PITCH)
            }
        }
        player.addListener(listener)
        speed = player.playbackParameters.speed
        speedAvailable = player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)
        onDispose { player.removeListener(listener) }
    }

    TextButton(onClick = { failed = false; open = true }) {
        Text(stringResource(R.string.erk_presentation_open))
    }
    if (!open) return
    if (appearanceOpen) {
        LocalSubtitleAppearanceDialog(settings, onSettingsChange) { appearanceOpen = false }
        return
    }

    AlertDialog(
        onDismissRequest = { open = false },
        title = {
            Column {
                Text(stringResource(R.string.erk_presentation_open))
                Text(
                    stringResource(R.string.erk_presentation_current_aspect, stringResource(aspectLabel(settings.aspect))),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.erk_presentation_current_subtitle, stringResource(subtitleLabel(settings.subtitleSize))),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.erk_presentation_speed), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.erk_presentation_actual_speed, speedLabel(speed)))
                for (choices in localPlaybackSpeeds.chunked(3)) {
                    Row(Modifier.fillMaxWidth()) {
                        for (choice in choices) {
                            TextButton(
                                modifier = Modifier.weight(1f),
                                enabled = speedAvailable && choice != speed,
                                onClick = {
                                    failed = false
                                    try {
                                        check(player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH))
                                        player.setPlaybackSpeed(choice)
                                    } catch (_: Exception) {
                                        failed = true
                                    }
                                },
                            ) { Text(speedLabel(choice)) }
                        }
                    }
                }
                if (failed) Text(stringResource(R.string.erk_presentation_speed_error), color = MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.erk_presentation_audio_warning))
                Text(stringResource(R.string.erk_presentation_aspect), style = MaterialTheme.typography.titleMedium)
                for (choice in LocalAspect.entries) {
                    TextButton(
                        enabled = choice != settings.aspect,
                        onClick = { onSettingsChange(settings.copy(aspect = choice)) },
                    ) { Text(stringResource(aspectLabel(choice))) }
                }
                Text(stringResource(R.string.erk_presentation_subtitle_size), style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth()) {
                    for (choice in LocalSubtitleSize.entries) {
                        TextButton(
                            modifier = Modifier.weight(1f),
                            enabled = choice != settings.subtitleSize,
                            onClick = { onSettingsChange(settings.copy(subtitleSize = choice)) },
                        ) { Text(stringResource(subtitleLabel(choice))) }
                    }
                }
                TextButton(
                    enabled = settings.hasUnsavedPlaybackSettings(savedSettings) && !saving,
                    onClick = onSave,
                ) { Text(stringResource(R.string.erk_presentation_save)) }
                if (saving) Text(stringResource(R.string.erk_presentation_saving))
                else if (saveFailed) Text(stringResource(R.string.erk_presentation_save_failed), color = MaterialTheme.colorScheme.error)
                else if (savedSettings != null && !settings.hasUnsavedPlaybackSettings(savedSettings)) Text(stringResource(R.string.erk_presentation_saved))
                TextButton(onClick = { appearanceOpen = true }) {
                    Text(stringResource(R.string.erk_caption_appearance))
                }
                Text(stringResource(R.string.erk_presentation_scope), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(R.string.erk_tracks_done)) }
        },
    )
}

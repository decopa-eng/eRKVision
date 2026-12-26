package dev.jdtech.jellyfin.core.presentation.household

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import dev.jdtech.jellyfin.core.R
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

internal data class AdvertisedDigitalOutput(val type: Int, val encodings: List<Int>)

internal fun advertisedEncodingLabel(encoding: Int): String? = when (encoding) {
    AudioFormat.ENCODING_AC3 -> "AC-3"
    AudioFormat.ENCODING_E_AC3 -> "E-AC-3"
    AudioFormat.ENCODING_E_AC3_JOC -> "E-AC-3 JOC"
    AudioFormat.ENCODING_DOLBY_TRUEHD -> "TrueHD"
    AudioFormat.ENCODING_DTS -> "DTS"
    AudioFormat.ENCODING_DTS_HD -> "DTS-HD"
    else -> null
}

internal fun digitalOutputLabel(type: Int): String? = when (type) {
    AudioDeviceInfo.TYPE_HDMI -> "HDMI"
    AudioDeviceInfo.TYPE_HDMI_ARC -> "ARC"
    AudioDeviceInfo.TYPE_HDMI_EARC -> "eARC"
    else -> null
}

private fun advertisedOutputs(manager: AudioManager?): List<AdvertisedDigitalOutput>? =
    runCatching {
        manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.mapNotNull { device ->
            if (digitalOutputLabel(device.type) == null) null
            else AdvertisedDigitalOutput(device.type, device.encodings.toList().distinct().sorted())
        }
    }.getOrNull()

@OptIn(UnstableApi::class)
internal fun selectedAudioFormat(tracks: Tracks): Format? {
    var selected: Format? = null
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_AUDIO) continue
        for (index in 0 until group.length) {
            if (!group.isTrackSelected(index)) continue
            // A selection set is not proof of which representation is being rendered.
            if (selected != null || !group.isTrackSupported(index)) return null
            selected = group.getTrackFormat(index)
        }
    }
    return selected
}

internal fun anticipatedRouteLabels(types: List<Int>?): List<String>? =
    types?.takeIf { it.isNotEmpty() }?.distinct()?.sorted()?.map { type ->
        digitalOutputLabel(type) ?: when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Dahili hoparlör"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Ahize"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Kablolu kulaklık"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
            else -> "Bilinmeyen tür ($type)"
        }
    }?.distinct()

private fun movieAttributes() = android.media.AudioAttributes.Builder()
    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build()

private fun anticipatedRoutes(manager: AudioManager?): List<String>? {
    if (Build.VERSION.SDK_INT < 33 || manager == null) return null
    // Android predicts the route for these attributes; it is not the player's AudioTrack.
    return anticipatedRouteLabels(runCatching {
        manager.getAudioDevicesForAttributes(movieAttributes()).map { it.type }
    }.getOrNull())
}

private fun selectedAudioDescription(format: Format?): String? {
    format ?: return null
    return listOfNotNull(
        format.sampleMimeType,
        format.channelCount.takeIf { it > 0 }?.let { "$it ch" },
        format.sampleRate.takeIf { it > 0 }?.let { "$it Hz" },
    ).joinToString(" · ").ifBlank { null }
}

/** Query only exact known MIME families; no core substitution or guessing Atmos/DTS:X. */
internal fun directQueryEncoding(mime: String?): Int? = when (mime) {
    "audio/ac3" -> AudioFormat.ENCODING_AC3
    "audio/eac3" -> AudioFormat.ENCODING_E_AC3
    "audio/eac3-joc" -> AudioFormat.ENCODING_E_AC3_JOC
    "audio/true-hd" -> AudioFormat.ENCODING_DOLBY_TRUEHD
    "audio/vnd.dts" -> AudioFormat.ENCODING_DTS
    // Generic DTS-HD MIME does not identify MA vs other extension profiles.
    else -> null
}

internal enum class DirectBitstreamQuery { AVAILABLE, NOT_REPORTED, UNKNOWN }

internal fun directBitstreamResult(mask: Int?): DirectBitstreamQuery = when {
    mask == null || mask < 0 -> DirectBitstreamQuery.UNKNOWN
    mask and AudioManager.DIRECT_PLAYBACK_BITSTREAM_SUPPORTED != 0 -> DirectBitstreamQuery.AVAILABLE
    else -> DirectBitstreamQuery.NOT_REPORTED
}

/** Only conventional, explicitly represented channel counts. Do not pad or downmix. */
internal fun directQueryChannelMask(channels: Int): Int? = when (channels) {
    1 -> AudioFormat.CHANNEL_OUT_MONO
    2 -> AudioFormat.CHANNEL_OUT_STEREO
    6 -> AudioFormat.CHANNEL_OUT_5POINT1
    8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
    else -> null
}

private fun queryDirectBitstream(manager: AudioManager?, format: Format?): DirectBitstreamQuery {
    if (Build.VERSION.SDK_INT < 33 || manager == null || format == null) return DirectBitstreamQuery.UNKNOWN
    val encoding = directQueryEncoding(format.sampleMimeType) ?: return DirectBitstreamQuery.UNKNOWN
    val channelMask = directQueryChannelMask(format.channelCount) ?: return DirectBitstreamQuery.UNKNOWN
    if (format.sampleRate !in 8000..192000) return DirectBitstreamQuery.UNKNOWN
    // Capability probe for conventional media attributes, not an inspection of
    // the player's actual AudioTrack. The Android platform may still re-encode.
    return directBitstreamResult(runCatching {
        AudioManager.getDirectPlaybackSupport(
            AudioFormat.Builder().setEncoding(encoding).setSampleRate(format.sampleRate)
                .setChannelMask(channelMask).build(),
            movieAttributes(),
        )
    }.getOrNull())
}

/** Enumerated devices, selected track and a direct capability query are NOT active sink measurements. */
@OptIn(UnstableApi::class)
@Composable
internal fun LocalAudioDiagnostics(player: Player) {
    var expanded by remember(player) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(stringResource(if (expanded) R.string.erk_audio_hide else R.string.erk_audio_show))
        }
        LocalVideoDiagnostics(player)
        LocalHomeCinemaTargetDiagnostics()
    }
    if (!expanded) return

    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var outputs by remember(manager, player, lifecycle) { mutableStateOf<List<AdvertisedDigitalOutput>?>(null) }
    var selected by remember(manager, player, lifecycle) { mutableStateOf<Format?>(null) }
    var direct by remember(manager, player, lifecycle) { mutableStateOf(DirectBitstreamQuery.UNKNOWN) }
    var routes by remember(manager, player, lifecycle) { mutableStateOf<List<String>?>(null) }

    // A composed Activity can remain stopped. Own all listeners and periodic platform queries
    // only during the started interval, and discard stale evidence before the next interval.
    LaunchedEffect(manager, player, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var active = true
            var listening = false
            var registered = false
            fun refreshRoute() {
                if (!active) return
                routes = anticipatedRoutes(manager)
                direct = queryDirectBitstream(manager, selected)
            }
            fun refreshDevices() {
                if (!active) return
                outputs = advertisedOutputs(manager)
                refreshRoute()
            }
            val listener = object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    if (!active) return
                    selected = selectedAudioFormat(tracks)
                    refreshRoute()
                }
            }
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshDevices()
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshDevices()
            }
            try {
                player.addListener(listener)
                listening = true
                registered = manager != null && runCatching {
                    manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
                }.isSuccess
                selected = selectedAudioFormat(player.currentTracks)
                refreshDevices()
                // Device callbacks alone miss switches between already connected outputs.
                if (Build.VERSION.SDK_INT >= 33 && manager != null) {
                    while (true) {
                        delay(2000)
                        refreshRoute()
                    }
                } else {
                    awaitCancellation()
                }
            } finally {
                active = false
                outputs = null
                routes = null
                selected = null
                direct = DirectBitstreamQuery.UNKNOWN
                try {
                    if (listening) player.removeListener(listener)
                } finally {
                    if (registered) runCatching { manager?.unregisterAudioDeviceCallback(callback) }
                }
            }
        }
    }

    Column(Modifier.padding(horizontal = 8.dp)) {
        Text(stringResource(R.string.erk_audio_selected, selectedAudioDescription(selected) ?: stringResource(R.string.erk_audio_unknown)))
        Text(stringResource(R.string.erk_audio_anticipated_route, routes?.joinToString(", ") ?: stringResource(R.string.erk_audio_unknown)))
        val available = outputs
        if (available == null) {
            Text(stringResource(R.string.erk_audio_inventory_unknown))
        } else if (available.isEmpty()) {
            Text(stringResource(R.string.erk_audio_no_hdmi))
        } else {
            for (output in available) {
                val encodings = output.encodings.mapNotNull(::advertisedEncodingLabel).distinct()
                Text(
                    stringResource(
                        R.string.erk_audio_advertised,
                        digitalOutputLabel(output.type).orEmpty(),
                        encodings.joinToString(", ").ifBlank { stringResource(R.string.erk_audio_unknown) },
                    ),
                )
            }
        }
        Text(stringResource(when (direct) {
            DirectBitstreamQuery.AVAILABLE -> R.string.erk_audio_direct_available
            DirectBitstreamQuery.NOT_REPORTED -> R.string.erk_audio_direct_not_reported
            DirectBitstreamQuery.UNKNOWN -> R.string.erk_audio_direct_unknown
        }))
        Text(stringResource(R.string.erk_audio_not_verified))
    }
}

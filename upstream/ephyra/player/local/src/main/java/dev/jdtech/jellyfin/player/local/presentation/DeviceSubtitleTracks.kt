package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.player.local.DeviceSubtitleFiles
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitle
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleCopy
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleFailure
import dev.jdtech.jellyfin.player.local.domain.DeviceSubtitleList
import dev.jdtech.jellyfin.player.local.domain.deviceSubtitleTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * CE (#853): the subtitle files the user loads from the device in the local player. A new file is
 * copied to the cache and added to the playing item ([addToPlaying]: mpv adds it to the file that
 * plays, ExoPlayer loads the item again at the same position). Its track is then the item's
 * subtitle until the user picks another track: the item's track choice is applied again whenever
 * its tracks change (mpv lists them in steps, a quality switch reloads them), and the device file
 * is selected again after it. A device file is never remembered as the series' track choice: the
 * next episode has no such file.
 *
 * Not thread-safe: the view model uses it on the main thread.
 */
internal class DeviceSubtitleTracks(
    private val files: DeviceSubtitleFiles,
    private val tracks: TextTracks,
    private val scope: CoroutineScope,
    /** The item the player is on. */
    private val currentItemId: () -> ItemId?,
    /** Adds a new file to the item that plays. */
    private val addToPlaying: (DeviceSubtitle) -> Unit,
    /** The file did not become a track. */
    private val failed: (DeviceSubtitleFailure) -> Unit,
) {
    private val list = DeviceSubtitleList()

    private var closed = false
    private var observedItemId: ItemId? = null
    private var itemEpoch = 0L
    private data class PickerRequest(val itemId: ItemId, val epoch: Long)
    private var pickerRequest: PickerRequest? = null

    val pickerPending: Boolean get() = pickerRequest != null

    /** Reserve a single external picker until its result (including cancellation) arrives. */
    fun beginPicker(): Boolean {
        if (closed || pickerPending) return false
        val itemId = currentItemId() ?: return false
        onItemTransition(itemId)
        pickerRequest = PickerRequest(itemId, itemEpoch)
        return true
    }

    fun finishPicker(uri: String?) {
        val request = pickerRequest ?: return
        pickerRequest = null
        if (closed || uri.isNullOrBlank()) return
        if (request.epoch != itemEpoch || request.itemId != currentItemId()) {
            failed(DeviceSubtitleFailure.UNREADABLE)
            return
        }
        load(uri)
    }

    /** A different playing item retires pending copies, even if the original item returns. */
    fun onItemTransition(itemId: ItemId?) {
        if (closed || observedItemId == itemId) return
        observedItemId = itemId
        itemEpoch++
    }

    /** The device file that is the subtitle of each item, until the user picks another track. */
    private val chosen = HashMap<ItemId, DeviceSubtitle>()

    /** The device files of [itemId], which its media item loads after its own subtitles. */
    fun of(itemId: ItemId): List<DeviceSubtitle> = if (closed) emptyList() else list.of(itemId)

    /**
     * Copies the document at [uri] and adds it to the playing item. Without an item there is
     * nothing to add it to, which the user hears as a file that could not be read.
     */
    fun load(uri: String) {
        if (closed) return
        val itemId =
            currentItemId()
                ?: run {
                    failed(DeviceSubtitleFailure.UNREADABLE)
                    return
                }
        onItemTransition(itemId)
        val epoch = itemEpoch
        scope.launch {
            val copy = files.copy(uri)
            if (closed) return@launch
            // A copy may finish after A -> B -> A. Matching the ID alone is not sufficient.
            // Keep the cached copy until close; another request may use the same content.
            if (epoch != itemEpoch || currentItemId() != itemId) {
                failed(DeviceSubtitleFailure.UNREADABLE)
                return@launch
            }
            when (copy) {
                is DeviceSubtitleCopy.Failed -> failed(copy.reason)
                is DeviceSubtitleCopy.Copied -> add(itemId, copy.subtitle)
            }
        }
    }

    private fun add(itemId: ItemId, subtitle: DeviceSubtitle) {
        when (val added = list.add(itemId, subtitle)) {
            DeviceSubtitleList.Added.New -> {
                chosen[itemId] = subtitle
                addToPlaying(subtitle)
                onTracks()
            }
            // The same content again: its track is there, so it is only selected.
            is DeviceSubtitleList.Added.Duplicate -> {
                chosen[itemId] = added.existing
                onTracks()
            }
        }
    }

    /**
     * The player closes: its copies are deleted. Until then every item keeps its files, also
     * through a new playback in the same player.
     */
    fun close() {
        if (closed) return
        closed = true
        pickerRequest = null
        chosen.clear()
        files.close()
    }

    /**
     * The device file that the text track at [index] of the track list is, as a subtitle file of
     * the item, or null for a track of the item itself.
     */
    fun fileOfTrack(index: Int): DeviceSubtitle? {
        if (closed) return null
        val itemId = currentItemId() ?: return null
        return positionOfTrack(itemId, index)?.let { list.of(itemId)[it] }
    }

    /**
     * The tracks changed, and the item's track choice is applied: selects the item's device file
     * when the player lists it and plays another track.
     */
    fun onTracks() {
        if (closed) return
        val itemId = currentItemId() ?: return
        val subtitle = chosen[itemId] ?: return
        val names = list.of(itemId).map { it.name }
        val index =
            deviceSubtitleTrack(tracks.labels(), names, list.of(itemId).indexOf(subtitle)) ?: return
        if (!tracks.isSelected(index)) tracks.select(index)
    }

    /**
     * The user picked the track at [index] of [trackType] (-1 for none). Returns whether it is a
     * device file, which is not remembered as the series' choice; it stays the item's subtitle.
     */
    fun onPicked(trackType: @C.TrackType Int, index: Int): Boolean {
        if (closed || trackType != C.TRACK_TYPE_TEXT) return false
        val itemId = currentItemId() ?: return false
        val position = positionOfTrack(itemId, index)
        if (position == null) chosen.remove(itemId) else chosen[itemId] = list.of(itemId)[position]
        return position != null
    }

    /** Which device file of [itemId] the text track at [index] is, or null for none. */
    private fun positionOfTrack(itemId: ItemId, index: Int): Int? {
        if (index < 0) return null
        val files = list.of(itemId)
        val labels = tracks.labels()
        val names = files.map { it.name }
        return files.indices.firstOrNull { deviceSubtitleTrack(labels, names, it) == index }
    }

    /** The player's text tracks, as the track list counts them (the supported ones). */
    interface TextTracks {
        /** The label of each text track. */
        fun labels(): List<String?>

        fun isSelected(index: Int): Boolean

        /** Selects the text track at [index], also when subtitles are off. */
        fun select(index: Int)
    }
}

/** CE (#853): [DeviceSubtitleTracks.TextTracks] of a media3 [Player]. */
internal class PlayerTextTracks(private val currentPlayer: () -> Player) : DeviceSubtitleTracks.TextTracks {
    private fun groups(player: Player): List<Tracks.Group> =
        player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }

    override fun labels(): List<String?> = groups(currentPlayer()).map { it.mediaTrackGroup.getFormat(0).label }

    override fun isSelected(index: Int): Boolean = groups(currentPlayer()).getOrNull(index)?.isSelected == true

    override fun select(index: Int) {
        // Resolve once: never build an override from one engine and apply it to another.
        val player = currentPlayer()
        val group = groups(player).getOrNull(index) ?: return
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
    }
}

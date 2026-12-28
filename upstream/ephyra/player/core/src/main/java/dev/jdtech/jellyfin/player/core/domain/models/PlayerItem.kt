package dev.jdtech.jellyfin.player.core.domain.models

import android.net.Uri
import android.os.Parcelable
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.TypeParceler

@Parcelize
@TypeParceler<ItemId, ItemIdParceler>
@TypeParceler<ItemId?, NullableItemIdParceler>
@TypeParceler<MediaSourceId, MediaSourceIdParceler>
data class PlayerItem(
    val name: String,
    val itemId: ItemId,
    val mediaSourceId: MediaSourceId,
    val playbackPosition: Long,
    val mediaSourceUri: String = "",
    /** True when [mediaSourceUri] is a server-side transcode (an HLS manifest). */
    val isTranscoded: Boolean = false,
    /** CE (#728): the server's play session of a transcode, which the playback reports name. */
    val playSessionId: String? = null,
    /**
     * CE (#837): the cap this server stream was asked for with, in bits per second (0 = original):
     * the one of the network in use then. Null for a download, which no cap changes.
     */
    val streamCap: Int? = null,
    /**
     * CE (#1016): the bitrate of the file on the server, in bits per second, when the server says
     * it. Null for a download, which does not keep it.
     */
    val sourceBitrate: Int? = null,
    /**
     * CE (#1016): the most a transcode carries, in bits per second, as the server says it
     * (`ItemSource.transcodeBitrate`). Null for a stream that is no transcode.
     */
    val transcodeBitrate: Int? = null,
    /**
     * CE (#1024): the frame rate of the file's video stream as the server says it, for a stream
     * that plays the file directly. Null for a transcode, a download (which does not keep it) and
     * when the server does not know it.
     */
    val videoFrameRate: Float? = null,
    /**
     * CE (#596): the file's audio streams when the server transcodes, and the one this stream was
     * requested with ([ServerAudioTrack.index]). Empty for a stream that plays directly: the player
     * lists and selects its tracks itself.
     */
    val audioTracks: List<ServerAudioTrack> = emptyList(),
    val audioStreamIndex: Int? = null,
    /**
     * CE (#1215): the item's original language ("eng"), when the user prefers that for audio and it
     * is known: the player starts the item in it unless a track was picked for it.
     */
    val originalAudioLanguage: String? = null,
    val parentIndexNumber: Int? = null,
    val indexNumber: Int? = null,
    val indexNumberEnd: Int? = null,
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    val chapters: List<PlayerChapter> = emptyList(),
    val trickplayInfo: TrickplayInfo? = null,
    /** Show name for episodes, shown in the media notification. */
    val seriesName: String? = null,
    /** Series of an episode, the key for remembering the audio and subtitle choice. */
    val seriesId: ItemId? = null,
    /** CE (R10): season of an episode, for the phone player's episode sheet. */
    val seasonId: ItemId? = null,
    /** Server URL, or a path relative to filesDir for downloaded items. */
    val artworkUri: Uri? = null,
    /** Initial source metadata nominates only the measured silent Main10 SDR diagnostic scope. */
    val silentMain10Sdr: Boolean = false,
) : Parcelable

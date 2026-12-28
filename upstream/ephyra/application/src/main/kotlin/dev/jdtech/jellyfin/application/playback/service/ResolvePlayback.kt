package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.settings.port.PlayerSettings
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.downloads.model.DownloadState
import dev.jdtech.jellyfin.domain.downloads.model.downloadState
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.model.QualityNetwork

/**
 * CE (#766): decides how an item is asked for and which of the answers plays. The player knows
 * which engine it runs and which cap the user chose, so it tells the repository instead of the
 * repository reading the player preferences.
 *
 * #970 (step 15): a use case of `application`, which reads the settings through [PlayerSettings].
 * It has no Hilt: `player/local` provides it (`ResolvePlaybackModule`), unscoped as before.
 *
 * @param qualityPerNetwork CE (#837): whether the cap follows the network in use. The phone app
 *   keeps one for mobile data; a TV has no mobile data and keeps the one value it always had.
 */
class ResolvePlayback(
    private val media: PlaybackMedia,
    private val settings: PlayerSettings,
    private val connectivity: NetworkConnectivity,
    private val qualityPerNetwork: Boolean,
) {
    /**
     * The target of the local player as the settings have it now. Any backend value other than
     * mpv's plays on ExoPlayer, as before.
     */
    fun localTarget(): PlaybackTarget.LocalPlayer =
        PlaybackTarget.LocalPlayer(
            engine = PlayerEngineId.fromPreference(settings.backend) ?: PlayerEngineId.EXOPLAYER,
            directPlayDolbyVision = settings.directPlayDolbyVision,
        )

    /**
     * CE (#837): the network whose quality applies now. Mobile data is a metered network on the
     * phone app; a TV has no mobile data, so it keeps the one value it always had.
     */
    fun qualityNetwork(): QualityNetwork =
        if (qualityPerNetwork) QualityNetwork.of(connectivity.isMetered()) else QualityNetwork.WIFI

    /**
     * The user-selected cap (player quality selector, or the settings) for the network in use now,
     * in bits per second. 0 = original.
     */
    fun maxBitrateSetting(): Int = storedMaxBitrate(qualityNetwork())

    /** CE (#837): the cap stored for [network]. */
    fun storedMaxBitrate(network: QualityNetwork): Int = settings.maxBitrate(network)

    /**
     * CE (#837): stores [bitrate] as the cap for [network], as the player's quality picker does.
     */
    fun storeMaxBitrate(network: QualityNetwork, bitrate: Int) =
        settings.setMaxBitrate(network, bitrate)

    /** [maxBitrateSetting] as the request has it: null for no cap. */
    fun maxBitrate(): Int? = maxBitrateSetting().takeIf { it > 0 }

    /**
     * CE (#834): the audio language the user prefers, as the settings store it ("nld"), or null. A
     * transcode carries one audio track, so it has to be asked for with the request.
     */
    fun preferredAudioLanguage(): String? = settings.preferredAudioLanguage

    /** CE (#1215): whether each item starts in its original language instead. */
    fun preferOriginalAudioLanguage(): Boolean = settings.preferOriginalAudioLanguage

    /**
     * The sources to play [itemId] on the local player, with the target the settings have and the
     * cap [maxBitrate] (0 = original), by default the setting for the network in use when this is
     * called (a quality switch writes its cap first).
     */
    suspend fun sources(
        itemId: ItemId,
        mediaSourceId: MediaSourceId? = null,
        audioStreamIndex: Int? = null,
        maxBitrate: Int = maxBitrateSetting(),
        target: PlaybackTarget.LocalPlayer = localTarget(),
    ): List<ItemSource> =
        media.getPlaybackSources(
            itemId = itemId,
            target = target,
            mediaSourceId = mediaSourceId,
            audioStreamIndex = audioStreamIndex,
            maxBitrate = maxBitrate.takeIf { it > 0 },
        )

    /**
     * #970: what plays of [itemId]: one request for its [sources] with [mediaSourceId] and the cap
     * [maxBitrate] (0 = original), and the [pick] of the answer. Null when nothing can play.
     */
    suspend fun resolve(
        itemId: ItemId,
        mediaSourceId: MediaSourceId? = null,
        maxBitrate: Int = maxBitrateSetting(),
        target: PlaybackTarget.LocalPlayer = localTarget(),
    ): ResolvedStream? =
        resolved(sources(itemId, mediaSourceId, maxBitrate = maxBitrate, target = target), mediaSourceId, maxBitrate)

    /**
     * A prospective engine change must negotiate with the intended engine, not mutate the user's
     * backend preference. Require the same remote version; unlike normal initial selection,
     * neither a different version nor a downloaded twin is an acceptable substitute.
     * The caller still owns error classification, session identity and output compatibility.
     */
    suspend fun resolveRemoteForEngineChange(
        itemId: ItemId,
        mediaSourceId: MediaSourceId,
        target: PlaybackTarget.LocalPlayer,
        audioStreamIndex: Int?,
        maxBitrate: Int,
    ): ResolvedStream? {
        require(maxBitrate >= 0)
        require(audioStreamIndex == null || audioStreamIndex >= 0)
        val answer = media.getPlaybackSources(
            itemId = itemId,
            target = target,
            mediaSourceId = mediaSourceId,
            audioStreamIndex = audioStreamIndex,
            maxBitrate = maxBitrate.takeIf { it > 0 },
        )
        val exact = answer.filter { it.id == mediaSourceId }.singleOrNull() ?: return null
        if (exact.type != ItemSourceType.REMOTE || exact.path.isBlank()) return null
        return ResolvedStream(exact, cap = maxBitrate)
    }

    /**
     * #970: the [pick] of [sources], already asked for with the cap [maxBitrate], as the stream
     * that plays. For sources asked for ahead, next to the item itself.
     */
    fun resolved(
        sources: List<ItemSource>,
        mediaSourceId: MediaSourceId?,
        maxBitrate: Int,
    ): ResolvedStream? =
        pick(sources, mediaSourceId)?.let { source ->
            ResolvedStream(
                source = source,
                cap = if (source.type == ItemSourceType.LOCAL) null else maxBitrate,
            )
        }

    /**
     * The source that plays: a finished download first, else the first remote one. Null when there
     * is none. Only the sources with the id [mediaSourceId] count, unless none has it.
     */
    fun pick(sources: List<ItemSource>, mediaSourceId: MediaSourceId?): ItemSource? {
        // A downloaded copy shares its id with the server version, so it wins for that version too.
        val mediaSources = sources.filter { it.id == mediaSourceId }.ifEmpty { sources }
        // Never an unfinished download (#454): its partial file plays as far as it got, or not at
        // all.
        return mediaSources.firstOrNull { it.downloadState == DownloadState.FINISHED }
            ?: mediaSources.firstOrNull { it.type != ItemSourceType.LOCAL }
    }
}

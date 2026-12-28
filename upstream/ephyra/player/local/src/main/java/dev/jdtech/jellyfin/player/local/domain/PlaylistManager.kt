package dev.jdtech.jellyfin.player.local.domain

import androidx.core.net.toUri
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.application.playback.service.OriginalAudioLanguage
import dev.jdtech.jellyfin.application.playback.service.PlayQueue
import dev.jdtech.jellyfin.application.playback.service.ResolvePlayback
import dev.jdtech.jellyfin.application.playback.service.TranscodeAudio
import dev.jdtech.jellyfin.domain.catalog.model.Chapter
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.MediaStreamType
import dev.jdtech.jellyfin.domain.catalog.model.Playable
import dev.jdtech.jellyfin.domain.catalog.model.VideoRangeType
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import dev.jdtech.jellyfin.domain.playback.rule.normalizeLanguage
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.ServerAudioTrack
import dev.jdtech.jellyfin.player.core.domain.models.TrickplayInfo
import dev.jdtech.jellyfin.player.local.mapping.subtitleFiles
import dev.jdtech.jellyfin.utils.TimberAppLog
import java.lang.ref.WeakReference
import javax.inject.Inject
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber

/**
 * The play queue of the local player and Cast as the player's items: [PlayQueue] (in `application`
 * since step 17 of #970) decides what is queued and handed out, and this class resolves each item's
 * stream and makes the [PlayerItem] of it.
 */
class PlaylistManager
@Inject
internal constructor(
    private val catalog: ItemCatalog,
    private val trackPreferences: SeriesTrackPreferences,
    private val resolvePlayback: ResolvePlayback,
) {
    /**
     * CE (#580, #596, #834): the audio track a transcode carries; it keeps the track each item was
     * last requested with (#970, step 16).
     */
    private val transcodeAudio =
        TranscodeAudio(resolvePlayback, trackPreferences, TimberAppLog("PlaylistManager"))

    /** CE (#1215): each item's original language, for "Original language" as the audio. */
    private val originalAudio = OriginalAudioLanguage(catalog, TimberAppLog("PlaylistManager"))

    /** #970 (step 17): the queue itself; this class turns its items into the player's. */
    private val queue = PlayQueue(catalog, resolvePlayback, TimberAppLog("PlaylistManager"))

    private var activeEngine: (() -> PlayerEngineId)? = null
    // Nomination belongs to the exact resolved in-memory item, not a persisted copy.
    private var silentMain10Source: WeakReference<PlayerItem>? = null

    internal fun hasSilentMain10Source(item: PlayerItem): Boolean = silentMain10Source?.get() === item

    /** Bind once to the session owner, not to a mutable global backend preference. */
    internal fun bindPlaybackEngine(engine: () -> PlayerEngineId) {
        check(activeEngine == null)
        activeEngine = engine
    }

    private fun playbackTarget(): PlaybackTarget.LocalPlayer =
        resolvePlayback.localTarget().let { target ->
            activeEngine?.let { target.copy(engine = it()) } ?: target
        }

    private suspend fun ensureTarget(target: PlaybackTarget.LocalPlayer) {
        currentCoroutineContext().ensureActive()
        if (playbackTarget() != target) throw CancellationException("Playback target changed")
    }

    /** CE (#638): the order of a shuffle; tests set a seeded one. */
    internal var random: Random
        get() = queue.random
        set(value) {
            queue.random = value
        }

    /**
     * Resolves the item to start playing ([PlayQueue.start]). For a movie or episode, the episode
     * list for the queue is not fetched: call [loadQueue] after the player is prepared.
     */
    suspend fun getInitialItem(
        itemId: ItemId,
        itemKind: ItemKind,
        mediaSourceId: MediaSourceId? = null,
        startFromBeginning: Boolean = false,
        shuffle: Boolean = false,
    ): PlayerItem? {
        val target = playbackTarget()
        return queue.start(itemId, itemKind, mediaSourceId, startFromBeginning, shuffle, target) {
            it.item.toPlayerItem(
                mediaSourceId,
                it.positionMs,
                it.sources,
                maxBitrate = it.maxBitrate,
                target = target,
            )
        }
    }

    internal val queueGeneration: Long get() = queue.ownershipGeneration

    /** See [PlayQueue.loadQueue]. */
    suspend fun loadQueue() = queue.loadQueue()

    /**
     * The item before [itemId] in the queue, the current item by default, or `null` when it has
     * none or the player already has it ([PlayQueue.previous]).
     */
    suspend fun getPreviousPlayerItem(itemId: ItemId? = null): PlayerItem? {
        val target = playbackTarget()
        return queue.previous(itemId) { it.toPlayerItem(null, 0L, target = target) }
    }

    /** The item after [itemId], as [getPreviousPlayerItem] is the item before it. */
    suspend fun getNextPlayerItem(itemId: ItemId? = null): PlayerItem? {
        val target = playbackTarget()
        return queue.next(itemId) { it.toPlayerItem(null, 0L, target = target) }
    }

    /** See [PlayQueue.forget]. */
    fun forget(itemId: ItemId) = queue.forget(itemId)

    fun setCurrentMediaItemIndex(itemId: ItemId) = queue.setCurrent(itemId)

    /** CE (#131): the queued items after the current one, for the TV player's queue row. */
    fun upcomingItems(): List<Item> = queue.upcomingItems()

    /**
     * CE (#131): start over at [itemId], a queued item, from its beginning ([PlayQueue.jumpTo]).
     */
    suspend fun jumpTo(itemId: ItemId): PlayerItem? {
        val target = playbackTarget()
        return queue.jumpTo(itemId) { it.toPlayerItem(null, 0L, target = target) }
    }

    /**
     * Re-resolve an already-queued item's media sources — used when the user changes the max
     * streaming bitrate mid-playback, which invalidates every queued stream URL. The item stays
     * handed out ([PlayQueue.again]), so [getPreviousPlayerItem]/[getNextPlayerItem] keep treating
     * it as already queued.
     *
     * CE (#580): [selectedAudio] is the audio track playing now, when the stream names it (a
     * transcode's single track does not). It goes to the server with the request, so a transcode
     * the switch leads to carries the same track.
     *
     * CE (#596): [audioStreamIndex] is the track the user picked in the audio dialog of a
     * transcode, by the server's index ([ServerAudioTrack.index]). It wins over everything else.
     */
    suspend fun recreatePlayerItem(
        playerItem: PlayerItem,
        selectedAudio: StoredChoice? = null,
        audioStreamIndex: Int? = null,
        maxBitrate: Int = resolvePlayback.maxBitrateSetting(),
    ): PlayerItem {
        val target = playbackTarget()
        val recreated = queue.again(playerItem.itemId) {
            it.toPlayerItem(
                playerItem.mediaSourceId,
                playerItem.playbackPosition,
                selectedAudio = selectedAudio,
                audioStreamIndex = audioStreamIndex,
                maxBitrate = maxBitrate,
                target = target,
            )
        }
        ensureTarget(target)
        return recreated ?: playerItem
    }

    /**
     * Prepare a replacement item without mutating queue ownership or persistent settings.
     * Initial fallback scope is intentionally limited to direct HTTP(S) streams from the
     * same origin, without server sidecars or transcode sessions. The caller must still
     * prove authorization, track/output continuity, and current session ownership.
     * [audioStreamIndex] is the intended server audio track, not a player track-group index.
     */
    internal suspend fun prepareDirectEngineChangeItem(
        current: PlayerItem,
        target: PlaybackTarget.LocalPlayer,
        positionMs: Long,
        audioStreamIndex: Int?,
        requireSilentMain10Sdr: Boolean = false,
    ): PlayerItem? {
        val cap = current.streamCap ?: return null
        if (target.engine != PlayerEngineId.MPV || positionMs < 0L || cap < 0 ||
            current.isTranscoded || current.playSessionId != null ||
            current.externalSubtitles.isNotEmpty() ||
            (requireSilentMain10Sdr && (!hasSilentMain10Source(current) || audioStreamIndex != null)) ||
            (audioStreamIndex != null && audioStreamIndex < 0)
        ) return null
        val originalUrl = current.mediaSourceUri.toHttpUrlOrNull() ?: return null
        if (originalUrl.username.isNotEmpty() || originalUrl.password.isNotEmpty()) return null
        val stream = resolvePlayback.resolveRemoteForEngineChange(
            current.itemId, current.mediaSourceId, target, audioStreamIndex, cap,
        ) ?: return null
        val source = stream.source
        val replacementUrl = stream.url.toHttpUrlOrNull() ?: return null
        if (stream.transcoded || stream.playSessionId != null ||
            (requireSilentMain10Sdr && !source.isSilentMain10Sdr()) ||
            replacementUrl.scheme != originalUrl.scheme || replacementUrl.host != originalUrl.host ||
            replacementUrl.port != originalUrl.port ||
            replacementUrl.username.isNotEmpty() || replacementUrl.password.isNotEmpty() ||
            subtitleFiles(source).isNotEmpty()
        ) return null
        if (audioStreamIndex != null &&
            source.mediaStreams.count { it.type == MediaStreamType.AUDIO && it.index == audioStreamIndex } != 1
        ) return null
        return current.copy(
            playbackPosition = positionMs,
            mediaSourceUri = stream.url,
            isTranscoded = false,
            playSessionId = null,
            streamCap = stream.cap,
            sourceBitrate = source.bitrate?.takeIf { it > 0 }
                ?: source.mediaStreams.firstOrNull { it.type == MediaStreamType.VIDEO }?.bitRate?.takeIf { it > 0 },
            transcodeBitrate = null,
            videoFrameRate = source.mediaStreams.firstOrNull { it.type == MediaStreamType.VIDEO }
                ?.frameRate?.takeIf { it.isFinite() && it > 0f },
            audioTracks = emptyList(),
            audioStreamIndex = null,
        )
    }

    private suspend fun Item.toPlayerItem(
        mediaSourceId: MediaSourceId?,
        playbackPosition: Long,
        prefetchedSources: List<ItemSource>? = null,
        selectedAudio: StoredChoice? = null,
        audioStreamIndex: Int? = null,
        // CE (#837): the cap the sources are asked for with, the one of the network in use now.
        maxBitrate: Int = resolvePlayback.maxBitrateSetting(),
        target: PlaybackTarget.LocalPlayer,
    ): PlayerItem {
        ensureTarget(target)
        Timber.d("Converting Item ${this.id} to PlayerItem")

        // CE (#766): the pick is ResolvePlayback's; it only returns a local source that is a
        // finished download. With no source (offline) there is nothing to play: the exception
        // carries no message, so the player shows its own error instead of a raw one.
        val resolved =
            if (prefetchedSources != null) {
                resolvePlayback.resolved(prefetchedSources, mediaSourceId, maxBitrate)
            } else {
                resolvePlayback.resolve(id, mediaSourceId, maxBitrate, target)
            }
        ensureTarget(target)
        // ResolvePlayback retains its general best-available fallback contract.
        // A player item that names a version (including a bitrate/audio retry)
        // must not silently start a different cut when that version disappears.
        if (mediaSourceId != null && resolved?.source?.id != mediaSourceId) {
            throw NoSuchElementException()
        }
        val local = resolved?.takeIf { it.downloaded }
        // The storage adapter measured the file, not just its final-name database row.
        // An unavailable completed copy must fail closed, never silently stream its server twin.
        if (local != null && local.source.size <= 0L) throw NoSuchElementException()
        // CE (#1215): with "Original language", the item's own; else the setting's language.
        val preferOriginal = resolvePlayback.preferOriginalAudioLanguage()
        val originalLanguage =
            if (resolved != null && preferOriginal) originalAudio.of(this, resolved.source)
            else null
        ensureTarget(target)
        val remote =
            if (local != null) {
                null
            } else {
                resolved?.let {
                    transcodeAudio.choose(
                        this,
                        it,
                        selectedAudio,
                        audioStreamIndex,
                        maxBitrate,
                        preferredLanguage =
                            if (preferOriginal) originalLanguage
                            else resolvePlayback.preferredAudioLanguage(),
                        target = target,
                    )
                }
            }
        ensureTarget(target)
        val stream = local ?: remote?.stream ?: throw NoSuchElementException()
        val mediaSource = stream.source
        val externalSubtitles =
            subtitleFiles(mediaSource).map {
                ExternalSubtitle(
                    title = it.title,
                    language = it.language,
                    uri = it.path.toUri(),
                    mimeType = it.mimeType,
                    embedded = it.embedded,
                    forced = it.forced,
                    default = it.default,
                )
            }
        val trickplayInfo =
            when (this) {
                is Playable -> {
                    this.trickplayInfo?.get(mediaSource.id)?.let {
                        TrickplayInfo(
                            width = it.width,
                            height = it.height,
                            tileWidth = it.tileWidth,
                            tileHeight = it.tileHeight,
                            thumbnailCount = it.thumbnailCount,
                            interval = it.interval,
                            bandwidth = it.bandwidth,
                        )
                    }
                }
                else -> null
            }
        return PlayerItem(
            name = name,
            itemId = id,
            mediaSourceId = mediaSource.id,
            mediaSourceUri = stream.url,
            isTranscoded = stream.transcoded,
            playSessionId = stream.playSessionId,
            streamCap = stream.cap,
            sourceBitrate =
                if (local != null) {
                    null
                } else {
                    mediaSource.bitrate?.takeIf { it > 0 }
                        ?: mediaSource.mediaStreams
                            .firstOrNull { it.type == MediaStreamType.VIDEO }
                            ?.bitRate
                            ?.takeIf { it > 0 }
                },
            transcodeBitrate = mediaSource.transcodeBitrate.takeIf { mediaSource.transcoded },
            videoFrameRate =
                if (mediaSource.transcoded) {
                    null
                } else {
                    mediaSource.mediaStreams
                        .firstOrNull { it.type == MediaStreamType.VIDEO }
                        ?.frameRate
                        ?.takeIf { it > 0f && !it.isNaN() }
                },
            audioTracks =
                if (remote != null && mediaSource.transcoded) {
                    serverAudioTracks(mediaSource.mediaStreams)
                } else {
                    emptyList()
                },
            audioStreamIndex = remote?.audioStreamIndex,
            // A transcode carries the one track TranscodeAudio chose, which a saved choice can
            // have made another language: its language is the one the item starts in then.
            originalAudioLanguage =
                if (originalLanguage != null && mediaSource.transcoded) {
                    val index = remote?.audioStreamIndex ?: mediaSource.defaultAudioStreamIndex
                    mediaSource.mediaStreams
                        .firstOrNull { it.type == MediaStreamType.AUDIO && it.index == index }
                        ?.language
                        ?.takeIf { it.isNotBlank() }
                        ?.let { normalizeLanguage(it) } ?: originalLanguage
                } else {
                    originalLanguage
                },
            playbackPosition = playbackPosition,
            parentIndexNumber = if (this is Episode) parentIndexNumber else null,
            indexNumber = if (this is Episode) indexNumber else null,
            indexNumberEnd = if (this is Episode) indexNumberEnd else null,
            externalSubtitles = externalSubtitles,
            chapters = chapters.toPlayerChapters(),
            trickplayInfo = trickplayInfo,
            seriesName = if (this is Episode) seriesName else null,
            seriesId = if (this is Episode) seriesId else null,
            seasonId = if (this is Episode) seasonId else null,
            artworkUri = (images.primary ?: images.showPrimary)?.toUri(),
        ).also { item ->
            if (local == null && !stream.transcoded && mediaSource.isSilentMain10Sdr()) {
                silentMain10Source = WeakReference(item)
            }
        }
    }

    private fun List<Chapter>.toPlayerChapters(): List<PlayerChapter> {
        return this.map { chapter ->
            PlayerChapter(
                startPosition = chapter.startPosition,
                name = chapter.name,
                imageTag = chapter.imageTag,
            )
        }
    }
}

/** Server metadata nomination, not proof of actual decode, output or track inventory. */
private fun ItemSource.isSilentMain10Sdr(): Boolean {
    if (type != ItemSourceType.REMOTE || transcoded || playSessionId != null) return false
    val video = mediaStreams.singleOrNull() ?: return false
    return video.type == MediaStreamType.VIDEO && !video.isExternal &&
        video.codec.equals("hevc", ignoreCase = true) && video.profile.equals("Main 10", ignoreCase = true) &&
        video.videoRangeType == VideoRangeType.SDR && video.bitDepth == 10 &&
        video.width == 1920 && video.height == 1080 && video.frameRate == 24f
}

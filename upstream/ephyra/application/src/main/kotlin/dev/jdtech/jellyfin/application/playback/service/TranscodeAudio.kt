package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.log.port.AppLog
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.MediaStream
import dev.jdtech.jellyfin.domain.catalog.model.MediaStreamType
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import dev.jdtech.jellyfin.domain.playback.rule.TrackCandidate
import dev.jdtech.jellyfin.domain.playback.rule.matchSeriesTrack
import dev.jdtech.jellyfin.domain.playback.rule.normalizeLanguage
import kotlinx.coroutines.CancellationException

/**
 * CE (#580, #596): the audio streams of [streams] a transcode can carry, in the file's order: the
 * file's own streams with an index. External audio is left out: the server's transcode is of the
 * file's own streams.
 */
fun transcodeAudioStreams(streams: List<MediaStream>): List<MediaStream> = streams.filter {
    it.type == MediaStreamType.AUDIO && !it.isExternal && it.index != null
}

/**
 * CE (#580): the server's index of the audio stream in [streams] that [choice] names, or null when
 * none matches. A transcode carries one audio track, so the choice has to go to the server with the
 * request; the player cannot select it afterwards.
 */
fun audioStreamIndex(choice: StoredChoice, streams: List<MediaStream>): Int? {
    val audio = transcodeAudioStreams(streams)
    val candidates = audio.map {
        TrackCandidate(it.language.trim().ifEmpty { null }, it.title.trim().ifEmpty { null })
    }
    return matchSeriesTrack(choice, candidates)?.let { audio[it].index }
}

/**
 * CE (#834): the server's index of the first audio track of [source] in [preferred], matched as a
 * saved choice of only a language is. Null without a preference, without such a track, when the
 * server's default track has that language already, or (#1225) when the source has fewer than two
 * audio tracks: there is nothing to choose, and for Cast an index costs direct play.
 */
fun preferredAudioStreamIndex(source: ItemSource, preferred: String?): Int? {
    val language = normalizeLanguage(preferred) ?: return null
    val audio = transcodeAudioStreams(source.mediaStreams)
    if (audio.size < 2) return null
    val defaultTrack = audio.firstOrNull { it.index == source.defaultAudioStreamIndex }
    if (defaultTrack != null && normalizeLanguage(defaultTrack.language) == language) return null
    return audioStreamIndex(StoredChoice(language, null, null), source.mediaStreams)
}

/**
 * The stream that plays, and the server's index of the audio stream it carries when the server
 * transcodes it (null when it plays directly: the player then selects among its tracks itself).
 */
data class ChosenAudio(val stream: ResolvedStream, val audioStreamIndex: Int?)

/**
 * #970 (step 16): the audio track a transcode carries (#580, #596, #834). A transcode carries one
 * audio track, the server's default unless the request names another, so when a stream is a
 * transcode and the user's track is not that default, its source is asked for once more, with the
 * track.
 *
 * One per play queue: it keeps the track each item was last requested with. The tracks the player
 * selects itself are [TrackPreferences]'.
 */
class TranscodeAudio(
    private val resolvePlayback: ResolvePlayback,
    private val saved: SeriesTrackPreferences,
    private val log: AppLog,
) {
    /**
     * CE (#580): the audio stream each item was last requested with, by the server's index. The
     * stream of a transcode does not say which track it carries, so a quality switch from one
     * transcode to another has only this to keep the track. A numeric index belongs
     * to its source and current track metadata, not to every version of the item.
     */
    private data class RequestedTrack(val sourceId: MediaSourceId, val track: MediaStream)
    private val requested = HashMap<ItemId, RequestedTrack>()

    /**
     * [resolved], the stream found for [item], with the audio track it should carry. In order: the
     * track picked in the audio dialog of a transcode ([picked], by the server's index, #596), the
     * track playing now ([playing], on a quality switch), the choice saved for the series, the
     * track this item was last requested with, the preferred audio language (#834). The language
     * comes last so that it never undoes a pick: a pick is kept as the last requested track. A
     * source that plays directly is returned as it is. When the second request fails, the default
     * track plays. [preferredLanguage] is the language to prefer for this item: the setting's, or
     * with "Original language" the item's own (#1215).
     */
    suspend fun choose(
        item: Item,
        resolved: ResolvedStream,
        playing: StoredChoice?,
        picked: Int?,
        maxBitrate: Int,
        preferredLanguage: String? = resolvePlayback.preferredAudioLanguage(),
        target: PlaybackTarget.LocalPlayer = resolvePlayback.localTarget(),
    ): ChosenAudio {
        val source = resolved.source
        if (!source.transcoded) return ChosenAudio(resolved, null)
        val default = ChosenAudio(resolved, source.defaultAudioStreamIndex)
        val audio = transcodeAudioStreams(source.mediaStreams)
        val remembered = requested[item.id]?.takeIf { previous ->
            previous.sourceId == source.id &&
                audio.singleOrNull { it.index == previous.track.index } == previous.track
        }?.track?.index
        val index =
            picked?.takeIf { index ->
                audio.count { it.index == index } == 1
            }
                ?: playing?.let { audioStreamIndex(it, source.mediaStreams) }
                ?: savedAudioChoice(item)?.let { audioStreamIndex(it, source.mediaStreams) }
                ?: remembered
                ?: preferredAudioStreamIndex(source, preferredLanguage)
                ?: return default
        val track = audio.singleOrNull { it.index == index } ?: return default
        requested[item.id] = RequestedTrack(source.id, track)
        if (index == source.defaultAudioStreamIndex) return default
        return try {
            resolvePlayback
                .sources(item.id, source.id, audioStreamIndex = index, maxBitrate = maxBitrate, target = target)
                .filter { it.id == source.id && it.type == ItemSourceType.REMOTE }
                .singleOrNull()
                ?.takeIf { response ->
                    // A request is not confirmation. Do not replace a working transcode
                    // with an empty, direct, ambiguous or explicitly different reply.
                    response.transcoded && response.path.isNotBlank() &&
                        response.defaultAudioStreamIndex == index &&
                        transcodeAudioStreams(response.mediaStreams).count { it.index == index } == 1
                }
                ?.let { ChosenAudio(resolved.copy(source = it), index) } ?: default
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The default track is better than no playback.
            log.error(e, "Failed to request audio stream $index")
            default
        }
    }

    /** The audio track saved for [item]'s series, or null: a movie has none. */
    private suspend fun savedAudioChoice(item: Item): StoredChoice? {
        if (item !is Episode) return null
        val preference =
            try {
                saved.getSeriesTrackPreferences(item.seriesId).firstOrNull {
                    it.trackType == TrackKind.AUDIO.storedType && !it.disabled
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(e, "Failed to read the series' track choice")
                null
            } ?: return null
        return StoredChoice(preference.language, preference.title, preference.positionInLanguage)
    }
}

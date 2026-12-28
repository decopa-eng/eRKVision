package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.log.port.AppLog
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.MediaStream
import dev.jdtech.jellyfin.domain.catalog.model.MediaStreamType
import dev.jdtech.jellyfin.domain.catalog.model.Movie
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.playback.model.SeriesTrackPreference
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import dev.jdtech.jellyfin.testing.FakeCurrentAccount
import dev.jdtech.jellyfin.testing.FakeNetworkConnectivity
import dev.jdtech.jellyfin.testing.FakePlayerSettings
import dev.jdtech.jellyfin.testing.FakeSeriesTrackPreferences
import dev.jdtech.jellyfin.testing.fakeRole
import dev.jdtech.jellyfin.testing.kotlinName
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * CE (#580, #596, #834), #970 (step 16): the audio track a transcode is asked for. What the queue
 * then carries is `PlaylistManagerAudioChoiceTest`'s in `player/local`.
 */
class TranscodeAudioTest {
    private val store = FakeSeriesTrackPreferences()
    private val settings = FakePlayerSettings()

    /** The audio stream index of every request for the sources, null for one without. */
    private val requests = mutableListOf<Int?>()
    private val targets = mutableListOf<PlaybackTarget>()
    private var failWithAudio = false
    private var responseOverride: List<ItemSource>? = null

    private val media =
        fakeRole<PlaybackMedia> { _, method, args ->
            when (method.kotlinName) {
                "getPlaybackSources" -> {
                    val audio = args[3] as Int?
                    requests += audio
                    targets += args[1] as PlaybackTarget
                    if (failWithAudio) error("server error")
                    responseOverride ?: listOf(source(transcodes = true, audio = audio))
                }
                else -> error("Unexpected call to ${method.kotlinName}")
            }
        }

    private val transcodeAudio =
        TranscodeAudio(
            ResolvePlayback(media, settings, FakeNetworkConnectivity(), qualityPerNetwork = true),
            store,
            AppLog.NONE,
        )

    private val episode = episode()

    private suspend fun choose(
        item: dev.jdtech.jellyfin.domain.catalog.model.Item = episode,
        transcodes: Boolean = true,
        playing: StoredChoice? = null,
        picked: Int? = null,
        preferredLanguage: String? = settings.preferredAudioLanguage,
        sourceOverride: ItemSource? = null,
    ) =
        transcodeAudio.choose(
            item,
            ResolvedStream(sourceOverride ?: source(transcodes, audio = null), cap = 0),
            playing,
            picked,
            maxBitrate = 0,
            preferredLanguage = preferredLanguage,
        )

    @Test
    fun `a stream that plays directly is returned as it is, with no track`() = runTest {
        store.rows += saved(language = "nld", title = "Nederlands")

        val chosen = choose(transcodes = false)

        assertNull(chosen.audioStreamIndex)
        assertEquals(emptyList(), requests)
        assertEquals(emptyList(), store.calls, message = "nothing to read for a direct stream")
    }

    @Test
    fun `without any choice the transcode carries the server's default track`() = runTest {
        val chosen = choose()

        assertEquals(ENGLISH, chosen.audioStreamIndex)
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `the order is the pick, the playing track, the saved choice, the last request, the language`() =
        runTest {
            settings.preferredAudioLanguage = "eng"
            store.rows += saved(language = "eng", title = "English")

            // The pick wins over the playing track and the saved choice.
            assertEquals(
                DUTCH,
                choose(playing = StoredChoice("eng", "English", 0), picked = DUTCH)
                    .audioStreamIndex,
            )
            // The playing track wins over the saved choice.
            assertEquals(
                DUTCH,
                choose(playing = StoredChoice("dut", "Nederlands", 0)).audioStreamIndex,
            )
            // The saved choice wins over the last request.
            assertEquals(ENGLISH, choose().audioStreamIndex)
            store.rows.clear()
            // Then the last request (English), not the preferred language.
            settings.preferredAudioLanguage = "nld"
            assertEquals(ENGLISH, choose().audioStreamIndex)
        }

    @Test
    fun `the language given for the item is the one asked for`() = runTest {
        // #1215: with "Original language" the player gives the item's own, not the setting's.
        settings.preferredAudioLanguage = "eng"

        assertEquals(DUTCH, choose(preferredLanguage = "nld").audioStreamIndex)
        assertEquals(listOf<Int?>(DUTCH), requests)
    }

    @Test
    fun `the track of the last request is kept per item`() = runTest {
        choose(picked = DUTCH)
        val other = episode()

        assertEquals(DUTCH, choose().audioStreamIndex)
        assertEquals(ENGLISH, choose(item = other).audioStreamIndex)
    }

    @Test
    fun `a track other than the default is asked for once more, by its index`() = runTest {
        val chosen = choose(picked = DUTCH)

        assertEquals(listOf<Int?>(DUTCH), requests)
        assertEquals(path(DUTCH), chosen.stream.url)
        assertEquals(0, chosen.stream.cap, message = "the cap of the first answer")
    }

    @Test
    fun `second audio request retains explicit session engine rather than global setting`() = runTest {
        settings.backend = "exoplayer"
        val target = PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, false)
        val resolved = ResolvedStream(source(transcodes = true, audio = null), cap = 0)
        val chosen = transcodeAudio.choose(episode, resolved, null, DUTCH, maxBitrate = 0, target = target)
        assertEquals(listOf<PlaybackTarget>(target), targets)
        assertEquals(DUTCH, chosen.audioStreamIndex)
        assertEquals("exoplayer", settings.backend)
    }

    @Test
    fun `when the second request fails the default track plays`() = runTest {
        failWithAudio = true
        val resolved = ResolvedStream(source(transcodes = true, audio = null), cap = 0)

        val chosen = transcodeAudio.choose(episode, resolved, null, DUTCH, maxBitrate = 0)

        assertSame(resolved, chosen.stream)
        assertEquals(ENGLISH, chosen.audioStreamIndex)
    }

    @Test
    fun `a movie has no saved choice to read`() = runTest {
        settings.preferredAudioLanguage = "nld"

        val chosen = choose(item = movie())

        assertEquals(DUTCH, chosen.audioStreamIndex, message = "the preferred language")
        assertEquals(emptyList(), store.calls)
    }

    @Test
    fun `a saved choice that fails to read is no choice`() = runTest {
        store.rows += saved(language = "nld", title = "Nederlands")
        store.failReads = true

        assertEquals(ENGLISH, choose().audioStreamIndex)
    }

    @Test
    fun `saved subtitles are no audio choice`() = runTest {
        store.rows += saved(language = "nld", title = "Nederlands").copy(trackType = 3)

        assertEquals(ENGLISH, choose().audioStreamIndex)
    }

    @Test
    fun `saved audio that was switched off is no audio choice`() = runTest {
        store.rows += saved(language = "nld", title = "Nederlands").copy(disabled = true)

        assertEquals(ENGLISH, choose().audioStreamIndex)
    }

    // The server's audio streams of a file, and a remembered choice among them (moved from
    // ServerAudioTracksTest in player/local).

    @Test
    fun `a choice gives the server's index of the audio stream`() {
        val streams =
            listOf(
                stream(0, "", type = MediaStreamType.VIDEO),
                stream(1, "eng", "English"),
                stream(2, "eng", "Commentary"),
                stream(3, "nld", "Nederlands"),
                stream(4, "nld", type = MediaStreamType.SUBTITLE),
            )
        // The position is among the audio streams of the language, not among all streams.
        assertEquals(3, audioStreamIndex(StoredChoice("dut", "Gone", 0), streams))
        assertEquals(2, audioStreamIndex(StoredChoice("en", "commentary", 0), streams))
        assertEquals(2, audioStreamIndex(StoredChoice("eng", null, 1), streams))
        assertNull(audioStreamIndex(StoredChoice("jpn", null, 0), streams))
    }

    @Test
    fun `a source with one audio track has no preferred track to ask for`() {
        // #1225: nothing to choose; the server's default index here names no stream at all.
        val one =
            source(transcodes = true, audio = 9)
                .copy(
                    mediaStreams = listOf(stream(DUTCH, "dut"), stream(3, "dut", external = true)),
                )
        assertNull(preferredAudioStreamIndex(one, "nld"))

        val two = one.copy(mediaStreams = one.mediaStreams + stream(ENGLISH, "eng"))
        assertEquals(DUTCH, preferredAudioStreamIndex(two, "nld"))
    }

    @Test
    fun `external audio and streams without an index are not requested`() {
        val streams =
            listOf(stream(1, "eng"), stream(2, "nld", external = true), stream(null, "deu"))
        assertNull(audioStreamIndex(StoredChoice("nld", null, 0), streams))
        assertNull(audioStreamIndex(StoredChoice("deu", null, 0), streams))
        assertEquals(1, audioStreamIndex(StoredChoice("eng", null, 0), streams))
    }


    @Test
    fun `remembered numeric index is not reused across different versions`() = runTest {
        assertEquals(DUTCH, choose(picked = DUTCH).audioStreamIndex)
        val alternate = source(true, null).copy(
            id = "alternate".toMediaSourceId(),
            mediaStreams = listOf(stream(ENGLISH, "eng", "English"), stream(DUTCH, "jpn", "Japanese")),
        )
        assertEquals(ENGLISH, choose(sourceOverride = alternate).audioStreamIndex)
        assertEquals(listOf<Int?>(DUTCH), requests)
        // Returning to the original version can still use its unchanged choice.
        assertEquals(DUTCH, choose().audioStreamIndex)
        assertEquals(listOf<Int?>(DUTCH, DUTCH), requests)
    }

    @Test
    fun `remembered index is not reused after track metadata changes in the same source`() = runTest {
        choose(picked = DUTCH)
        val changed = source(true, null).copy(
            mediaStreams = listOf(stream(ENGLISH, "eng", "English"), stream(DUTCH, "tur", "Turkish")),
        )
        assertEquals(ENGLISH, choose(sourceOverride = changed).audioStreamIndex)
        assertEquals(listOf<Int?>(DUTCH), requests)
    }

    @Test
    fun `removed remembered track falls through to preferred language`() = runTest {
        choose(picked = DUTCH)
        val changed = source(true, null).copy(
            mediaStreams = listOf(stream(ENGLISH, "eng", "English"), stream(3, "dut", "Nederlands")),
        )
        // The server must return the new track inventory, not the old fixture rows.
        responseOverride = listOf(changed.copy(path = path(3), defaultAudioStreamIndex = 3))
        assertEquals(3, choose(sourceOverride = changed, preferredLanguage = "nld").audioStreamIndex)
        assertEquals(listOf<Int?>(DUTCH, 3), requests)
    }

    @Test
    fun `ambiguous remembered and explicit indices are not requested`() = runTest {
        choose(picked = DUTCH)
        val ambiguous = source(true, null).copy(
            mediaStreams = listOf(stream(ENGLISH, "eng", "English"),
                stream(DUTCH, "dut", "Nederlands"), stream(DUTCH, "tur", "Turkish")),
        )
        assertEquals(ENGLISH, choose(sourceOverride = ambiguous, picked = DUTCH).audioStreamIndex)
        assertEquals(ENGLISH, choose(sourceOverride = ambiguous, preferredLanguage = "tur").audioStreamIndex)
        assertEquals(listOf<Int?>(DUTCH), requests)
    }


    @Test
    fun `server response must confirm requested transcode track without ambiguity`() = runTest {
        val original = ResolvedStream(source(true, null), cap = 0)
        val requested = source(true, DUTCH)
        val invalid = listOf(
            listOf(source(true, ENGLISH)),
            listOf(requested.copy(defaultAudioStreamIndex = null)),
            listOf(requested.copy(path = "")),
            listOf(requested.copy(transcoded = false)),
            listOf(requested.copy(id = "other".toMediaSourceId())),
            listOf(requested, requested),
            listOf(requested.copy(mediaStreams = listOf(stream(ENGLISH, "eng")))),
            listOf(requested.copy(mediaStreams = requested.mediaStreams + stream(DUTCH, "tur"))),
        )
        for (response in invalid) {
            responseOverride = response
            val chosen = transcodeAudio.choose(episode, original, null, DUTCH, 0)
            assertSame(original, chosen.stream)
            assertEquals(ENGLISH, chosen.audioStreamIndex)
        }
        assertEquals(List<Int?>(invalid.size) { DUTCH }, requests)
    }

    @Test
    fun `confirmed server transcode preserves cap and selected track`() = runTest {
        val original = ResolvedStream(source(true, null), cap = 123456)
        val response = source(true, DUTCH).copy(playSessionId = "new-session")
        responseOverride = listOf(response, response.copy(type = ItemSourceType.LOCAL))
        val chosen = transcodeAudio.choose(episode, original, null, DUTCH, 123456)
        assertEquals(response, chosen.stream.source)
        assertEquals(123456, chosen.stream.cap)
        assertEquals(DUTCH, chosen.audioStreamIndex)
    }

    private fun saved(language: String, title: String) =
        SeriesTrackPreference(
            FakeCurrentAccount().getUserId(),
            episode.seriesId,
            TrackKind.AUDIO.storedType,
            disabled = false,
            language = language,
            title = title,
            positionInLanguage = 0,
        )

    private fun source(transcodes: Boolean, audio: Int?) =
        ItemSource(
            id = SOURCE.toMediaSourceId(),
            name = "Source",
            type = ItemSourceType.REMOTE,
            path = path(audio),
            size = 0L,
            mediaStreams =
                listOf(stream(ENGLISH, "eng", "English"), stream(DUTCH, "dut", "Nederlands")),
            transcoded = transcodes,
            defaultAudioStreamIndex = audio ?: ENGLISH,
        )

    private fun stream(
        index: Int?,
        language: String,
        title: String = "",
        type: MediaStreamType = MediaStreamType.AUDIO,
        external: Boolean = false,
    ) =
        MediaStream(
            title = title,
            displayTitle = null,
            language = language,
            type = type,
            codec = "aac",
            profile = null,
            isExternal = external,
            path = null,
            channelLayout = null,
            videoRangeType = null,
            height = null,
            width = null,
            videoDoViTitle = null,
            index = index,
        )

    private fun episode() =
        Episode(
            id = UUID.randomUUID().toString().toItemId(),
            name = "Episode 1",
            originalTitle = null,
            overview = "",
            indexNumber = 1,
            indexNumberEnd = null,
            parentIndexNumber = 1,
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = false,
            runtimeTicks = 0L,
            playbackPositionTicks = 0L,
            premiereDate = null,
            seriesId = UUID.randomUUID().toString().toItemId(),
            seriesName = "Show",
            seasonId = UUID.randomUUID().toString().toItemId(),
            seasonName = "Season 1",
            communityRating = null,
            people = emptyList(),
            missing = false,
            images = ItemImages(),
            chapters = emptyList(),
            trickplayInfo = null,
        )

    private fun movie() =
        Movie(
            id = UUID.randomUUID().toString().toItemId(),
            name = "Movie",
            originalTitle = null,
            overview = "",
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = false,
            runtimeTicks = 0L,
            playbackPositionTicks = 0L,
            premiereDate = null,
            people = emptyList(),
            genres = emptyList(),
            communityRating = null,
            officialRating = null,
            status = "",
            productionYear = null,
            endDate = null,
            trailer = null,
            images = ItemImages(),
            chapters = emptyList(),
            trickplayInfo = null,
        )

    private companion object {
        const val SOURCE = "source"
        const val ENGLISH = 1
        const val DUTCH = 2

        fun path(audio: Int?) = "http://server/master.m3u8?AudioStreamIndex=${audio ?: ENGLISH}"
    }
}

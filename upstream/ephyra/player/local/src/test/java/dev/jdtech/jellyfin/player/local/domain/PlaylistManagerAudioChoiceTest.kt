package dev.jdtech.jellyfin.player.local.domain

import androidx.media3.common.C
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.MediaStream
import dev.jdtech.jellyfin.domain.catalog.model.MediaStreamType
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.playback.model.SeriesTrackPreference
import dev.jdtech.jellyfin.domain.playback.rule.StoredChoice
import dev.jdtech.jellyfin.testing.FakePlayerSettings
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.asItemIdOrNull
import dev.jdtech.jellyfin.testing.kotlinName
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * CE (#580): a transcode carries one audio track, so the user's track goes to the server with the
 * request. The fake server here answers a request that names an audio stream with a stream for it.
 */
class PlaylistManagerAudioChoiceTest {
    private var episode = episode()

    /** The audio stream index of every playback request, null for one without. */
    private val requests = mutableListOf<Int?>()

    @Test
    fun `a transcode is requested again with the audio track saved for the series`() {
        val manager = playlistManager(repository(transcodes = true, saved = dutch()))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(listOf(null, DUTCH), requests)
        assertEquals(path(DUTCH), item?.mediaSourceUri)
    }

    @Test
    fun `a saved track that is the server's default needs no second request`() {
        val saved = dutch().copy(language = "eng", title = "English")
        val manager = playlistManager(repository(transcodes = true, saved = saved))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(listOf<Int?>(null), requests)
        assertEquals(path(null), item?.mediaSourceUri)
    }

    @Test
    fun `a source that plays directly is not requested again`() {
        val manager = playlistManager(repository(transcodes = false, saved = dutch()))

        runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(listOf<Int?>(null), requests)
    }

    @Test
    fun `without a saved track the server's default plays`() {
        val manager = playlistManager(repository(transcodes = true, saved = null))

        runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(listOf<Int?>(null), requests)
    }

    @Test
    fun `a saved choice for subtitles is not an audio choice`() {
        val saved = dutch().copy(trackType = C.TRACK_TYPE_TEXT)
        val manager = playlistManager(repository(transcodes = true, saved = saved))

        runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(listOf<Int?>(null), requests)
    }

    @Test
    fun `a quality switch carries the playing track, and keeps it from one transcode to the next`() {
        val manager = playlistManager(repository(transcodes = true, saved = null))
        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!
        requests.clear()

        // The stream that plays directly names its tracks.
        val first = runBlocking {
            manager.recreatePlayerItem(item, StoredChoice("nl", "Nederlands", 0))
        }
        // The transcode's single track has no name: the track of the last request stays.
        val second = runBlocking { manager.recreatePlayerItem(first, null) }

        assertEquals(listOf(null, DUTCH, null, DUTCH), requests)
        assertEquals(path(DUTCH), first.mediaSourceUri)
        assertEquals(path(DUTCH), second.mediaSourceUri)
    }

    @Test
    fun `a transcode lists the file's audio tracks and names the one it carries`() {
        val manager = playlistManager(repository(transcodes = true, saved = dutch()))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        assertEquals(listOf(ENGLISH, DUTCH), item.audioTracks.map { it.index })
        assertEquals(listOf("English", "Nederlands"), item.audioTracks.map { it.title })
        assertEquals(DUTCH, item.audioStreamIndex)
    }

    @Test
    fun `without a choice the transcode carries the server's default track`() {
        val manager = playlistManager(repository(transcodes = true, saved = null))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        assertEquals(ENGLISH, item.audioStreamIndex)
    }

    @Test
    fun `a stream that plays directly lists no server audio tracks`() {
        val manager = playlistManager(repository(transcodes = false, saved = dutch()))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        assertEquals(emptyList<Int>(), item.audioTracks.map { it.index })
        assertNull(item.audioStreamIndex)
    }

    @Test
    fun `a track picked in the audio dialog of a transcode is requested by its index`() {
        // #596: it wins over the choice saved for the series, and stays on the next switch.
        val saved = dutch().copy(language = "eng", title = "English")
        val manager = playlistManager(repository(transcodes = true, saved = saved))
        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!
        requests.clear()

        val picked = runBlocking { manager.recreatePlayerItem(item, audioStreamIndex = DUTCH) }

        assertEquals(listOf(null, DUTCH), requests)
        assertEquals(path(DUTCH), picked.mediaSourceUri)
        assertEquals(DUTCH, picked.audioStreamIndex)
    }

    @Test
    fun `a picked index the file does not have is ignored`() {
        val manager = playlistManager(repository(transcodes = true, saved = null))
        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!
        requests.clear()

        val picked = runBlocking { manager.recreatePlayerItem(item, audioStreamIndex = 9) }

        assertEquals(listOf<Int?>(null), requests)
        assertEquals(ENGLISH, picked.audioStreamIndex)
    }

    @Test
    fun `when the request for the picked track fails the item names the track that plays`() {
        val manager =
            playlistManager(repository(transcodes = true, saved = null, failWithAudio = true))
        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        val picked = runBlocking { manager.recreatePlayerItem(item, audioStreamIndex = DUTCH) }

        assertEquals(path(null), picked.mediaSourceUri)
        assertEquals(ENGLISH, picked.audioStreamIndex)
    }

    @Test
    fun `a downloaded copy plays as before, whatever the server would transcode`() {
        val manager =
            playlistManager(repository(transcodes = true, saved = dutch(), downloaded = true))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(listOf<Int?>(null), requests)
        assertEquals(DOWNLOAD, item?.mediaSourceUri)
        // #596: its audio dialog lists the player's tracks, as before.
        assertEquals(0, item?.audioTracks?.size)
    }

    @Test
    fun `when the second request fails the default track plays`() {
        val manager =
            playlistManager(repository(transcodes = true, saved = dutch(), failWithAudio = true))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(path(null), item?.mediaSourceUri)
    }

    @Test
    fun `an item carries the play session of the stream it plays`() {
        // #728: the reports name it once the player loads the stream, not when the server answers.
        val manager = playlistManager(repository(transcodes = true, saved = dutch()))
        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        assertEquals(session(DUTCH), item.playSessionId, message = "the answer with the track")
    }

    @Test
    fun `when the request for the picked track fails the item keeps the session that plays`() {
        val manager =
            playlistManager(repository(transcodes = true, saved = null, failWithAudio = true))
        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        val picked = runBlocking { manager.recreatePlayerItem(item, audioStreamIndex = DUTCH) }

        assertEquals(session(null), picked.playSessionId, message = "the default track plays")
    }

    @Test
    fun `a stream that plays directly has no play session`() {
        val manager = playlistManager(repository(transcodes = false, saved = null))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        assertNull(item.playSessionId, message = "no transcode to name")
    }

    @Test
    fun `a transcode is requested again with the preferred audio language`() {
        // #834: the settings' value, as the language list stores it.
        val manager = preferring("nld", repository(transcodes = true, saved = null))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        assertEquals(listOf(null, DUTCH), requests)
        assertEquals(path(DUTCH), item.mediaSourceUri)
        assertEquals(DUTCH, item.audioStreamIndex)
    }

    @Test
    fun `a preferred language the server's default track has needs no second request`() {
        val manager = preferring("eng", repository(transcodes = true, saved = null))

        runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(listOf<Int?>(null), requests)
    }

    @Test
    fun `a preferred language the file does not have leaves the server's default`() {
        val manager = preferring("fra", repository(transcodes = true, saved = null))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        assertEquals(listOf<Int?>(null), requests)
        assertEquals(ENGLISH, item.audioStreamIndex)
    }

    @Test
    fun `the track saved for the series wins over the preferred language`() {
        val saved = dutch().copy(language = "eng", title = "English")
        val manager = preferring("nld", repository(transcodes = true, saved = saved))

        runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }

        assertEquals(listOf<Int?>(null), requests)
    }

    @Test
    fun `the playing track wins over the preferred language on a quality switch`() {
        val manager = preferring("nld", repository(transcodes = true, saved = null))
        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!
        requests.clear()

        val switched = runBlocking {
            manager.recreatePlayerItem(item, StoredChoice("eng", "English", 0))
        }

        assertEquals(listOf<Int?>(null), requests)
        assertEquals(ENGLISH, switched.audioStreamIndex)
    }

    @Test
    fun `a track picked in the audio dialog stays over the preferred language`() {
        val manager = preferring("nld", repository(transcodes = true, saved = null))
        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        val picked = runBlocking { manager.recreatePlayerItem(item, audioStreamIndex = ENGLISH) }
        // A quality switch from that transcode: its single track has no name.
        val switched = runBlocking { manager.recreatePlayerItem(picked, null) }

        assertEquals(ENGLISH, picked.audioStreamIndex)
        assertEquals(ENGLISH, switched.audioStreamIndex)
        assertEquals(path(null), switched.mediaSourceUri)
    }

    @Test
    fun `a source that plays directly is not requested again for the preferred language`() {
        // The player selects the preferred language among its tracks itself.
        val manager = preferring("nld", repository(transcodes = false, saved = null))

        val item = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        assertEquals(listOf<Int?>(null), requests)
        assertNull(item.audioStreamIndex)
    }

    @Test
    fun `with the original language a transcode starts in it, unless a saved track wins`() {
        // #1215: the item starts in the language of the one track its transcode carries.
        episode = episode.copy(originalLanguage = "nl")
        val original = FakePlayerSettings(preferOriginalAudioLanguage = true)
        val dutchStart = runBlocking {
            playlistManager(repository(transcodes = true, saved = null), original)
                .getInitialItem(episode.id, ItemKind.EPISODE)!!
        }
        val saved = dutch().copy(language = "eng", title = "English")
        val englishStart = runBlocking {
            playlistManager(repository(transcodes = true, saved = saved), original)
                .getInitialItem(episode.id, ItemKind.EPISODE)!!
        }

        assertEquals(DUTCH, dutchStart.audioStreamIndex)
        assertEquals("nld", dutchStart.originalAudioLanguage)
        assertEquals(ENGLISH, englishStart.audioStreamIndex)
        assertEquals("eng", englishStart.originalAudioLanguage)
    }

    /** A [PlaylistManager] over [repository] with [language] as the preferred audio language. */
    private fun preferring(language: String, repository: FakeRoles) =
        playlistManager(repository, FakePlayerSettings(preferredAudioLanguage = language))

    private fun repository(
        transcodes: Boolean,
        saved: SeriesTrackPreference?,
        failWithAudio: Boolean = false,
        downloaded: Boolean = false,
    ) =
        FakeRoles(ItemCatalog::class, SeriesTrackPreferences::class, PlaybackMedia::class) {
            _,
            method,
            args ->
            when (method.kotlinName) {
                "getEpisode" -> episode
                "getEpisodes" -> listOf(episode)
                "getPlaybackSources" -> {
                    val audio = args[3] as Int?
                    requests += audio
                    if (audio != null) {
                        assertEquals(SOURCE, args[2], message = "the server needs the source's id")
                        if (failWithAudio) error("server error")
                    }
                    listOf(source(transcodes, audio)) +
                        if (downloaded) listOf(download()) else emptyList()
                }
                "getSeriesTrackPreferences" -> {
                    assertEquals(episode.seriesId, args[0].asItemIdOrNull())
                    listOfNotNull(saved)
                }
                else -> error("Unexpected call to ${method.kotlinName}")
            }
        }

    private fun dutch() =
        SeriesTrackPreference(
            userId = UUID.randomUUID().toString().toUserId(),
            seriesId = episode.seriesId,
            trackType = C.TRACK_TYPE_AUDIO,
            disabled = false,
            // As ExoPlayer stores it; the server says "nld" or, from the file's tag, "dut".
            language = "nld",
            title = "Nederlands",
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
                listOf(audio(ENGLISH, "eng", "English"), audio(DUTCH, "dut", "Nederlands")),
            transcoded = transcodes,
            defaultAudioStreamIndex = audio ?: ENGLISH,
            playSessionId = if (transcodes) session(audio) else null,
        )

    /** The play session of the server's answer for [audio]. */
    private fun session(audio: Int?) = "session-$audio"

    private fun download() =
        ItemSource(
            id = SOURCE.toMediaSourceId(),
            name = "Source",
            type = ItemSourceType.LOCAL,
            path = DOWNLOAD,
            size = 4096L,
            mediaStreams = emptyList(),
            downloadId = 1L,
        )

    private fun audio(index: Int, language: String, title: String) =
        MediaStream(
            title = title,
            displayTitle = title,
            language = language,
            type = MediaStreamType.AUDIO,
            codec = "aac",
            profile = null,
            isExternal = false,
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

    private companion object {
        const val SOURCE = "source"
        const val ENGLISH = 1
        const val DUTCH = 2
        const val DOWNLOAD = "/downloads/Show/S01/S01E01 - Episode.mkv"

        fun path(audio: Int?) = "http://server/master.m3u8?AudioStreamIndex=${audio ?: ENGLISH}"
    }
}

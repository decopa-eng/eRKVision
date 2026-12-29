package dev.jdtech.jellyfin.application.catalog.service

import dev.jdtech.jellyfin.application.server.port.KnownServerState
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.Library
import dev.jdtech.jellyfin.domain.catalog.model.Movie
import dev.jdtech.jellyfin.domain.catalog.model.Segment
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType
import dev.jdtech.jellyfin.domain.catalog.port.ItemExtrasPort
import dev.jdtech.jellyfin.domain.common.model.ServerId
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.playback.model.DeviceDecoders
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.model.ProbedCodecs
import dev.jdtech.jellyfin.domain.playback.model.SeriesTrackPreference
import dev.jdtech.jellyfin.domain.playback.port.DeviceCodecs
import dev.jdtech.jellyfin.domain.playback.port.PlaybackPort
import dev.jdtech.jellyfin.domain.playback.port.PlaybackRequest
import dev.jdtech.jellyfin.domain.server.model.ServerException
import dev.jdtech.jellyfin.domain.server.port.MediaServer
import dev.jdtech.jellyfin.domain.userdata.model.PlayState
import dev.jdtech.jellyfin.testing.ContractLibrary
import dev.jdtech.jellyfin.testing.FakeLibrary
import dev.jdtech.jellyfin.testing.FakeMediaServer
import dev.jdtech.jellyfin.testing.FakeRepositoryStores
import dev.jdtech.jellyfin.testing.fakeRole
import dev.jdtech.jellyfin.testing.kotlinName
import java.lang.reflect.Method
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * #966: the repository over [FakeMediaServer] and the fake stores, without Android: what it asks
 * the server, what it takes from the stores when the server does not answer (#281, #775), the user
 * data it writes and reports (#281, #635), and that a cancelled request stays cancelled. The same
 * paths over Room are in `data`'s tests. #1104: the repository runs on the test's dispatcher, in
 * its virtual time, and reads a clock that stands still at [NOW].
 */
class MediaRepositoryImplTest {
    private val serverId = "server-1".toServerId()
    private val otherServer = "server-2".toServerId()
    private val userId = ContractLibrary.userId

    private val movie = ContractLibrary.movieWithResume
    private val episode = ContractLibrary.season1Episodes[0]

    private val server = FakeMediaServer()
    private val stores = FakeRepositoryStores()
    private var current: ServerId? = serverId
    private var syncRequests = 0
    private var knownAway = false
    private var skippedServerRequests = 0

    /** Where the repository runs: each test runs on it too, in [runOnIo]. */
    private val io = StandardTestDispatcher()

    private fun runOnIo(body: suspend TestScope.() -> Unit) = runTest(io, testBody = body)

    private val repository =
        stores.repository(
            server,
            io = io,
            clock = { NOW },
            currentServer = { current },
            syncRequester = { syncRequests++ },
            knownServerState =
                object : KnownServerState {
                    override fun isKnownUnreachable() = knownAway

                    override fun onServerSkipped() { skippedServerRequests++ }
                },
        )

    private fun away() = server.failWith(ServerException.Unreachable())

    @Test
    fun `an item comes from the server while it answers`() = runOnIo {
        stores.items.put(serverId, movie.copy(name = "Stored"))

        assertEquals(movie.name, repository.getMovie(movie.id).name)
    }

    /**
     * CE (#1076): a music video downloaded before kinds were stored is a movie in the store; the
     * server's answer gives it its kind, and a stored movie the server calls a movie stays one.
     */
    @Test
    fun `a stored movie takes the kind the server reports`() = runOnIo {
        val clipServer =
            FakeMediaServer(
                object : FakeLibrary by ContractLibrary {
                    override val items =
                        ContractLibrary.items.map {
                            if (it.id == movie.id) (it as Movie).copy(kind = ItemKind.MUSIC_VIDEO)
                            else it
                        }
                },
            )
        val clips =
            stores.repository(clipServer, currentServer = { serverId }, io = io, clock = { NOW })
        stores.items.put(serverId, movie, ContractLibrary.favoriteMovie)

        assertEquals(ItemKind.MUSIC_VIDEO, clips.getMovie(movie.id).kind)
        assertEquals(
            ItemKind.MUSIC_VIDEO,
            stores.items.movieOfServer(movie.id, serverId)!!.load(userId).kind,
        )
        clips.getMovie(ContractLibrary.favoriteMovie.id)
        assertEquals(
            ItemKind.MOVIE,
            stores.items
                .movieOfServer(ContractLibrary.favoriteMovie.id, serverId)!!
                .load(userId)
                .kind,
        )
    }

    @Test
    fun `an item comes from the store of the current server when the server is away`() = runOnIo {
        stores.items.put(serverId, movie.copy(name = "Stored"))
        away()

        assertEquals("Stored", repository.getMovie(movie.id).name)
        assertEquals("Stored", repository.getItem(movie.id)?.name)
        current = otherServer
        assertFailsWith<ServerException> { repository.getMovie(movie.id) }
    }

    @Test
    fun `stored playable metadata skips a known unreachable server and probes for recovery`() = runOnIo {
        stores.items.put(serverId, movie.copy(name = "Stored movie"), episode.copy(name = "Stored episode"))
        knownAway = true

        assertEquals("Stored movie", repository.getMovie(movie.id).name)
        assertEquals("Stored episode", repository.getEpisode(episode.id).name)
        assertTrue(server.calls.isEmpty())
        assertEquals(2, skippedServerRequests)

        knownAway = false
        assertEquals(movie.name, repository.getMovie(movie.id).name)
        assertEquals(episode.name, repository.getEpisode(episode.id).name)
        assertTrue(server.calls.isNotEmpty())
        assertEquals(2, skippedServerRequests)
    }

    @Test
    fun `known unreachable metadata never substitutes another servers stored movie or episode`() = runOnIo {
        stores.items.put(otherServer, movie.copy(name = "Other movie"), episode.copy(name = "Other episode"))
        knownAway = true
        away()

        assertFailsWith<ServerException> { repository.getMovie(movie.id) }
        assertFailsWith<ServerException> { repository.getEpisode(episode.id) }
        assertEquals(0, skippedServerRequests)
    }

    @Test
    fun `a list known to be away comes from the store without asking the server`() = runOnIo {
        stores.lists.favorites[serverId to userId] = listOf(movie)
        knownAway = true

        val result = repository.getFavoriteItems()

        assertTrue(result.fromStore)
        assertEquals(listOf(movie.id), result.items.map { it.id })
        assertFalse("favorites" in server.calls)
    }

    @Test
    fun `stored items and lists are the current user's`() = runOnIo {
        val other = "00000000-0000-0000-0000-000000000002".toUserId()
        stores.items.put(serverId, movie)
        stores.items.putForUser(userId, movie.copy(favorite = true))
        stores.items.putForUser(other, movie.copy(favorite = false, played = true))
        stores.lists.favorites[serverId to other] = listOf(episode)
        // Something is downloaded, so no favourites downloaded is an answer of its own.
        stores.lists.libraries[serverId] = listOf(ContractLibrary.moviesLibrary)
        away()

        val stored = repository.getMovie(movie.id)
        assertTrue(stored.favorite)
        assertFalse(stored.played)
        knownAway = true
        assertTrue(repository.getFavoriteItems().items.isEmpty(), "another user's favourites")
    }

    @Test
    fun `a list the server answers is the server's`() = runOnIo {
        stores.lists.favorites[serverId to userId] = listOf(movie)

        val result = repository.getFavoriteItems()

        assertFalse(result.fromStore)
        assertTrue("favorites" in server.calls)
    }

    @Test
    fun `the stored libraries are paged from the store`() = runOnIo {
        val stored = ContractLibrary.season1Episodes.take(3)
        stores.lists.libraryContents[serverId to StoredLibraries.SHOWS] = stored

        val page =
            repository.getItemsPage(
                parentId = StoredLibraries.SHOWS,
                startIndex = 1,
                limit = 1,
                includeTotal = true,
            )

        assertEquals(listOf(stored[1].id), page.items.map { it.id })
        assertEquals(3, page.totalRecordCount)
        assertTrue(server.calls.isEmpty(), "the server does not know these ids: ${server.calls}")
    }

    @Test
    fun `without the server the libraries are the stored ones`() = runOnIo {
        val library =
            Library(
                id = StoredLibraries.MOVIES,
                name = "Movies",
                type = ContractLibrary.moviesLibrary.type,
                images = ContractLibrary.moviesLibrary.images,
            )
        stores.lists.libraries[serverId] = listOf(library)
        knownAway = true

        assertEquals(listOf(library), repository.getLibraries().items)
    }

    /** CE (#1054): something of the server is downloaded, and what Home's rows hold of it. */
    private fun storeHomeRows() {
        stores.lists.libraries[serverId] = listOf(storedMovies)
        stores.lists.homeSuggestions[serverId] = listOf(movie)
        stores.lists.resumeItems[serverId to userId] = listOf(movie)
        stores.lists.nextUp[serverId to userId] = listOf(episode)
    }

    private val storedMovies =
        Library(
            id = StoredLibraries.MOVIES,
            name = "Movies",
            type = ContractLibrary.moviesLibrary.type,
            images = ContractLibrary.moviesLibrary.images,
        )

    @Test
    fun `the rows of Home come from the store without asking a server known to be away`() =
        runOnIo {
            storeHomeRows()
            knownAway = true

            val suggestions = repository.getSuggestions()
            val resume = repository.getResumeItems()
            val nextUp = repository.getNextUpItems()
            val libraries = repository.getHomeLibraries()

            assertTrue(
                suggestions.fromStore &&
                    resume.fromStore &&
                    nextUp.fromStore &&
                    libraries.fromStore,
            )
            assertEquals(listOf(movie.id), suggestions.items.map { it.id })
            assertEquals(listOf(movie.id), resume.items.map { it.id })
            assertEquals(listOf(episode.id), nextUp.items.map { it.id })
            assertEquals(listOf(storedMovies), libraries.items)
            assertTrue(server.calls.isEmpty(), "the server was asked: ${server.calls}")
        }

    @Test
    fun `the rows of Home are the server's while it answers`() = runOnIo {
        storeHomeRows()

        assertFalse(repository.getSuggestions().fromStore)
        assertFalse(repository.getResumeItems().fromStore)
        assertFalse(repository.getNextUpItems().fromStore)
        val libraries = repository.getHomeLibraries()
        assertFalse(libraries.fromStore)
        assertEquals(repository.getUserViews(), libraries.items)
    }

    @Test
    fun `a row of Home left unanswered comes from the store, a refused one fails`() = runOnIo {
        storeHomeRows()
        away()
        assertTrue(repository.getSuggestions().fromStore)
        assertTrue(repository.getResumeItems().fromStore)
        assertTrue(repository.getNextUpItems().fromStore)
        assertTrue(repository.getHomeLibraries().fromStore)
        // The editor of Home's rows stores the server's libraries: it never gets the stored
        // ones.
        assertFailsWith<ServerException> { repository.getUserViews() }

        // The server is there and says no: an error to show, not a reason to show less.
        server.failWith(ServerException.HttpStatus(500))
        assertFailsWith<ServerException> { repository.getSuggestions() }
        assertFailsWith<ServerException> { repository.getResumeItems() }
        assertFailsWith<ServerException> { repository.getNextUpItems() }
        assertFailsWith<ServerException> { repository.getHomeLibraries() }
    }

    @Test
    fun `a stored row of Home is read and mapped for one user, also across a switch`() = runOnIo {
        // The client switches user between the read of the rows and their mapping. The rows
        // picked by one user's play states are mapped with that user's data, not the other's
        // (the fake's rows fail when they are loaded for another user than they were read for).
        val other = "00000000-0000-0000-0000-000000000002".toUserId()
        storeHomeRows()
        knownAway = true
        stores.lists.afterRowsRead = { server.session.userId = other }

        val resume = repository.getResumeItems()
        server.session.userId = userId
        val nextUp = repository.getNextUpItems()

        assertEquals(listOf(movie.id), resume.items.map { it.id })
        assertEquals(listOf(episode.id), nextUp.items.map { it.id })
    }

    @Test
    fun `with downloads an empty row of Home is an answer`() = runOnIo {
        // Something is downloaded, nothing of it was started: Continue Watching is empty, and Home
        // is the other rows, not an error.
        stores.lists.libraries[serverId] = listOf(storedMovies)
        knownAway = true

        val resume = repository.getResumeItems()

        assertTrue(resume.fromStore)
        assertTrue(resume.items.isEmpty())
    }

    @Test
    fun `with nothing downloaded the rows of Home are the server's alone`() = runOnIo {
        // TV, or a phone without downloads: known to be away or not, the server is asked and its
        // error comes through, so Home shows its error page as before.
        knownAway = true
        assertFalse(repository.getSuggestions().fromStore)
        assertTrue("suggestions" in server.calls)

        away()
        assertFailsWith<ServerException> { repository.getSuggestions() }
        assertFailsWith<ServerException> { repository.getResumeItems() }
        assertFailsWith<ServerException> { repository.getNextUpItems() }
        assertFailsWith<ServerException> { repository.getHomeLibraries() }
    }

    @Test
    fun `the rows of Home are those stored for the current server`() = runOnIo {
        storeHomeRows()
        knownAway = true
        current = otherServer

        // Nothing of this server is downloaded: the server is asked.
        assertFalse(repository.getResumeItems().fromStore)
    }

    @Test
    fun `the Latest row of a stored library is its downloads, the newest first`() = runOnIo {
        val downloads = ContractLibrary.season1Episodes.take(3)
        stores.lists.libraryContents[serverId to StoredLibraries.SHOWS] = downloads
        stores.lists.downloadedAt[downloads[0].id] = 2_000L
        stores.lists.downloadedAt[downloads[1].id] = 3_000L
        stores.lists.downloadedAt[downloads[2].id] = 1_000L

        val latest = repository.getLatestMedia(StoredLibraries.SHOWS)

        assertEquals(
            listOf(downloads[1].id, downloads[0].id, downloads[2].id),
            latest.map { it.id },
        )
        assertTrue(server.calls.isEmpty(), "the server does not know these ids: ${server.calls}")
    }

    @Test
    fun `a finished download plays without asking the server`() = runOnIo {
        val local = movie.sources.first().copy(type = ItemSourceType.LOCAL, path = "/movie.mkv")
        stores.sources.put(serverId, movie.id, local)

        assertEquals(listOf(local), repository.getPlaybackSources(movie.id, TARGET))
        assertFalse("sources" in server.calls)
    }

    @Test
    fun `an unfinished download is not played, the server is asked`() = runOnIo {
        val partial =
            movie.sources.first().copy(type = ItemSourceType.LOCAL, path = "/movie.mkv.download")
        stores.sources.put(serverId, movie.id, partial)

        repository.getPlaybackSources(movie.id, TARGET)

        assertTrue("sources" in server.calls)
    }

    @Test
    fun `ExoPlayer playback hands the probed decoders to the server and checks the display on every call`() =
        runOnIo {
            val probed = ProbedCodecs(mapOf("hevc" to setOf("Main 10")), setOf("aac"))
            var displayDolbyVision = true
            var probeCalls = 0
            var displayChecks = 0
            val codecs =
                object : DeviceCodecs {
                    override fun probedCodecsSnapshot(): ProbedCodecs {
                        probeCalls++
                        return probed
                    }

                    override fun displaySupportsDolbyVision(): Boolean {
                        displayChecks++
                        return displayDolbyVision
                    }
                }
            val recorded = mutableListOf<PlaybackRequest>()
            val recordingServer =
                object : MediaServer by server {
                    override val playback: PlaybackPort =
                        object : PlaybackPort by server.playback {
                            override suspend fun sources(request: PlaybackRequest) =
                                server.playback.sources(request).also { recorded += request }
                        }
                }
            val repo =
                stores.repository(
                    recordingServer,
                    currentServer = { current },
                    deviceCodecs = codecs,
                    io = io,
                    clock = { NOW },
                )

            repo.getPlaybackSources(
                movie.id,
                PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, directPlayDolbyVision = true),
            )
            displayDolbyVision = false
            repo.getPlaybackSources(
                movie.id,
                PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, directPlayDolbyVision = true),
            )
            repo.getPlaybackSources(
                movie.id,
                PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, directPlayDolbyVision = false),
            )

            assertEquals(3, probeCalls)
            assertEquals(2, displayChecks)
            assertEquals(
                listOf(
                    DeviceDecoders(probed, displaySupportsDolbyVision = true),
                    DeviceDecoders(probed, displaySupportsDolbyVision = false),
                    DeviceDecoders(probed, displaySupportsDolbyVision = false),
                ),
                recorded.map { it.decoders },
            )
        }

    @Test
    fun `mpv and finished downloads do not probe device codecs`() = runOnIo {
        var calls = 0
        val codecs =
            object : DeviceCodecs {
                override fun probedCodecsSnapshot(): ProbedCodecs {
                    calls++
                    return ProbedCodecs.EMPTY
                }

                override fun displaySupportsDolbyVision(): Boolean {
                    calls++
                    return false
                }
            }
        val repo =
            stores.repository(
                server,
                currentServer = { current },
                deviceCodecs = codecs,
                io = io,
                clock = { NOW },
            )

        repo.getPlaybackSources(
            movie.id,
            PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, directPlayDolbyVision = true),
        )
        val local = movie.sources.first().copy(type = ItemSourceType.LOCAL, path = "/movie.mkv")
        stores.sources.put(serverId, movie.id, local)
        repo.getPlaybackSources(
            movie.id,
            PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, directPlayDolbyVision = true),
        )

        assertEquals(0, calls)
    }

    @Test
    fun `offline seasons, episodes and downloads are the current server's stored ones`() = runOnIo {
        stores.items.put(serverId, ContractLibrary.series, ContractLibrary.season1, episode)
        stores.items.put(otherServer, movie)
        away()

        assertEquals(
            listOf(ContractLibrary.season1.id),
            repository.getSeasons(ContractLibrary.series.id, offline = true).map { it.id },
        )
        assertEquals(
            listOf(episode.id),
            repository
                .getEpisodes(ContractLibrary.series.id, ContractLibrary.season1.id, offline = true)
                .map { it.id },
        )
        assertEquals(listOf(ContractLibrary.series.id), repository.getDownloads().map { it.id })
    }

    @Test
    fun `a favourite of a download is written, marked and unmarked once the server has it`() =
        runOnIo {
            stores.userData.put(userId, movie.id)

            repository.markAsFavorite(movie.id)

            val row = stores.userData.row(userId, movie.id)!!
            assertTrue(row.state.favorite)
            assertFalse(row.toBeSynced, "the server has it")
            assertEquals(0, syncRequests)
        }

    @Test
    fun `a favourite made while the server is away stays marked and asks for a sync`() = runOnIo {
        stores.userData.put(userId, movie.id)
        away()

        repository.markAsFavorite(movie.id)

        val row = stores.userData.row(userId, movie.id)!!
        assertTrue(row.state.favorite)
        assertTrue(row.toBeSynced)
        assertEquals(1, syncRequests)
    }

    @Test
    fun `a mark of an item without a stored row is the server call alone`() = runOnIo {
        repository.markAsPlayed(movie.id)

        assertTrue("setPlayed" in server.calls)
        assertNull(stores.userData.row(userId, movie.id))
    }

    @Test
    fun `an unplayed mark that reached the server clears the last played date`() = runOnIo {
        stores.userData.put(userId, movie.id, PlayState(true, false, 0L, lastPlayedMillis = 1L))

        repository.markAsUnplayed(movie.id)

        val row = stores.userData.row(userId, movie.id)!!
        assertFalse(row.state.played)
        assertNull(row.state.lastPlayedMillis)
        assertFalse(row.toBeSynced)
    }

    /** #1104: the play state is dated by the repository's clock, not the system's. */
    @Test
    fun `a progress report dates the stored play state by the repository's clock`() = runOnIo {
        stores.userData.put(userId, movie.id)

        repository.postPlaybackProgress(movie.id, 1_000L, isPaused = false, transcoded = false)

        assertEquals(NOW, stores.userData.row(userId, movie.id)!!.state.lastPlayedMillis)
    }

    @Test
    fun `a track choice is saved only for the matching authenticated owner`() = runOnIo {
        val other = "00000000-0000-0000-0000-000000000002".toUserId()
        val audio = SeriesTrackPreference(userId, ContractLibrary.series.id, 1, false, "jpn", "Japanese", 0)
        repository.saveSeriesTrackPreference(audio)
        assertFailsWith<IllegalStateException> {
            repository.saveSeriesTrackPreference(audio.copy(userId = other, language = "eng"))
        }
        assertEquals(listOf(audio), repository.getSeriesTrackPreferences(audio.seriesId))
        assertTrue(stores.trackPreferences.trackPreferences(other, audio.seriesId).isEmpty())
    }

    @Test
    fun `a track choice queued before IO cannot be saved into a different account`() = runOnIo {
        val other = "00000000-0000-0000-0000-000000000002".toUserId()
        val audio = SeriesTrackPreference(userId, ContractLibrary.series.id, 1, false, "jpn", "Japanese", 0)
        val result = async(StandardTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            runCatching { repository.saveSeriesTrackPreference(audio) }
        }
        assertFalse(result.isCompleted)
        server.session.userId = other
        assertTrue(result.await().exceptionOrNull() is IllegalStateException)
        assertTrue(stores.trackPreferences.trackPreferences(userId, audio.seriesId).isEmpty())
        assertTrue(stores.trackPreferences.trackPreferences(other, audio.seriesId).isEmpty())
    }

    @Test
    fun `a track choice read queued before IO cannot return a different account's rows`() = runOnIo {
        val other = "00000000-0000-0000-0000-000000000002".toUserId()
        val row = SeriesTrackPreference(other, ContractLibrary.series.id, 3, false, "tur", null, 0)
        stores.trackPreferences.saveTrackPreference(row)
        val result = async(StandardTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            repository.getSeriesTrackPreferences(row.seriesId)
        }
        assertFalse(result.isCompleted)
        server.session.userId = other
        assertTrue(result.await().isEmpty())
        assertEquals(listOf(row), repository.getSeriesTrackPreferences(row.seriesId))
    }

    @Test
    fun `stored segments and trickplay sheets are used before the server`() = runOnIo {
        val segments = listOf(Segment(SegmentType.INTRO, 0L, 30_000L))
        stores.segments.segments[episode.id] = segments
        stores.files.sheets[Triple(episode.id, null, 0)] = byteArrayOf(1, 2)

        assertEquals(segments, repository.getSegments(episode.id))
        assertContentEquals(byteArrayOf(1, 2), repository.getTrickplayData(episode.id, 320, 0))
        assertFalse("segments" in server.calls || "trickplayTile" in server.calls)
    }

    @Test
    fun `the current user's image tag goes to the stored user`() = runOnIo {
        repository.refreshCurrentUserImage()

        assertTrue(userId in stores.userImageTags)
    }

    @Test
    fun `a failed theme song, segments or trickplay request gives nothing`() = runOnIo {
        away()

        assertNull(repository.getThemeSongUrl(episode.id))
        assertTrue(repository.getServerSegments(episode.id).isEmpty())
        assertNull(repository.getTrickplayData(episode.id, 320, 0))
    }

    @Test
    fun `a cancelled theme song, segments or trickplay request stays cancelled`() = runOnIo {
        server.stall()

        assertFailsWith<CancellationException> {
            withTimeout(100) { repository.getThemeSongUrl(episode.id) }
        }
        assertFailsWith<CancellationException> {
            withTimeout(100) { repository.getServerSegments(episode.id) }
        }
        assertFailsWith<CancellationException> {
            withTimeout(100) { repository.getTrickplayData(episode.id, 320, 0) }
        }
    }

    /**
     * CE (#821): a cancellation the server's call raises while the caller is still active comes
     * through as it is. A timeout alone could not show it: `withTimeout` throws whatever the block
     * returns once it has timed out.
     */
    @Test
    fun `a cancellation the server raises is not swallowed`() = runOnIo {
        val throwing: (Method) -> Nothing = { throw CancellationException(it.kotlinName) }
        val cancelling =
            object : MediaServer by server {
                override val itemExtras: ItemExtrasPort = fakeRole { _, method, _ ->
                    throwing(method)
                }
                override val playback: PlaybackPort = fakeRole { _, method, _ -> throwing(method) }
            }
        val repository = FakeRepositoryStores().repository(cancelling, io = io, clock = { NOW })

        // The coroutines' stack trace recovery may hand a copy: the message says which call.
        suspend fun cancelledBy(call: String, block: suspend () -> Any?) {
            val error = assertFailsWith<CancellationException> { block() }
            assertEquals(call, error.message)
        }
        cancelledBy("themeSongUrl") { repository.getThemeSongUrl(episode.id) }
        cancelledBy("segments") { repository.getServerSegments(episode.id) }
        cancelledBy("trickplayTile") { repository.getTrickplayData(episode.id, 320, 0) }
    }

    private companion object {
        val TARGET = PlaybackTarget.Download(false)

        /** The fixed time of the repository's clock, far from the system's. */
        const val NOW = 1_234_567_000L
    }
}

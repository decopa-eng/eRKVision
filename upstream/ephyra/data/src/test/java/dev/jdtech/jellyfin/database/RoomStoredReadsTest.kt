package dev.jdtech.jellyfin.database

import android.app.Application
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.jdtech.jellyfin.application.catalog.port.StoredLibraryNames
import dev.jdtech.jellyfin.application.catalog.service.StoredLibraries
import dev.jdtech.jellyfin.domain.catalog.model.CollectionType
import dev.jdtech.jellyfin.domain.catalog.model.ItemFilter
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.MediaStream
import dev.jdtech.jellyfin.domain.catalog.model.MediaStreamType
import dev.jdtech.jellyfin.domain.catalog.model.Movie
import dev.jdtech.jellyfin.domain.catalog.model.Segment
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType
import dev.jdtech.jellyfin.domain.catalog.model.SortBy
import dev.jdtech.jellyfin.domain.catalog.model.SortOrder
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.downloads.rule.EarlierVersion
import dev.jdtech.jellyfin.domain.playback.model.SeriesTrackPreference
import dev.jdtech.jellyfin.testing.ContractLibrary
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

/**
 * #966: the read roles of the stored fallback
 * ([dev.jdtech.jellyfin.application.catalog.port.StoredItems],
 * [dev.jdtech.jellyfin.application.catalog.port.StoredItemSources],
 * [dev.jdtech.jellyfin.application.catalog.port.StoredItemLists]), the user data writes and the
 * segment read of [RoomDownloadStore], and the track preferences of [RoomServerStore], over a real
 * Room database. What is written through the download's own roles comes back through the reads, of
 * its own server only (#718), and only a finished download counts as one (#454).
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class RoomStoredReadsTest {
    private val room =
        Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(),
                ServerDatabase::class.java,
            )
            .setDriver(AndroidSQLiteDriver())
            .build()
    private val store = RoomDownloadStore(room.getServerDatabaseDao())
    private val servers = RoomServerStore(room.getServerDatabaseDao(), testJellyfinTokenCipher())

    @AfterEach fun close() = room.close()

    private val serverId = "server-1".toServerId()
    private val otherServer = "server-2".toServerId()
    private val userId = ContractLibrary.userId

    private val movie = ContractLibrary.movieWithResume
    private val favorite = ContractLibrary.favoriteMovie
    private val episode = ContractLibrary.season1Episodes[0]
    private val secondEpisode = ContractLibrary.season1Episodes[1]

    /** [item] stored for [server] with its user data and a local source at [path]. */
    private suspend fun storeMovie(item: Movie, path: String = "/movies/${item.id.value}.mkv") {
        store.insertMovie(item, serverId)
        store.storeUserDataOfDownload(userId, item)
        store.insertSource(item.id, item.sources.first(), path, 1L, null, false)
    }

    private suspend fun storeEpisodes() {
        for (e in listOf(episode, secondEpisode)) {
            store.insertEpisode(e, ContractLibrary.series, ContractLibrary.season1, serverId)
            store.storeUserDataOfDownload(userId, e)
            store.insertSource(e.id, e.sources.first(), "/shows/${e.id.value}.mkv", 2L, null, false)
        }
    }

    @Test
    fun `a source keeps what it was meant to be like`() = runBlocking {
        store.insertMovie(movie, serverId)
        val like = EarlierVersion("1080p", 1080, 8_000_000)
        store.insertSource(movie.id, movie.sources.first(), "/m.mkv", 1L, null, false, like)
        store.insertMovie(favorite, serverId)
        store.insertSource(favorite.id, favorite.sources.first(), "/f.mkv", 2L, null, false)

        assertEquals(like, store.sourcesOfServer(movie.id, serverId).single().like)
        assertEquals(null, store.sourcesOfServer(favorite.id, serverId).single().like)
    }

    @Test
    fun `a stored item is read for its own server only, with the user's data`() = runBlocking {
        storeMovie(movie)
        storeEpisodes()

        val stored = assertNotNull(store.movieOfServer(movie.id, serverId)).load(userId)
        assertEquals(movie.name, stored.name)
        assertEquals(movie.playbackPositionTicks, stored.playbackPositionTicks)
        assertTrue(stored.sources.isNotEmpty(), "with its local source")
        assertNull(store.movieOfServer(movie.id, otherServer))
        assertNotNull(store.episodeOfServer(episode.id, serverId))
        assertNull(store.episodeOfServer(episode.id, otherServer))
        assertEquals(
            ContractLibrary.series.name,
            assertNotNull(store.showOfServer(ContractLibrary.series.id, serverId))
                .load(userId)
                .name,
        )
        assertNotNull(store.seasonOfServer(ContractLibrary.season1.id, serverId))
        assertNull(store.showOfServer(ContractLibrary.series.id, otherServer))
        assertEquals(movie.runtimeTicks, store.runtimeTicks(movie.id))
    }

    @Test
    fun `a show's stored seasons and episodes are read in order and mapped when loaded`() =
        runBlocking {
            storeEpisodes()

            val seasons = store.seasonsOfShow(ContractLibrary.series.id, serverId)
            assertEquals(listOf(ContractLibrary.season1.id), seasons.load(userId).map { it.id })
            val ofSeason = store.episodesOfSeason(ContractLibrary.season1.id, serverId)
            assertEquals(listOf(episode.id, secondEpisode.id), ofSeason.load(userId).map { it.id })
            val ofSeries = store.episodesOfSeries(ContractLibrary.series.id, serverId)
            assertEquals(2, ofSeries.size)
            assertEquals(listOf(secondEpisode.id), ofSeries.slice(1, 5).load(userId).map { it.id })
            assertEquals(0, store.episodesOfSeries(ContractLibrary.series.id, otherServer).size)
            assertEquals(
                listOf(ContractLibrary.series.id),
                store.showsOfServer(serverId).load(userId).map { it.id },
            )
        }

    @Test
    fun `a download keeps the original language, or the one of the audio marked original`() =
        runBlocking {
            store.insertMovie(movie.copy(originalLanguage = "en"), serverId)
            val marked =
                favorite.copy(
                    originalLanguage = null,
                    sources =
                        favorite.sources.map { source ->
                            source.copy(
                                mediaStreams =
                                    source.mediaStreams +
                                        audio("eng") +
                                        audio("jpn", original = true),
                            )
                        },
                )
            store.insertMovie(marked, serverId)

            assertEquals(
                "en",
                store.movieOfServer(movie.id, serverId)?.load(userId)?.originalLanguage,
            )
            assertEquals(
                "jpn",
                store.movieOfServer(favorite.id, serverId)?.load(userId)?.originalLanguage,
            )
        }

    @Test
    fun `a show stored before it had a language gets it with a later download`() = runBlocking {
        val show = ContractLibrary.series
        store.insertEpisode(
            episode,
            show.copy(originalLanguage = null),
            ContractLibrary.season1,
            serverId,
        )
        store.insertEpisode(
            secondEpisode,
            show.copy(originalLanguage = "ja"),
            ContractLibrary.season1,
            serverId,
        )

        assertEquals("ja", store.showOfServer(show.id, serverId)?.load(userId)?.originalLanguage)
    }

    private fun audio(language: String, original: Boolean = false) =
        MediaStream(
            title = "",
            displayTitle = null,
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
            isOriginal = original,
        )

    @Test
    fun `only a finished download is a completed source`() = runBlocking {
        assertFalse(store.hasSources())
        storeMovie(movie)
        storeMovie(favorite, path = "/movies/partial.mkv.download")

        assertTrue(store.hasSources())
        assertTrue(store.observeHasSources().first())
        assertEquals(1, store.completedSourcesOfServer(movie.id, serverId).size)
        assertTrue(store.completedSourcesOfServer(favorite.id, serverId).isEmpty())
        assertTrue(store.completedSourcesOfServer(movie.id, otherServer).isEmpty())
        val local = store.localSourcesOfServer(listOf(movie.id, favorite.id), serverId)
        assertEquals(setOf(movie.id, favorite.id), local.keys)
        assertTrue(store.localSourcesOfServer(listOf(movie.id), otherServer).isEmpty())
        assertEquals(
            listOf(movie.id),
            store.moviesOfServer(serverId).load(userId).map { it.id }.filter { it == movie.id },
        )
    }

    @Test
    fun `the stored lists hold the finished downloads of the server`() = runBlocking {
        storeMovie(movie)
        storeMovie(favorite)
        storeEpisodes()

        assertTrue(store.hasDownloads(serverId))
        assertFalse(store.hasDownloads(otherServer))
        assertEquals(
            listOf(favorite.id),
            store.favorites(serverId, userId).load(userId).map { it.id },
        )
        assertEquals(0, store.favorites(otherServer, userId).size)
        assertEquals(
            listOf(movie.id),
            store.search(serverId, "long", listOf(ItemKind.MOVIE), 10).load(userId).map { it.id },
        )
        val libraries = store.libraries(serverId, StoredLibraryNames.ENGLISH) { _, _ -> false }
        assertEquals(listOf(StoredLibraries.MOVIES, StoredLibraries.SHOWS), libraries.map { it.id })
        val movies =
            store.libraryContents(
                serverId,
                userId,
                StoredLibraries.MOVIES,
                SortBy.NAME,
                SortOrder.ASCENDING,
                emptySet(),
            )
        assertEquals(listOf(movie.id, favorite.id), movies.load(userId).map { it.id })
        assertEquals(
            2,
            store.libraryCount(serverId, userId, StoredLibraries.MOVIES, emptySet(), null),
        )
        assertEquals(
            1,
            store.libraryCount(serverId, userId, StoredLibraries.MOVIES, emptySet(), "M"),
        )
    }

    /**
     * CE (#1076): a music video and a home video are stored with their kind: each kind is a stored
     * library of its own, its contents are only that kind, and search finds them by kind. A row
     * stored as a movie takes the kind the server reports.
     */
    @Test
    fun `each kind of movie is a stored library of its own`() = runBlocking {
        val clip =
            movie.copy(
                id = "00000000-0000-0000-0000-00000000c11a".toItemId(),
                name = "Long Clip",
                sources =
                    movie.sources.map {
                        it.copy(id = "00000000000000000000000000c11a00".toMediaSourceId())
                    },
                kind = ItemKind.MUSIC_VIDEO,
            )
        val home =
            movie.copy(
                id = "00000000-0000-0000-0000-00000000c11b".toItemId(),
                name = "Long Beach",
                sources =
                    movie.sources.map {
                        it.copy(id = "00000000000000000000000000c11b00".toMediaSourceId())
                    },
                kind = ItemKind.VIDEO,
            )
        storeMovie(movie)
        storeMovie(clip)
        storeMovie(home)

        val libraries = store.libraries(serverId, StoredLibraryNames.ENGLISH) { _, _ -> false }
        assertEquals(
            listOf(
                StoredLibraries.MOVIES,
                StoredLibraries.MUSIC_VIDEOS,
                StoredLibraries.HOME_VIDEOS,
            ),
            libraries.map { it.id },
        )
        assertEquals(
            listOf(CollectionType.Movies, CollectionType.MusicVideos, CollectionType.HomeVideos),
            libraries.map { it.type },
        )
        fun contents(library: ItemId) = runBlocking {
            store
                .libraryContents(
                    serverId,
                    userId,
                    library,
                    SortBy.NAME,
                    SortOrder.ASCENDING,
                    emptySet(),
                )
                .load(userId)
                .map { it.id }
        }
        assertEquals(listOf(movie.id), contents(StoredLibraries.MOVIES))
        assertEquals(listOf(clip.id), contents(StoredLibraries.MUSIC_VIDEOS))
        assertEquals(listOf(home.id), contents(StoredLibraries.HOME_VIDEOS))
        assertEquals(
            ItemKind.MUSIC_VIDEO,
            (store.movieOfServer(clip.id, serverId)!!.load(userId)).kind,
        )

        assertEquals(
            listOf(clip.id),
            store.search(serverId, "long", listOf(ItemKind.MUSIC_VIDEO), 10).load(userId).map {
                it.id
            },
        )
        assertEquals(
            setOf(movie.id, clip.id, home.id),
            store.search(serverId, "long", null, 10).load(userId).map { it.id }.toSet(),
        )

        store.correctMovieKind(movie.id, otherServer, ItemKind.MUSIC_VIDEO)
        assertEquals(listOf(movie.id), contents(StoredLibraries.MOVIES), "another server's word")
        store.correctMovieKind(movie.id, serverId, ItemKind.VIDEO)
        assertEquals(setOf(movie.id, home.id), contents(StoredLibraries.HOME_VIDEOS).toSet())
        assertTrue(contents(StoredLibraries.MOVIES).isEmpty())
    }

    @Test
    fun `a user data write is marked, and the mark comes off only while the row holds it`() =
        runBlocking {
            storeMovie(movie)

            val marked = store.writeAndMarkToBeSynced(userId, movie.id) { it.copy(favorite = true) }
            assertTrue(marked.marked)
            val written = assertNotNull(marked.written)
            assertTrue(written.favorite)
            assertTrue(store.hasUserDataToBeSynced(userId, movie.id))

            store.updatePlayState(userId, movie.id) { it.copy(positionTicks = 1L) }
            store.clearToBeSynced(userId, movie.id, written)
            assertTrue(store.hasUserDataToBeSynced(userId, movie.id), "a later change keeps it")

            store.clearToBeSynced(userId, movie.id, written.copy(positionTicks = 1L))
            assertFalse(store.hasUserDataToBeSynced(userId, movie.id))
            assertTrue(store.markToBeSynced(userId, movie.id))

            val notStored = store.writeAndMarkToBeSynced(userId, favorite.id) { it }
            assertFalse(notStored.marked)
            assertNull(notStored.written)
            assertFalse(store.markToBeSynced(userId, favorite.id))
        }

    @Test
    fun `stored segments and track preferences come back as written`() = runBlocking {
        val segments = listOf(Segment(SegmentType.INTRO, 0L, 30_000L))
        store.replaceSegments(episode.id, segments)
        assertEquals(segments, store.segments(episode.id))
        assertTrue(store.segments(movie.id).isEmpty())

        val preference =
            SeriesTrackPreference(
                userId = userId,
                seriesId = ContractLibrary.series.id,
                trackType = 1,
                disabled = false,
                language = "nld",
                title = "Dutch",
                positionInLanguage = 1,
            )
        servers.saveTrackPreference(preference)
        servers.saveTrackPreference(preference.copy(title = "Nederlands"))
        assertEquals(
            listOf(preference.copy(title = "Nederlands")),
            servers.trackPreferences(userId, ContractLibrary.series.id),
        )
    }

    /**
     * The review of #1010: each read asked for another server gives nothing, with the same read for
     * the storing server as the control; and the reads of a user's data answer per user.
     */
    @Test
    fun `every stored read of another server gives nothing`() = runBlocking {
        storeMovie(movie)
        storeMovie(favorite)
        storeEpisodes()
        val series = ContractLibrary.series.id
        val season = ContractLibrary.season1.id
        val movies = StoredLibraries.MOVIES

        for ((server, expected) in listOf(serverId to true, otherServer to false)) {
            val what = "for ${server.value}"
            assertEquals(expected, store.seasonOfServer(season, server) != null, what)
            assertEquals(expected, store.seasonsOfShow(series, server).size > 0, what)
            assertEquals(expected, store.episodesOfSeason(season, server).size > 0, what)
            assertEquals(expected, store.moviesOfServer(server).size > 0, what)
            assertEquals(expected, store.showsOfServer(server).size > 0, what)
            assertEquals(expected, store.search(server, "movie", null, 10).size > 0, what)
            assertEquals(
                expected,
                store.libraries(server, StoredLibraryNames.ENGLISH) { _, _ -> false }.isNotEmpty(),
                what,
            )
            assertEquals(
                expected,
                store
                    .libraryContents(
                        server,
                        userId,
                        movies,
                        SortBy.NAME,
                        SortOrder.ASCENDING,
                        setOf(),
                    )
                    .size > 0,
                what,
            )
            assertEquals(
                expected,
                store.libraryCount(server, userId, movies, emptySet(), null) > 0,
                what,
            )
        }
    }

    @Test
    fun `the favourites, the unplayed filter and the loaded user data are per user`() =
        runBlocking {
            storeMovie(movie)
            storeMovie(favorite)
            val other = "00000000-0000-0000-0000-0000000000b2".toUserId()
            store.updatePlayState(userId, movie.id) { it.copy(played = true) }
            val unplayed = setOf(ItemFilter.IS_UNPLAYED)
            val movies = StoredLibraries.MOVIES

            assertEquals(1, store.favorites(serverId, userId).size)
            assertEquals(0, store.favorites(serverId, other).size)
            assertEquals(
                listOf(favorite.id),
                store
                    .libraryContents(
                        serverId,
                        userId,
                        movies,
                        SortBy.NAME,
                        SortOrder.ASCENDING,
                        unplayed,
                    )
                    .load(userId)
                    .map { it.id },
            )
            assertEquals(
                2,
                store
                    .libraryContents(
                        serverId,
                        other,
                        movies,
                        SortBy.NAME,
                        SortOrder.ASCENDING,
                        unplayed,
                    )
                    .size,
            )
            assertEquals(1, store.libraryCount(serverId, userId, movies, unplayed, null))
            assertEquals(2, store.libraryCount(serverId, other, movies, unplayed, null))
            val row = assertNotNull(store.movieOfServer(favorite.id, serverId))
            assertTrue(row.load(userId).favorite)
            assertFalse(row.load(other).favorite)
        }

    @Test
    fun `allSourcesOfServer returns sources for the storing server only`() = runBlocking {
        storeMovie(movie)
        storeMovie(favorite, path = "/movies/partial.mkv.download")

        assertEquals(1, store.allSourcesOfServer(movie.id, serverId).size)
        assertEquals(1, store.allSourcesOfServer(favorite.id, serverId).size)
        assertTrue(store.allSourcesOfServer(movie.id, otherServer).isEmpty())
        assertTrue(store.allSourcesOfServer(favorite.id, otherServer).isEmpty())
    }
}

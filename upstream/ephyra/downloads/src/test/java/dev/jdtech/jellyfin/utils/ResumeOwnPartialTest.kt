package dev.jdtech.jellyfin.utils

import android.app.Application
import android.content.Context
import android.os.Environment
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.downloads.port.DownloadStart
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.server.port.CurrentAccount
import dev.jdtech.jellyfin.database.RoomDownloadStore
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.MediaStream
import dev.jdtech.jellyfin.domain.catalog.model.MediaStreamType
import dev.jdtech.jellyfin.domain.catalog.model.Movie
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.model.MediaStreamId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.downloads.model.DownloadFailure
import dev.jdtech.jellyfin.models.ItemSourceEntity
import dev.jdtech.jellyfin.models.MediaStreamEntity
import dev.jdtech.jellyfin.models.MovieEntity
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.TestCurrentServerId
import dev.jdtech.jellyfin.testing.TestDownloadSettings
import dev.jdtech.jellyfin.testing.kotlinName
import dev.jdtech.jellyfin.utils.download.MediaDownloadEngine
import java.io.File
import java.nio.file.Files
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension
import org.robolectric.shadows.ShadowEnvironment

/**
 * #1109: a restore can bring back two partial rows of one item, each with its own download id. A
 * start that names its download resumes that partial; one that names none resumes the item's first.
 * The subtitle retry of an entry looks at its own partial's subtitles (#1118).
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class ResumeOwnPartialTest {
    private val movieId = "00000000-0000-0000-0000-000000000040".toItemId()
    private val userId = "00000000-0000-0000-0000-0000000000a1".toUserId()
    private val serverId = "server-a".toServerId()
    private val firstSource = "source-1".toMediaSourceId()
    private val secondSource = "source-2".toMediaSourceId()

    private val context: Context = RuntimeEnvironment.getApplication()
    private val room =
        Room.inMemoryDatabaseBuilder(context, ServerDatabase::class.java)
            .setDriver(AndroidSQLiteDriver())
            .build()
    private val database: ServerDatabaseDao = room.getServerDatabaseDao()
    private val dir = run {
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        val external = context.getExternalFilesDirs(null).first()
        ShadowEnvironment.setExternalStorageState(external, Environment.MEDIA_MOUNTED)
        File(external, "downloads/resume-own-partial").apply { mkdirs() }
    }

    private val engine =
        MediaDownloadEngine(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Unavailable")
                        .body("".toResponseBody())
                        .build()
                }
                .build(),
            Online,
        )

    /** The versions the server has of the movie. */
    private var offered = listOf(firstSource, secondSource)
    private var cancelResolution = false

    private val downloader: DownloaderImpl by lazy {
        val repository =
            FakeRoles(ItemCatalog::class, PlaybackMedia::class, CurrentAccount::class) {
                _,
                method,
                _ ->
                when (method.kotlinName) {
                    // As the repository answers: the server's versions, then the downloads on
                    // the device, the partial among them.
                    "getMediaSources" -> {
                        if (cancelResolution) throw CancellationException("synthetic sidecar resolution cancellation")
                        offered.map { serverSource(it) } +
                            runBlocking { database.getSources(movieId) }
                                .map {
                                    serverSource(it.id)
                                        .copy(type = ItemSourceType.LOCAL, path = it.path)
                                }
                    }
                    "getUserId" -> userId
                    else -> throw IllegalStateException(method.kotlinName)
                }
            }
        val store = RoomDownloadStore(database)
        DownloaderImpl(
            context,
            store,
            store,
            store,
            store,
            store,
            store,
            store,
            Provider { repository.role() },
            Provider { repository.role() },
            Provider { repository.role() },
            TestDownloadSettings(),
            TestCurrentServerId(serverId),
            Provider { error("No WorkManager in this test") },
            engine,
        )
    }

    @AfterEach
    fun close() {
        room.close()
        dir.deleteRecursively()
    }

    private fun serverSource(id: MediaSourceId) =
        ItemSource(
            id = id,
            name = id.asString(),
            type = ItemSourceType.REMOTE,
            path = "http://server.invalid/Videos/${id.asString()}/stream",
            size = 100L,
            mediaStreams =
                listOf(
                    MediaStream(
                        title = "Deutsch",
                        displayTitle = null,
                        language = "deu",
                        type = MediaStreamType.SUBTITLE,
                        codec = "subrip",
                        profile = null,
                        isExternal = true,
                        path =
                            "http://server.invalid/Videos/${id.asString()}/Subtitles/3/Stream.srt",
                        channelLayout = null,
                        videoRangeType = null,
                        height = null,
                        width = null,
                        videoDoViTitle = null,
                    ),
                ),
        )

    /**
     * A movie of [serverId] with a partial download for each of its two sources, in a file of each
     * own unless [sharedFile]. With [only], just the first of them.
     */
    private suspend fun storeTwoPartials(
        sharedFile: Boolean = false,
        only: Boolean = false,
        cap: Int? = null,
        firstPath: File? = null,
    ) {
        database.insertMovie(
            MovieEntity(
                id = movieId,
                serverId = serverId,
                name = "Movie",
                originalTitle = null,
                overview = "",
                runtimeTicks = 0L,
                premiereDate = null,
                communityRating = null,
                officialRating = null,
                status = "",
                productionYear = null,
                endDate = null,
                chapters = null,
            ),
        )
        // Removing a download also removes the folder it leaves empty.
        dir.mkdirs()
        val partials = listOf(firstSource to FIRST_ID, secondSource to SECOND_ID)
        for ((source, downloadId) in partials.take(if (only) 1 else 2)) {
            database.insertSource(
                ItemSourceEntity(
                    id = source,
                    itemId = movieId,
                    name = source.asString(),
                    type = ItemSourceType.LOCAL,
                    path =
                        (firstPath?.takeIf { source == firstSource }
                            ?: File(dir, "${if (sharedFile) "movie" else source.asString()}.mkv.download")
                                .apply { writeText("part") })
                            .absolutePath,
                    downloadId = downloadId,
                    downloadMaxBitrate = cap,
                ),
            )
        }
    }

    @Test
    fun `two restored partials of one item each resume their own download`(): Unit = runBlocking {
        storeTwoPartials()
        val restored = downloader.getActiveDownloads()
        assertEquals(setOf(FIRST_ID, SECOND_ID), restored.map { it.downloadId }.toSet())

        // What the queue does for each restored entry.
        val started = restored.map { active ->
            val start =
                downloader.downloadItem(
                    active.item,
                    maxBitrate = active.maxBitrate,
                    resumeDownloadId = active.downloadId,
                )
            assertIs<DownloadStart.Started>(start).downloadId
        }

        assertEquals(setOf(FIRST_ID, SECOND_ID), started.toSet())
    }

    @Test
    fun `a start that names no partial, or one that is gone, resumes the item's first`(): Unit =
        runBlocking {
            storeTwoPartials()
            val item = downloader.getActiveDownloads().first().item

            for (named in listOf(null, 999L)) {
                val start = downloader.downloadItem(item, resumeDownloadId = named)
                assertEquals(FIRST_ID, assertIs<DownloadStart.Started>(start).downloadId)
            }
        }

    /** The movie with one partial download, of [firstSource] without a cap. */
    private suspend fun onePartial(): Item {
        storeTwoPartials(only = true)
        return downloader.getActiveDownloads().single().item
    }

    private suspend fun partialIds() =
        database.getSources(movieId).filter { it.path.endsWith(".download") }.map { it.id }

    @Test
    fun `a request for the partial's own version and cap resumes it`(): Unit = runBlocking {
        val item = onePartial()

        val start = downloader.downloadItem(item, sourceId = firstSource)

        assertEquals(FIRST_ID, assertIs<DownloadStart.Started>(start).downloadId)
        assertEquals(listOf(firstSource), partialIds())
    }

    @Test
    fun `a request for another version, or another cap, does not go on with the partial`(): Unit =
        runBlocking {
            // #1304: the retry of a failed download asks again, and may ask for something else.
            for (request in
                listOf<suspend (Item) -> DownloadStart>(
                    { downloader.downloadItem(it, sourceId = secondSource) },
                    { downloader.downloadItem(it, maxBitrate = 4_000_000) },
                )) {
                val item = onePartial()
                val file = File(database.getSources(movieId).single().path)

                val start = request(item)

                // The fixture refuses fresh server segment resolution; the old partial
                // must still be removed from the mounted app-owned download directory.
                assertNotEquals(FIRST_ID, (start as? DownloadStart.Started)?.downloadId)
                assertEquals(emptyList(), partialIds())
                assertFalse(file.exists(), "the partial file is removed")
            }
        }

    @Test
    fun `a start that names the partial's own download resumes it, whatever cap it carries`():
        Unit = runBlocking {
        // A download re-attached from an item page has no cap on its entry: that is a
        // recovery, not a request for another quality.
        storeTwoPartials(only = true, cap = 4_000_000)
        val item = downloader.getActiveDownloads().single().item

        val start = downloader.downloadItem(item, maxBitrate = null, resumeDownloadId = FIRST_ID)

        assertEquals(FIRST_ID, assertIs<DownloadStart.Started>(start).downloadId)
        assertEquals(listOf(firstSource), partialIds())
    }

    @Test
    fun `a resume whose version the server no longer has fails as gone, and the partial goes`():
        Unit = runBlocking {
        val item = onePartial()
        offered = listOf(secondSource)

        val start = downloader.downloadItem(item, resumeDownloadId = FIRST_ID)

        // It does not go on with another version's bytes behind this one's (#1304).
        assertEquals(DownloadFailure.VersionGone, assertIs<DownloadStart.Failed>(start).reason)
        assertEquals(emptyList(), partialIds())
    }

    @Test
    fun `a resume of an item the server has no version of keeps the partial`(): Unit = runBlocking {
        val item = onePartial()
        offered = emptyList()

        val start = downloader.downloadItem(item, resumeDownloadId = FIRST_ID)

        assertEquals(DownloadFailure.NoSources, assertIs<DownloadStart.Failed>(start).reason)
        assertEquals(listOf(firstSource), partialIds())
    }

    @Test
    fun `two partial rows that share one file both resume the first`(): Unit = runBlocking {
        // The download path has no source id: two rows the app wrote for one item share a file,
        // and two transfers into it would overwrite each other.
        storeTwoPartials(sharedFile = true)
        val item = downloader.getActiveDownloads().first().item

        for (named in listOf(FIRST_ID, SECOND_ID)) {
            val start = downloader.downloadItem(item, resumeDownloadId = named)
            assertEquals(FIRST_ID, assertIs<DownloadStart.Started>(start).downloadId)
        }
    }

    @Test
    fun `cancelling one restored version removes only its exclusive files and rows`(): Unit = runBlocking {
        storeSubtitlePartials()
        val item = downloader.getActiveDownloads().first().item
        val before = database.getSources(movieId).associateBy { it.id }
        val first = File(before.getValue(firstSource).path)
        val second = File(before.getValue(secondSource).path)
        val firstSubtitle = database.getMediaStreamsBySourceId(firstSource).single()
        val secondSubtitle = database.getMediaStreamsBySourceId(secondSource).single()
        File(firstSubtitle.path).writeText("first subtitle")
        File(secondSubtitle.path).writeText("second subtitle")
        val cover = File(context.filesDir, "images/$movieId/primary").apply {
            parentFile!!.mkdirs()
            writeText("cover")
        }

        downloader.cancelDownload(item, FIRST_ID)

        assertNotNull(database.getMovieOrNull(movieId))
        assertEquals(listOf(secondSource), partialIds())
        assertFalse(first.exists())
        assertFalse(File(firstSubtitle.path).exists())
        assertEquals(emptyList(), database.getMediaStreamsBySourceId(firstSource))
        assertEquals("part", second.readText())
        assertEquals("second subtitle", File(secondSubtitle.path).readText())
        assertEquals(listOf(secondSubtitle), database.getMediaStreamsBySourceId(secondSource))
        assertEquals("cover", cover.readText())
        assertEquals(SECOND_ID, downloader.getActiveDownloads().single().downloadId)

        downloader.cancelDownload(item, SECOND_ID)
        assertNull(database.getMovieOrNull(movieId))
        assertFalse(second.exists())
        assertFalse(cover.exists())
    }

    @Test
    fun `cancelling a restored alias keeps the video and subtitle still referenced by its sibling`(): Unit = runBlocking {
        storeSubtitlePartials()
        storeTwoPartials(sharedFile = true)
        val item = downloader.getActiveDownloads().first().item
        val shared = File(database.getSources(movieId).first().path)
        val first = database.getMediaStreamsBySourceId(firstSource).single()
        val second = database.getMediaStreamsBySourceId(secondSource).single()
        val subtitle = File(second.path).apply { writeText("shared subtitle") }
        database.insertMediaStream(first.copy(path = second.path))

        downloader.cancelDownload(item, FIRST_ID)

        assertNotNull(database.getMovieOrNull(movieId))
        assertEquals(listOf(secondSource), partialIds())
        assertEquals("part", shared.readText())
        assertEquals("shared subtitle", subtitle.readText())
        assertEquals(listOf(second), database.getMediaStreamsBySourceId(secondSource))
        assertEquals(emptyList(), database.getMediaStreamsBySourceId(firstSource))
        val start = downloader.downloadItem(item, resumeDownloadId = SECOND_ID)
        assertEquals(SECOND_ID, assertIs<DownloadStart.Started>(start).downloadId)
    }

    @Test
    fun `mismatched item cannot cancel an existing transfer`(): Unit = runBlocking {
        val item = onePartial() as Movie
        assertEquals(FIRST_ID, assertIs<DownloadStart.Started>(
            downloader.downloadItem(item, resumeDownloadId = FIRST_ID),
        ).downloadId)
        val file = File(database.getSources(movieId).single().path)
        assertNotNull(engine.snapshot(FIRST_ID))

        downloader.cancelDownload(
            item.copy(id = "00000000-0000-0000-0000-000000000041".toItemId()),
            FIRST_ID,
        )

        assertNotNull(engine.snapshot(FIRST_ID))
        assertNotNull(database.getMovieOrNull(movieId))
        assertEquals(listOf(firstSource), partialIds())
        assertTrue(file.exists())
        downloader.cancelDownload(item, FIRST_ID)
        assertNull(engine.snapshot(FIRST_ID))
    }

    @Test
    fun `ambiguous restored transfer id does not select an arbitrary version to cancel`(): Unit = runBlocking {
        storeTwoPartials()
        val item = downloader.getActiveDownloads().first().item
        assertEquals(FIRST_ID, assertIs<DownloadStart.Started>(
            downloader.downloadItem(item, resumeDownloadId = FIRST_ID),
        ).downloadId)
        val second = database.getSources(movieId).single { it.id == secondSource }
        database.insertSource(second.copy(downloadId = FIRST_ID))

        downloader.cancelDownload(item, FIRST_ID)

        assertNotNull(engine.snapshot(FIRST_ID))
        assertEquals(setOf(firstSource, secondSource), partialIds().toSet())
        assertTrue(database.getSources(movieId).all { File(it.path).exists() })
        engine.cancel(FIRST_ID)
    }

    @Test
    fun `cancelling a transfer whose row disappeared still stops its engine task`(): Unit = runBlocking {
        val item = onePartial()
        assertEquals(FIRST_ID, assertIs<DownloadStart.Started>(
            downloader.downloadItem(item, resumeDownloadId = FIRST_ID),
        ).downloadId)
        assertNotNull(engine.snapshot(FIRST_ID))
        database.deleteSource(firstSource)

        downloader.cancelDownload(item, FIRST_ID)

        assertNull(engine.snapshot(FIRST_ID))
        assertNotNull(database.getMovieOrNull(movieId))
    }

    private suspend fun storeSubtitlePartials(firstPath: File? = null) {
        storeTwoPartials()
        // A subtitle of each partial whose transfer the engine no longer knows: failed.
        for ((source, downloadId) in
            listOf(firstSource to FIRST_SUBTITLE_ID, secondSource to SECOND_SUBTITLE_ID)) {
            database.insertMediaStream(
                MediaStreamEntity(
                    id = MediaStreamId.random(),
                    sourceId = source,
                    title = "Deutsch",
                    displayTitle = null,
                    language = "deu",
                    type = MediaStreamType.SUBTITLE,
                    codec = "subrip",
                    isExternal = true,
                    path = (firstPath?.takeIf { source == firstSource }
                        ?: File(dir, "${source.asString()}.deu.srt.download")).absolutePath,
                    channelLayout = null,
                    videoRangeType = null,
                    height = null,
                    width = null,
                    videoDoViTitle = null,
                    downloadId = downloadId,
                ),
            )
        }
    }

    @Test
    fun `the subtitle retry of an entry restarts its own partial's failed subtitle`(): Unit =
        runBlocking {
            storeSubtitlePartials()
            val item = downloader.getActiveDownloads().first().item
            downloader.retryFailedMediaStreams(item, SECOND_ID)
            assertNotNull(engine.snapshot(SECOND_SUBTITLE_ID))
            assertNull(engine.snapshot(FIRST_SUBTITLE_ID))
        }

    @Test
    fun `stale named subtitle retry cannot fall back to another partial`(): Unit =
        runBlocking {
            storeSubtitlePartials()
            val item = downloader.getActiveDownloads().first().item
            downloader.retryFailedMediaStreams(item, 999L)
            assertNull(engine.snapshot(FIRST_SUBTITLE_ID))
            assertNull(engine.snapshot(SECOND_SUBTITLE_ID))
            downloader.retryFailedMediaStreams(item, FIRST_ID)
            assertNotNull(engine.snapshot(FIRST_SUBTITLE_ID))
            assertNull(engine.snapshot(SECOND_SUBTITLE_ID))
        }

    @Test
    fun `cancelled subtitle source resolution propagates and does not restart the transfer`(): Unit =
        runBlocking {
            val item = onePartial()
            val partial = File(dir, "cancelled.deu.srt.download").apply { writeText("partial") }
            val streamId = MediaStreamId.random()
            database.insertMediaStream(
                MediaStreamEntity(
                    id = streamId,
                    sourceId = firstSource,
                    title = "Deutsch",
                    displayTitle = null,
                    language = "deu",
                    type = MediaStreamType.SUBTITLE,
                    codec = "subrip",
                    isExternal = true,
                    path = partial.absolutePath,
                    channelLayout = null,
                    videoRangeType = null,
                    height = null,
                    width = null,
                    videoDoViTitle = null,
                    downloadId = FIRST_SUBTITLE_ID,
                ),
            )
            cancelResolution = true
            val error = assertFailsWith<CancellationException> {
                downloader.retryFailedMediaStreams(item, FIRST_ID)
            }
            assertEquals("synthetic sidecar resolution cancellation", error.message)
            assertNull(engine.snapshot(FIRST_SUBTITLE_ID))
            assertEquals("partial", partial.readText())
            cancelResolution = false
            downloader.retryFailedMediaStreams(item, FIRST_ID)
            assertNotNull(engine.snapshot(FIRST_SUBTITLE_ID))
        }

    @Test
    fun `restored video outside the download root or through a link cannot start`(): Unit = runBlocking {
        val outside = File(context.filesDir, "resume-outside-video.mkv.download").apply { writeText("outside") }
        val linkedDir = File(dir, "linked-dir")
        val linkedLeaf = File(dir, "linked-leaf.mkv.download")
        val danglingLeaf = File(dir, "dangling.mkv.download")
        Files.createSymbolicLink(linkedDir.toPath(), outside.parentFile!!.toPath())
        Files.createSymbolicLink(linkedLeaf.toPath(), outside.toPath())
        Files.createSymbolicLink(danglingLeaf.toPath(), File(context.filesDir, "not-created.mkv.download").toPath())
        try {
            for (path in listOf(outside, File(linkedDir, outside.name), linkedLeaf, danglingLeaf)) {
                storeTwoPartials(only = true, firstPath = path)
                val item = downloader.getActiveDownloads().single().item
                val result = downloader.downloadItem(item, resumeDownloadId = FIRST_ID)
                assertEquals(DownloadFailure.StorageUnavailable, assertIs<DownloadStart.Failed>(result).reason)
                assertNull(engine.snapshot(FIRST_ID))
                assertEquals(path.absolutePath, database.getSources(movieId).single().path)
                assertEquals("outside", outside.readText())
            }
            // The same restored ID is still usable with an ordinary owned partial.
            storeTwoPartials(only = true)
            val item = downloader.getActiveDownloads().single().item
            assertEquals(FIRST_ID, assertIs<DownloadStart.Started>(
                downloader.downloadItem(item, resumeDownloadId = FIRST_ID)
            ).downloadId)
        } finally {
            engine.cancel(FIRST_ID)
            Files.deleteIfExists(danglingLeaf.toPath())
            Files.deleteIfExists(linkedLeaf.toPath())
            Files.deleteIfExists(linkedDir.toPath())
            outside.delete()
        }
    }

    @Test
    fun `restored linked subtitle is not restarted while ordinary missing subtitle can resume`(): Unit = runBlocking {
        val outside = File(context.filesDir, "resume-outside-subtitle.srt.download").apply { writeText("outside") }
        val link = File(dir, "linked.srt.download")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            storeSubtitlePartials(firstPath = link)
            val item = downloader.getActiveDownloads().first().item
            downloader.retryFailedMediaStreams(item, FIRST_ID)
            assertNull(engine.snapshot(FIRST_SUBTITLE_ID))
            assertEquals("outside", outside.readText())
            assertEquals(true, Files.isSymbolicLink(link.toPath()))
            downloader.retryFailedMediaStreams(item, SECOND_ID)
            assertNotNull(engine.snapshot(SECOND_SUBTITLE_ID))
            assertNull(engine.snapshot(FIRST_SUBTITLE_ID))
        } finally {
            engine.cancel(FIRST_SUBTITLE_ID)
            engine.cancel(SECOND_SUBTITLE_ID)
            Files.deleteIfExists(link.toPath())
            outside.delete()
        }
    }

    private object Online : NetworkConnectivity {
        override fun isOnline() = true

        override fun isMetered() = false

        override fun isRoaming() = false
    }

    private companion object {
        const val FIRST_ID = 101L
        const val SECOND_ID = 102L
        const val FIRST_SUBTITLE_ID = 201L
        const val SECOND_SUBTITLE_ID = 202L
    }
}

package dev.jdtech.jellyfin.utils

import android.app.Application
import android.content.Context
import android.os.Environment
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.downloads.port.DownloadStart
import dev.jdtech.jellyfin.application.downloads.port.EngineStatus
import dev.jdtech.jellyfin.application.downloads.service.DownloadQueue
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.server.port.CurrentAccount
import dev.jdtech.jellyfin.core.presentation.downloader.DownloadFailureNotification
import dev.jdtech.jellyfin.core.presentation.downloader.DownloadPumpStarter
import dev.jdtech.jellyfin.core.presentation.downloader.DownloadQueueTextsImpl
import dev.jdtech.jellyfin.data.files.DownloadedFilesOnDisk
import dev.jdtech.jellyfin.database.RoomDownloadStore
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.ItemTrickplayInfo
import dev.jdtech.jellyfin.domain.catalog.model.Season
import dev.jdtech.jellyfin.domain.catalog.model.Show
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.common.model.toUserId
import dev.jdtech.jellyfin.domain.downloads.model.DownloadStage
import dev.jdtech.jellyfin.domain.server.port.MediaServer
import dev.jdtech.jellyfin.models.EpisodeEntity
import dev.jdtech.jellyfin.models.ItemSourceEntity
import dev.jdtech.jellyfin.models.SeasonEntity
import dev.jdtech.jellyfin.models.ShowEntity
import dev.jdtech.jellyfin.models.toItemTrickplayInfo
import dev.jdtech.jellyfin.models.toItemTrickplayInfoEntity
import dev.jdtech.jellyfin.testing.FakeRepositoryStores
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.TestCurrentServerId
import dev.jdtech.jellyfin.testing.TestDownloadSettings
import dev.jdtech.jellyfin.testing.fakeProxy
import dev.jdtech.jellyfin.testing.kotlinName
import dev.jdtech.jellyfin.utils.download.MediaDownloadEngine
import dev.jdtech.jellyfin.utils.download.TestDownloadTexts
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStatFs

/**
 * CE (#1015): a download still running across an app update or process death used to finish without
 * its `trickplayInfos` row and sheets when resumed or finalized by the new process, or when started
 * from a list item whose `trickplayInfo` had not been requested.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class DownloadTrickplayRestartTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val room =
        Room.inMemoryDatabaseBuilder(context, ServerDatabase::class.java)
            .setDriver(AndroidSQLiteDriver())
            .build()
    private val dao = room.getServerDatabaseDao()
    private val store = RoomDownloadStore(dao)
    private lateinit var root: File

    private val showId = UUID.randomUUID().toString().toItemId()
    private val seasonId = UUID.randomUUID().toString().toItemId()
    private val episodeId = UUID.randomUUID().toString().toItemId()
    private val sourceId = "source-1".toMediaSourceId()
    private val serverId = "server-1".toServerId()
    private val userId = UUID.randomUUID().toString().toUserId()

    private val info =
        ItemTrickplayInfo(
            width = 320,
            height = 180,
            tileWidth = 10,
            tileHeight = 10,
            thumbnailCount = 250,
            interval = 10_000,
            bandwidth = 0,
        )

    private val requestedSheets = CopyOnWriteArrayList<Int>()
    private val catalogCalls = CopyOnWriteArrayList<String>()
    @Volatile private var serverAvailable = true
    @Volatile private var failTrickplaySheetAt: Int? = null

    @BeforeEach
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        val external = context.getExternalFilesDirs(null).first()
        ShadowEnvironment.setExternalStorageState(external, Environment.MEDIA_MOUNTED)
        ShadowStatFs.registerStats(external.path, 1024, 1024, 1024)
        root =
            File(external, "downloads").apply {
                deleteRecursively()
                mkdirs()
            }
        File(context.filesDir, "trickplay").deleteRecursively()
    }

    @AfterEach
    fun tearDown() {
        room.close()
        root.deleteRecursively()
        File(context.filesDir, "trickplay").deleteRecursively()
    }

    @Test
    fun `resuming and finalizing an active download after process death stores its trickplay layout and sheets`() {
        val partialFile =
            File(root, "Show/S01/S01E01 - Ep.mkv.download").apply {
                parentFile!!.mkdirs()
                writeBytes(VIDEO.copyOf(16))
            }
        seedActiveDownloadInRoom(partialFile)

        // New process: fresh engine, downloader, and queue over the persisted Room DB.
        val downloader = newProcessDownloader()
        val queue =
            DownloadQueue(
                downloader = downloader,
                settings = TestDownloadSettings(maxConcurrentDownloads = 1),
                downloadSources = store,
                pump = DownloadPumpStarter(context),
                failureNotice = DownloadFailureNotification(context, TestDownloadTexts),
                texts = DownloadQueueTextsImpl(context, TestDownloadTexts),
            )
        runBlocking { queue.restoreAll() }

        val deadline = System.currentTimeMillis() + 8_000L
        while (
            queue.entries.value.firstOrNull()?.stage !is DownloadStage.Finished &&
                System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        assertIs<DownloadStage.Finished>(
            queue.entries.value.firstOrNull()?.stage,
            "Restored download never completed: ${queue.entries.value}",
        )

        val storedInfo = runBlocking { dao.getTrickplayInfo(sourceId) }?.toItemTrickplayInfo()
        assertEquals(info, storedInfo)
        assertTrue("getEpisode" in catalogCalls)
        assertFalse("getItem" in catalogCalls)
        assertEquals(listOf("0", "1", "2"), storedSheets())
        for (sheet in 0..2) {
            assertEquals("sheet $sheet", readOffline(sheet))
        }
    }

    @Test
    fun `stored trickplay layout with missing sheet files downloads the missing sheets`() {
        val partialPath = File(root, "Show/S01/S01E01 - Ep.mkv.download")
        File(root, "Show/S01/S01E01 - Ep.mkv").apply {
            parentFile!!.mkdirs()
            writeBytes(VIDEO)
        }
        seedActiveDownloadInRoom(partialPath)
        runBlocking { dao.insertTrickplayInfo(info.toItemTrickplayInfoEntity(sourceId)) }
        val trickplayDir =
            File(context.filesDir, "trickplay/$episodeId/$sourceId").apply { mkdirs() }
        File(trickplayDir, "0").writeText("sheet 0")

        val active = runBlocking { newProcessDownloader().getActiveDownloads() }

        assertEquals(emptyList(), active)
        assertEquals(listOf(1, 2), requestedSheets.toList())
        assertEquals(listOf("0", "1", "2"), storedSheets())
        assertEquals(info, runBlocking { dao.getTrickplayInfo(sourceId) }?.toItemTrickplayInfo())
    }

    @Test
    fun `finalizing interrupted mid-trickplay keeps source active so the next launch completes it`() {
        val partialPath = File(root, "Show/S01/S01E01 - Ep.mkv.download")
        val finalFile =
            File(root, "Show/S01/S01E01 - Ep.mkv").apply {
                parentFile!!.mkdirs()
                writeBytes(VIDEO)
            }
        seedActiveDownloadInRoom(partialPath)
        failTrickplaySheetAt = 1

        val interrupted = runCatching {
            runBlocking { newProcessDownloader().getActiveDownloads() }
        }
        assertTrue(interrupted.exceptionOrNull() is CancellationException)
        assertEquals(
            partialPath.absolutePath,
            runBlocking { dao.getSources(episodeId).single().path },
        )
        assertEquals(1, runBlocking { dao.getActiveDownloadSources().size })
        assertEquals(listOf("0"), storedSheets())

        failTrickplaySheetAt = null
        requestedSheets.clear()
        val active = runBlocking { newProcessDownloader().getActiveDownloads() }

        assertEquals(emptyList(), active)
        assertEquals(
            finalFile.absolutePath,
            runBlocking { dao.getSources(episodeId).single().path },
        )
        assertEquals(listOf(1, 2), requestedSheets.toList())
        assertEquals(listOf("0", "1", "2"), storedSheets())
        assertEquals(info, runBlocking { dao.getTrickplayInfo(sourceId) }?.toItemTrickplayInfo())
    }

    @Test
    fun `finalizing a download renamed before process death stores its missing trickplay layout and sheets`() {
        val partialPath = File(root, "Show/S01/S01E01 - Ep.mkv.download")
        val finalFile =
            File(root, "Show/S01/S01E01 - Ep.mkv").apply {
                parentFile!!.mkdirs()
                writeBytes(VIDEO)
            }
        seedActiveDownloadInRoom(partialPath)

        val active = runBlocking { newProcessDownloader().getActiveDownloads() }

        assertEquals(emptyList(), active)
        assertEquals(
            finalFile.absolutePath,
            runBlocking { dao.getSources(episodeId).single().path },
        )
        assertEquals(info, runBlocking { dao.getTrickplayInfo(sourceId) }?.toItemTrickplayInfo())
        assertEquals(listOf("0", "1", "2"), storedSheets())
    }

    @Test
    fun `resuming after process death mid-trickplay keeps already written sheets and downloads the rest`() {
        val partialFile =
            File(root, "Show/S01/S01E01 - Ep.mkv.download").apply {
                parentFile!!.mkdirs()
                writeBytes(VIDEO.copyOf(16))
            }
        seedActiveDownloadInRoom(partialFile)
        val trickplayDir =
            File(context.filesDir, "trickplay/$episodeId/$sourceId").apply { mkdirs() }
        File(trickplayDir, "0").writeText("sheet 0")

        val downloader = newProcessDownloader()
        val start = runBlocking {
            val active = downloader.getActiveDownloads().single()
            downloader.downloadItem(active.item, maxBitrate = active.maxBitrate)
        }
        val resumedId = assertIs<DownloadStart.Started>(start, "Expected a resume").downloadId
        val deadline = System.currentTimeMillis() + 5_000L
        while (
            runBlocking { downloader.getProgress(resumedId).status } != EngineStatus.SUCCEEDED &&
                System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        assertTrue(runBlocking { downloader.finalizeDownload(resumedId) })

        assertEquals(listOf(1, 2), requestedSheets.toList())
        assertEquals(listOf("0", "1", "2"), storedSheets())
        assertEquals(info, runBlocking { dao.getTrickplayInfo(sourceId) }?.toItemTrickplayInfo())
    }

    @Test
    fun `starting a download with an episode missing trickplayInfo resolves it from the server`() {
        val downloader = newProcessDownloader()
        val episodeWithoutTrickplay = serverEpisode(trickplayInfo = null)

        val start = runBlocking {
            downloader.downloadItem(episodeWithoutTrickplay, sourceId = sourceId)
        }
        assertIs<DownloadStart.Started>(start, "Expected a started download")

        val storedInfo = runBlocking { dao.getTrickplayInfo(sourceId) }?.toItemTrickplayInfo()
        assertEquals(info, storedInfo)
        assertEquals(listOf("0", "1", "2"), storedSheets())
    }

    @Test
    fun `an episode whose trickplay map lacks the source gets its layout when it is finalized`() {
        val downloader = newProcessDownloader()
        // The server's answer when Trickplay was asked: a map, here without this source.
        val episodeWithoutThisSource = serverEpisode(trickplayInfo = emptyMap())

        val start = runBlocking {
            downloader.downloadItem(episodeWithoutThisSource, sourceId = sourceId)
        }
        val downloadId = assertIs<DownloadStart.Started>(start, "Expected a start").downloadId
        // The caller's map is the server's answer: the start does not ask again.
        assertEquals(emptyList(), catalogCalls.toList())
        assertEquals(null, runBlocking { dao.getTrickplayInfo(sourceId) })

        val deadline = System.currentTimeMillis() + 5_000L
        while (
            runBlocking { downloader.getProgress(downloadId).status } != EngineStatus.SUCCEEDED &&
                System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        assertTrue(runBlocking { downloader.finalizeDownload(downloadId) })

        // Without a stored layout, finalizing asks the server for the item.
        assertEquals(listOf("getItem"), catalogCalls.toList())
        assertEquals(info, runBlocking { dao.getTrickplayInfo(sourceId) }?.toItemTrickplayInfo())
        assertEquals(listOf("0", "1", "2"), storedSheets())
    }

    @Test
    fun `finalizing succeeds without trickplay when the server is unreachable`() {
        val partialFile =
            File(root, "Show/S01/S01E01 - Ep.mkv.download").apply {
                parentFile!!.mkdirs()
                writeBytes(VIDEO)
            }
        seedActiveDownloadInRoom(partialFile)
        val engine = newEngine()
        engine.start(
            MediaDownloadEngine.Request(
                id = OLD_DOWNLOAD_ID,
                url = "http://server.test/video",
                destFile = partialFile,
                allowMetered = true,
                allowRoaming = true,
            ),
        )
        val deadline = System.currentTimeMillis() + 5_000L
        while (
            engine.snapshot(OLD_DOWNLOAD_ID)?.status != EngineStatus.SUCCEEDED &&
                System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        serverAvailable = false

        val finalized = runBlocking {
            newProcessDownloader(engine).finalizeDownload(OLD_DOWNLOAD_ID)
        }

        assertTrue(finalized)
        assertEquals(
            partialFile.absolutePath.removeSuffix(".download"),
            runBlocking { dao.getSources(episodeId).single().path },
        )
    }

    private fun seedActiveDownloadInRoom(sourcePathFile: File) = runBlocking {
        dao.insertShow(
            ShowEntity(
                id = showId,
                serverId = serverId,
                name = "Show",
                originalTitle = null,
                overview = "",
                runtimeTicks = 0L,
                communityRating = null,
                officialRating = null,
                status = "Continuing",
                productionYear = 2024,
                endDate = null,
            ),
        )
        dao.insertSeason(
            SeasonEntity(
                id = seasonId,
                seriesId = showId,
                name = "Season 1",
                seriesName = "Show",
                overview = "",
                indexNumber = 1,
            ),
        )
        dao.insertEpisode(
            EpisodeEntity(
                id = episodeId,
                serverId = serverId,
                seasonId = seasonId,
                seriesId = showId,
                name = "Ep",
                seriesName = "Show",
                overview = "",
                indexNumber = 1,
                indexNumberEnd = null,
                parentIndexNumber = 1,
                runtimeTicks = 0L,
                premiereDate = null,
                communityRating = null,
                chapters = null,
            ),
        )
        dao.insertSource(
            ItemSourceEntity(
                id = sourceId,
                itemId = episodeId,
                name = "Original",
                type = ItemSourceType.LOCAL,
                path = sourcePathFile.absolutePath,
                downloadId = OLD_DOWNLOAD_ID,
            ),
        )
    }

    private fun newEngine(): MediaDownloadEngine =
        MediaDownloadEngine(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val range = chain.request().header("Range")
                    val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                    val builder =
                        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    if (from >= VIDEO.size) {
                        builder
                            .code(416)
                            .message("Range Not Satisfiable")
                            .header("Content-Range", "bytes */${VIDEO.size}")
                            .body("".toResponseBody())
                    } else if (from > 0) {
                        val slice = VIDEO.copyOfRange(from, VIDEO.size)
                        builder
                            .code(206)
                            .message("Partial Content")
                            .header("Content-Range", "bytes $from-${VIDEO.size - 1}/${VIDEO.size}")
                            .body(slice.toResponseBody())
                    } else {
                        builder.code(200).message("OK").body(VIDEO.toResponseBody())
                    }
                    builder.build()
                }
                .build(),
            Online,
        )

    private fun newProcessDownloader(engine: MediaDownloadEngine = newEngine()): DownloaderImpl {
        val repository =
            FakeRoles(ItemCatalog::class, PlaybackMedia::class, CurrentAccount::class) {
                _,
                method,
                args ->
                when (method.kotlinName) {
                    "getUserId" -> userId
                    "getItem",
                    "getEpisode" -> {
                        catalogCalls.add(method.kotlinName)
                        if (!serverAvailable) throw IllegalStateException("server unreachable")
                        serverEpisode(trickplayInfo = mapOf(sourceId to info))
                    }
                    "getShow" -> {
                        if (!serverAvailable) throw IllegalStateException("server unreachable")
                        Show(
                            id = showId,
                            name = "Show",
                            originalTitle = null,
                            overview = "",
                            sources = emptyList(),
                            seasons = emptyList(),
                            genres = emptyList(),
                            people = emptyList(),
                            runtimeTicks = 0L,
                            unplayedItemCount = null,
                            communityRating = null,
                            officialRating = null,
                            status = "Continuing",
                            productionYear = 2024,
                            endDate = null,
                            trailer = null,
                            canDownload = true,
                            canPlay = true,
                            played = false,
                            favorite = false,
                            images = ItemImages(),
                        )
                    }
                    "getSeason" -> {
                        if (!serverAvailable) throw IllegalStateException("server unreachable")
                        Season(
                            id = seasonId,
                            name = "Season 1",
                            seriesId = showId,
                            seriesName = "Show",
                            originalTitle = null,
                            overview = "",
                            sources = emptyList(),
                            indexNumber = 1,
                            episodes = emptyList(),
                            unplayedItemCount = null,
                            played = false,
                            favorite = false,
                            canPlay = true,
                            canDownload = true,
                            images = ItemImages(),
                        )
                    }
                    "getMediaSources" -> {
                        if (!serverAvailable) throw IllegalStateException("server unreachable")
                        listOf(
                            ItemSource(
                                id = sourceId,
                                name = "Original",
                                type = ItemSourceType.REMOTE,
                                path = "http://server.test/video",
                                size = VIDEO.size.toLong(),
                                mediaStreams = emptyList(),
                            ),
                        )
                    }
                    "getServerSegments" -> emptyList<Any>()
                    "getTrickplayData" -> {
                        if (!serverAvailable) throw IllegalStateException("server unreachable")
                        val index = args[2] as Int
                        if (failTrickplaySheetAt == index) {
                            throw CancellationException("simulated process stop")
                        }
                        requestedSheets.add(index)
                        "sheet $index".toByteArray()
                    }
                    else ->
                        fail(
                            "Unexpected call ${method.declaringClass.simpleName}.${method.kotlinName}",
                        )
                }
            }
        return DownloaderImpl(
            context = context,
            downloadList = store,
            itemRows = store,
            downloadSources = store,
            downloadStreams = store,
            segmentsAndTrickplay = store,
            downloadUserData = store,
            queuedDownloads = store,
            catalogProvider = Provider { repository.role() },
            mediaProvider = Provider { repository.role() },
            accountProvider = Provider { repository.role() },
            settings = TestDownloadSettings(),
            currentServerId = TestCurrentServerId(serverId),
            workManagerProvider = Provider { WorkManager.getInstance(context) },
            engine = engine,
        )
    }

    private fun serverEpisode(
        trickplayInfo:
            Map<dev.jdtech.jellyfin.domain.common.model.MediaSourceId, ItemTrickplayInfo>?,
    ) =
        Episode(
            id = episodeId,
            name = "Ep",
            originalTitle = null,
            overview = "",
            indexNumber = 1,
            indexNumberEnd = null,
            parentIndexNumber = 1,
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = true,
            runtimeTicks = 0L,
            playbackPositionTicks = 0L,
            premiereDate = null,
            seriesId = showId,
            seriesName = "Show",
            seasonId = seasonId,
            seasonName = "Season 1",
            communityRating = null,
            people = emptyList(),
            missing = false,
            images = ItemImages(),
            chapters = emptyList(),
            trickplayInfo = trickplayInfo,
        )

    private fun storedSheets(): List<String> =
        File(context.filesDir, "trickplay/$episodeId/$sourceId").list().orEmpty().sortedBy {
            it.toInt()
        }

    private fun readOffline(index: Int): String? {
        val away =
            fakeProxy(MediaServer::class.java.classLoader, arrayOf(MediaServer::class.java)) {
                _,
                method,
                _ ->
                throw IllegalStateException("MediaServer.${method.kotlinName}")
            }
                as MediaServer
        val repository =
            FakeRepositoryStores()
                .repository(away, downloadedFiles = DownloadedFilesOnDisk(context))
        return runBlocking { repository.getTrickplayData(episodeId, info.width, index, sourceId) }
            ?.decodeToString()
    }

    private object Online : NetworkConnectivity {
        override fun isOnline() = true

        override fun isMetered() = false

        override fun isRoaming() = false
    }

    private companion object {
        const val OLD_DOWNLOAD_ID = 42L
        val VIDEO = ByteArray(64) { it.toByte() }
    }
}

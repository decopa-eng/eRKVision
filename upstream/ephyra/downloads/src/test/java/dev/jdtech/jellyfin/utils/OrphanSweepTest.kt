package dev.jdtech.jellyfin.utils

import android.app.Application
import android.content.Context
import android.os.Environment
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.server.port.CurrentAccount
import dev.jdtech.jellyfin.database.RoomDownloadStore
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.MediaStreamType
import dev.jdtech.jellyfin.domain.common.model.MediaStreamId
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.asString
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.common.model.toServerId
import dev.jdtech.jellyfin.domain.downloads.rule.ORPHAN_MIN_AGE_MS
import dev.jdtech.jellyfin.models.ItemSourceEntity
import dev.jdtech.jellyfin.models.MediaStreamEntity
import dev.jdtech.jellyfin.models.MovieEntity
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.TestCurrentServerId
import dev.jdtech.jellyfin.testing.TestDownloadSettings
import dev.jdtech.jellyfin.testing.fakeProxy
import dev.jdtech.jellyfin.testing.kotlinName
import dev.jdtech.jellyfin.utils.download.MediaDownloadEngine
import java.io.File
import java.nio.file.Files
import java.util.UUID
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension
import org.robolectric.shadows.ShadowEnvironment

/**
 * CE (#379): after a database reset the downloaded files and their artwork stayed on disk for good.
 * The sweep now removes what no row refers to once it is a day old, and nothing when the database
 * cannot be read.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class OrphanSweepTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private lateinit var root: File
    private val old = System.currentTimeMillis() - ORPHAN_MIN_AGE_MS - 60_000

    private val trackedId = UUID.randomUUID().toString().toItemId()
    private val orphanId = UUID.randomUUID().toString().toItemId()

    @BeforeEach
    fun setUp() {
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        val external = context.getExternalFilesDirs(null).first()
        ShadowEnvironment.setExternalStorageState(external, Environment.MEDIA_MOUNTED)
        root = File(external, "downloads").apply { deleteRecursively() }
        File(context.filesDir, "images").deleteRecursively()
    }

    private fun file(path: String, modified: Long = old) =
        File(root, path).apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(10))
            setLastModified(modified)
        }

    private fun artwork(id: ItemId, modified: Long = old) =
        File(context.filesDir, "images/$id/primary").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(10))
            setLastModified(modified)
            parentFile!!.setLastModified(modified)
        }

    private fun source(file: File) =
        ItemSourceEntity(
            id = "source".toMediaSourceId(),
            itemId = trackedId,
            name = "Original",
            type = ItemSourceType.LOCAL,
            path = file.absolutePath,
        )

    @Test
    fun `untracked finished files and artwork go, tracked and fresh ones stay`() {
        val tracked = file("Short Movie (2021)/Short Movie (2021).mkv")
        val orphan = file("Pioneer One/S01/S01E01 - Earthfall.mkv")
        val freshOrphan = file("Parasite (2019)/Parasite (2019).mkv", System.currentTimeMillis())
        val emptyFolder = File(root, "Bluey/S01").apply { mkdirs() }
        emptyFolder.setLastModified(old)
        File(root, "Bluey").setLastModified(old)
        val trackedArtwork = artwork(trackedId)
        val orphanArtwork = artwork(orphanId)

        runBlocking { downloader(database(sources = listOf(source(tracked)))).sweepOrphans() }

        assertTrue(tracked.exists())
        assertFalse(orphan.exists())
        assertFalse(File(root, "Pioneer One").exists(), message = "its emptied folders go too")
        assertTrue(freshOrphan.exists())
        assertFalse(File(root, "Bluey").exists())
        assertTrue(root.isDirectory)
        assertTrue(trackedArtwork.exists())
        assertFalse(orphanArtwork.parentFile!!.exists())
    }

    @Test
    fun `orphan sweep leaves linked download trees and their targets untouched`() {
        val outside = File(root.parentFile, "outside-downloads").apply { mkdirs() }
        val target = File(outside, "unrelated.mkv").apply {
            writeText("keep")
            setLastModified(old)
        }
        root.mkdirs()
        val link = File(root, "linked-directory").toPath()
        val linkedFile = File(root, "linked.mkv").toPath()
        val ordinary = file("ordinary/orphan.mkv")
        Files.createSymbolicLink(link, outside.toPath())
        Files.createSymbolicLink(linkedFile, target.toPath())
        try {
            runBlocking { downloader(database()).sweepOrphans() }
            assertEquals("keep", target.readText())
            assertTrue(Files.isSymbolicLink(link))
            assertTrue(Files.isSymbolicLink(linkedFile))
            assertFalse(ordinary.exists())
        } finally {
            Files.deleteIfExists(link)
            Files.deleteIfExists(linkedFile)
            outside.deleteRecursively()
        }
    }

    @Test
    fun `orphan artwork containing a linked directory is left alone`() {
        val ordinary = artwork(orphanId)
        val outside = File(context.filesDir, "outside-artwork").apply { mkdirs() }
        val target = File(outside, "keep").apply {
            writeText("keep")
            setLastModified(old)
        }
        val link = File(ordinary.parentFile, "linked-directory").toPath()
        Files.createSymbolicLink(link, outside.toPath())
        ordinary.parentFile!!.setLastModified(old)
        try {
            runBlocking { downloader(database()).sweepOrphans() }
            assertTrue(ordinary.exists())
            assertTrue(Files.isSymbolicLink(link))
            assertEquals("keep", target.readText())
        } finally {
            Files.deleteIfExists(link)
            outside.deleteRecursively()
        }
    }

    @Test
    fun `nothing is deleted when the sources cannot be read`() {
        val orphan = file("Pioneer One/S01/S01E01 - Earthfall.mkv")
        val orphanArtwork = artwork(orphanId)

        val failure = runCatching {
            runBlocking {
                downloader(database(failOn = "getCompletedDownloadSources")).sweepOrphans()
            }
        }

        assertTrue(failure.isFailure)
        assertTrue(orphan.exists())
        assertTrue(orphanArtwork.exists())
    }

    @Test
    fun `nothing is deleted when the item ids cannot be read`() {
        val orphan = file("Pioneer One/S01/S01E01 - Earthfall.mkv")
        val partial = file("Parasite (2019)/Parasite (2019).mkv.download")
        val orphanArtwork = artwork(orphanId)

        val failure = runCatching {
            runBlocking { downloader(database(failOn = "getAllItemIds")).sweepOrphans() }
        }

        assertTrue(failure.isFailure)
        assertTrue(orphan.exists())
        assertTrue(partial.exists())
        assertTrue(orphanArtwork.exists())
    }

    @Test
    fun `a source whose file is gone is removed, unless the sweep cannot see its volume`() {
        fun row(name: String, path: String, downloadId: Long? = null) =
            ItemSourceEntity(
                id = name.toMediaSourceId(),
                itemId = UUID.randomUUID().toString().toItemId(),
                name = name,
                type = ItemSourceType.LOCAL,
                path = path,
                downloadId = downloadId,
            )
        val goneFinished = row("gone", File(root, "Gone (2020)/Gone (2020).mkv").absolutePath)
        val ejected = row("ejected", "/mnt/ejected/downloads/Ejected/Ejected.mkv")
        val deadPartial = row("dead", File(root, "Dead/Dead.mkv.download").absolutePath, 7L)
        val livePartial =
            row("live", file("Live/Live.mkv.download", System.currentTimeMillis()).absolutePath, 8L)
        val ejectedPartial = row("ejected-partial", "/mnt/ejected/downloads/E.mkv.download", 9L)
        val all = listOf(goneFinished, ejected, deadPartial, livePartial, ejectedPartial)
        val deleted = mutableListOf<String>()
        val database =
            fakeProxy(
                ServerDatabaseDao::class.java.classLoader,
                arrayOf(ServerDatabaseDao::class.java),
            ) { _, method, args ->
                when (method.kotlinName) {
                    "getCompletedDownloadSources" -> listOf(goneFinished, ejected)
                    "getActiveDownloadSources" -> listOf(deadPartial, livePartial, ejectedPartial)
                    "getMediaStreamsBySourceId" -> emptyList<Any>()
                    "getAllItemIds" -> listOf(trackedId)
                    "getMovieOrNull",
                    "getEpisodeOrNull" -> null
                    "getSources" -> all.filter { it.itemId.asString() == args!![0].toString() }
                    "deleteMediaStreamsBySourceId" -> Unit
                    "deleteSource" -> deleted.add(args!![0].toString()).let {}
                    else -> throw NotImplementedError("ServerDatabaseDao.${method.kotlinName}")
                }
            }
                as ServerDatabaseDao

        runBlocking { downloader(database).sweepOrphans() }

        assertEquals(listOf("gone", "dead"), deleted)
        assertTrue(File(livePartial.path).exists())
    }

    @Test
    fun `missing versions never delete a playable sibling or its shared artwork and subtitles`() = runBlocking {
        val room = Room.inMemoryDatabaseBuilder(context, ServerDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).build()
        try {
            val dao = room.getServerDatabaseDao()
            dao.insertMovie(
                MovieEntity(
                    id = trackedId,
                    serverId = "server".toServerId(),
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
            val playable = file("movie/720p.mkv")
            val shared = file("movie/shared.srt")
            val oldSidecar = file("movie/dead-only.srt")
            val cover = artwork(trackedId)
            val good = source(playable).copy(id = "good".toMediaSourceId())
            val gone = source(File(root, "movie/1080p.mkv")).copy(id = "gone".toMediaSourceId())
            val dead = source(File(root, "movie/2160p.mkv.download")).copy(id = "dead".toMediaSourceId(), downloadId = 7L)
            val ejected = source(File("/mnt/ejected/downloads/other.mkv")).copy(id = "ejected".toMediaSourceId())
            for (row in listOf(good, gone, dead, ejected)) dao.insertSource(row)
            fun subtitle(row: ItemSourceEntity, target: File) = MediaStreamEntity(
                id = MediaStreamId.random(),
                sourceId = row.id,
                title = "English",
                displayTitle = null,
                language = "eng",
                type = MediaStreamType.SUBTITLE,
                codec = "subrip",
                isExternal = true,
                path = target.absolutePath,
                channelLayout = null,
                videoRangeType = null,
                height = null,
                width = null,
                videoDoViTitle = null,
                downloadId = null,
            )
            val goodSubtitle = subtitle(good, shared)
            dao.insertMediaStream(goodSubtitle)
            dao.insertMediaStream(subtitle(gone, shared))
            dao.insertMediaStream(subtitle(dead, oldSidecar))

            val downloader = downloader(dao)
            downloader.sweepOrphans()
            assertNotNull(dao.getMovieOrNull(trackedId))
            assertEquals(setOf(good.id, ejected.id), dao.getSources(trackedId).map { it.id }.toSet())
            assertEquals(listOf(goodSubtitle.id), dao.getMediaStreamsBySourceId(good.id).map { it.id })
            assertTrue(dao.getMediaStreamsBySourceId(gone.id).isEmpty())
            assertTrue(dao.getMediaStreamsBySourceId(dead.id).isEmpty())
            assertTrue(playable.exists())
            assertTrue(shared.exists())
            assertTrue(cover.exists())
            assertTrue(oldSidecar.exists(), "defer untracked files to a subsequent sweep")
            downloader.sweepOrphans()
            assertFalse(oldSidecar.exists())
            assertTrue(playable.exists())
            assertTrue(shared.exists())
            assertTrue(cover.exists())
        } finally {
            room.close()
        }
    }

    @Test
    fun `failed item read is not treated as an absent item during cleanup`() {
        val missing = source(File(root, "missing.mkv"))
        val deleted = mutableListOf<String>()
        val database = fakeProxy(
            ServerDatabaseDao::class.java.classLoader,
            arrayOf(ServerDatabaseDao::class.java),
        ) { _, method, args ->
            when (method.kotlinName) {
                "getCompletedDownloadSources" -> listOf(missing)
                "getActiveDownloadSources" -> emptyList<ItemSourceEntity>()
                "getSources" -> listOf(missing)
                "getMediaStreamsBySourceId" -> emptyList<Any>()
                "getMovieOrNull" -> throw IllegalStateException("database read failed")
                "getEpisodeOrNull" -> null
                "deleteMediaStreamsBySourceId" -> Unit
                "deleteSource" -> deleted.add(args!![0].toString()).let {}
                "getAllItemIds" -> listOf(trackedId)
                else -> throw NotImplementedError(method.kotlinName)
            }
        } as ServerDatabaseDao
        val failure = runCatching { runBlocking { downloader(database).sweepOrphans() } }
        assertTrue(failure.isFailure)
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `inventory read failure leaves earlier missing source rows and files untouched`() {
        val missing = source(File(root, "missing.mkv"))
        val orphan = file("ordinary/orphan.mkv")
        val cover = artwork(orphanId)
        val active = source(file("active.mkv.download")).copy(
            id = "active".toMediaSourceId(), downloadId = 8L,
        )
        for (failedQuery in listOf("getActiveDownloadSources", "getMediaStreamsBySourceId", "getAllItemIds")) {
            val deleted = mutableListOf<String>()
            val dao = fakeProxy(
                ServerDatabaseDao::class.java.classLoader,
                arrayOf(ServerDatabaseDao::class.java),
            ) { _, method, args ->
                if (method.kotlinName == failedQuery &&
                    (failedQuery != "getMediaStreamsBySourceId" || args!![0].toString() == "active"))
                    throw IllegalStateException("inventory read failed")
                when (method.kotlinName) {
                    "getCompletedDownloadSources" -> listOf(missing)
                    "getActiveDownloadSources" -> listOf(active)
                    "getMediaStreamsBySourceId" -> emptyList<Any>()
                    "getAllItemIds" -> listOf(trackedId)
                    "getSources" -> listOf(missing, active)
                    "getMovieOrNull", "getEpisodeOrNull" -> null
                    "deleteMediaStreamsBySourceId" -> Unit
                    "deleteSource" -> deleted.add(args!![0].toString()).let {}
                    else -> throw NotImplementedError(method.kotlinName)
                }
            } as ServerDatabaseDao
            val failure = runCatching { runBlocking { downloader(dao).sweepOrphans() } }
            assertTrue(failure.isFailure, failedQuery)
            assertTrue(deleted.isEmpty(), failedQuery)
            assertTrue(orphan.exists(), failedQuery)
            assertTrue(cover.exists(), failedQuery)
            assertTrue(File(active.path).exists(), failedQuery)
        }
    }

    private fun database(sources: List<ItemSourceEntity> = emptyList(), failOn: String? = null) =
        fakeProxy(
            ServerDatabaseDao::class.java.classLoader,
            arrayOf(ServerDatabaseDao::class.java),
        ) { _, method, _ ->
            if (method.kotlinName == failOn)
                throw IllegalStateException("database cannot be opened")
            when (method.kotlinName) {
                "getCompletedDownloadSources" -> sources
                "getActiveDownloadSources" -> emptyList<ItemSourceEntity>()
                "getMediaStreamsBySourceId" -> emptyList<Any>()
                "getAllItemIds" -> listOf(trackedId)
                else -> throw NotImplementedError("ServerDatabaseDao.${method.kotlinName}")
            }
        }
            as ServerDatabaseDao

    private fun downloader(database: ServerDatabaseDao): DownloaderImpl {
        val repository =
            FakeRoles(ItemCatalog::class, PlaybackMedia::class, CurrentAccount::class) {
                _,
                method,
                _ ->
                when (method.kotlinName) {
                    "getUserId" -> UUID.randomUUID().toString().toItemId()
                    else ->
                        throw NotImplementedError(
                            "${method.declaringClass.simpleName}.${method.kotlinName}",
                        )
                }
            }
        val store = RoomDownloadStore(database)
        return DownloaderImpl(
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
            TestCurrentServerId(),
            Provider { error("No WorkManager in this test") },
            MediaDownloadEngine(OkHttpClient(), Offline),
        )
    }

    private object Offline : NetworkConnectivity {
        override fun isOnline() = false

        override fun isMetered() = false

        override fun isRoaming() = false
    }

    @Test
    fun `the minimum age is a day`() {
        assertEquals(24L * 60 * 60 * 1000, ORPHAN_MIN_AGE_MS)
    }
}

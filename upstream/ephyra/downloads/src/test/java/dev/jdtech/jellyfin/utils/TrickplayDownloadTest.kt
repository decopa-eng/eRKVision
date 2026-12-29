package dev.jdtech.jellyfin.utils

import android.app.Application
import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.device.port.NetworkConnectivity
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.server.port.CurrentAccount
import dev.jdtech.jellyfin.data.files.DownloadedFilesOnDisk
import dev.jdtech.jellyfin.database.RoomDownloadStore
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.ItemTrickplayInfo
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.server.port.MediaServer
import dev.jdtech.jellyfin.models.ItemSourceEntity
import dev.jdtech.jellyfin.testing.FakeRepositoryStores
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.TestCurrentServerId
import dev.jdtech.jellyfin.testing.TestDownloadSettings
import dev.jdtech.jellyfin.testing.fakeProxy
import dev.jdtech.jellyfin.testing.kotlinName
import dev.jdtech.jellyfin.utils.download.MediaDownloadEngine
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.junit.jupiter.RobolectricExtension

/**
 * CE (#849): the trickplay sheets of a download. The downloader asked the server for one sheet more
 * than there are, and stored the sheets it got under their place in the list of those that came:
 * one failed sheet moved every later one down, and the offline preview showed the wrong moment.
 * Each sheet is now stored under its own index, and a failed one is missing on its own.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], application = Application::class)
class TrickplayDownloadTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val room =
        Room.inMemoryDatabaseBuilder(context, ServerDatabase::class.java)
            .setDriver(AndroidSQLiteDriver())
            .build()
    private val itemId = UUID.randomUUID().toString().toItemId()

    /** 10 x 10 thumbnails to a sheet, 250 thumbnails: sheets 0 and 1 full, sheet 2 half. */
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

    /** The sheets the server was asked for. */
    private val requested = CopyOnWriteArrayList<Int>()

    /** #860: the version each sheet was asked for. */
    private val requestedVersions = CopyOnWriteArrayList<String?>()

    @BeforeEach
    fun setUp() {
        // The source row the trickplay row belongs to, inserted by the download before it.
        runBlocking {
            room
                .getServerDatabaseDao()
                .insertSource(
                    ItemSourceEntity(
                        id = SOURCE_ID.toMediaSourceId(),
                        itemId = itemId,
                        name = "Original",
                        type = ItemSourceType.LOCAL,
                        path = "/downloads/Movie.mkv.download",
                    ),
                )
        }
    }

    @AfterEach
    fun tearDown() {
        room.close()
        File(context.filesDir, "trickplay").deleteRecursively()
    }

    @Test
    fun `only the sheets there are are asked for, and each is stored under its index`() {
        download(failing = emptySet())

        assertEquals(listOf(0, 1, 2), requested)
        assertEquals(listOf("0", "1", "2"), storedSheets())
        for (sheet in 0..2) assertEquals(sheet(sheet), readOffline(sheet))
    }

    @Test
    fun `the sheets are asked for the version that is downloaded`() {
        download(failing = emptySet())

        assertEquals(listOf<String?>(SOURCE_ID, SOURCE_ID, SOURCE_ID), requestedVersions.toList())
    }

    @Test
    fun `the offline preview of a version shows that version's sheets`() {
        // #860: two versions of one item with sheets on the device. The folder listing used to
        // decide whose sheets came back, whichever version was played.
        for (version in listOf("version-a", "version-b")) {
            File(context.filesDir, "trickplay/$itemId/$version").mkdirs()
            File(context.filesDir, "trickplay/$itemId/$version/0").writeText("$version sheet 0")
        }

        assertEquals("version-a sheet 0", readOffline(0, "version-a"))
        assertEquals("version-b sheet 0", readOffline(0, "version-b"))
        // A version that is not downloaded has no sheets on the device: none of another's.
        assertNull(readOffline(0, "version-c"))
    }

    @Test
    fun `an exact multiple of a sheet asks for no empty sheet`() {
        download(failing = emptySet(), info = info.copy(thumbnailCount = 200))

        assertEquals(listOf(0, 1), requested)
        assertEquals(listOf("0", "1"), storedSheets())
    }

    @Test
    fun `a failed first, middle or last sheet leaves the others under their index`() {
        for (failed in 0..2) {
            requested.clear()
            File(context.filesDir, "trickplay").deleteRecursively()

            download(failing = setOf(failed))

            assertEquals(listOf(0, 1, 2), requested, message = "sheet $failed failed")
            assertEquals(
                (0..2).filter { it != failed }.map { "$it" },
                storedSheets(),
                message = "sheet $failed failed",
            )
            for (sheet in (0..2).filter { it != failed }) {
                assertEquals(sheet(sheet), readOffline(sheet), message = "sheet $failed failed")
            }
            // The server is away: no preview for the one sheet that is missing.
            assertNull(readOffline(failed), message = "sheet $failed failed")
        }
    }

    @Test
    fun `the preview of a position after a failed sheet shows that position's sheet`() {
        download(failing = setOf(0))

        // Thumbnail 150 (25 minutes in) is in sheet 1, cell 50, as the player works it out.
        val positionMs = 150L * info.interval
        val thumbnail = (positionMs / info.interval).toInt()
        val sheet = thumbnail / (info.tileWidth * info.tileHeight)

        assertEquals(1, sheet)
        assertEquals(sheet(1), readOffline(sheet))
    }

    @Test
    fun `invalid layouts do not request sheets or create a preview directory`() {
        for (invalid in listOf(
            info.copy(tileWidth = 0),
            info.copy(interval = 0),
            info.copy(width = Int.MAX_VALUE),
            info.copy(tileWidth = 65_536, tileHeight = 65_536, width = 1, height = 1),
        )) {
            download(failing = emptySet(), info = invalid)
            assertEquals(emptyList<Int>(), requested)
            assertEquals(emptyList<String>(), storedSheets())
            assertEquals(false, File(context.filesDir, "trickplay/$itemId/$SOURCE_ID").exists())
            assertNull(runBlocking {
                RoomDownloadStore(room.getServerDatabaseDao()).trickplayInfo(SOURCE_ID.toMediaSourceId())
            })
        }
        // A subsequent valid layout still downloads normally.
        download(failing = emptySet())
        assertEquals(listOf(0, 1, 2), requested)
    }

    @Test
    fun `linked version directory is neither read nor populated`() {
        val outside = File(context.filesDir, "trickplay-outside-version").apply { mkdirs() }
        File(outside, "0").writeText("outside")
        val itemDir = File(context.filesDir, "trickplay/$itemId").apply { mkdirs() }
        val link = File(itemDir, SOURCE_ID)
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            download(failing = emptySet())
            assertEquals(emptyList<Int>(), requested)
            assertEquals(listOf("0"), outside.list().orEmpty().toList())
            assertEquals("outside", File(outside, "0").readText())
            val reader = DownloadedFilesOnDisk(context)
            assertNull(reader.trickplaySheet(itemId, SOURCE_ID.toMediaSourceId(), 0))
            assertNull(reader.trickplaySheet(itemId, null, 0))
        } finally {
            Files.deleteIfExists(link.toPath())
            outside.deleteRecursively()
        }
    }

    @Test
    fun `linked leaf is skipped without preventing ordinary preview sheets`() {
        val outside = File(context.filesDir, "trickplay-outside-leaf").apply { writeText("outside") }
        val base = File(context.filesDir, "trickplay/$itemId/$SOURCE_ID").apply { mkdirs() }
        val link = File(base, "0")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            download(failing = emptySet())
            assertEquals(listOf(1, 2), requested)
            assertEquals("outside", outside.readText())
            val reader = DownloadedFilesOnDisk(context)
            assertNull(reader.trickplaySheet(itemId, SOURCE_ID.toMediaSourceId(), 0))
            assertEquals(sheet(1), reader.trickplaySheet(itemId, SOURCE_ID.toMediaSourceId(), 1)?.decodeToString())
            assertEquals(sheet(2), reader.trickplaySheet(itemId, SOURCE_ID.toMediaSourceId(), 2)?.decodeToString())
        } finally {
            Files.deleteIfExists(link.toPath())
            outside.delete()
        }
    }

    @Test
    fun `traversing version is rejected before requesting or reading sheets`() {
        val root = File(context.filesDir, "trickplay").apply { mkdirs() }
        val outside = File(root, "other-item").apply { mkdirs() }
        File(outside, "0").writeText("other item")
        val invalid = "../other-item"
        download(failing = emptySet(), version = invalid)
        assertEquals(emptyList<Int>(), requested)
        assertEquals(listOf("0"), outside.list().orEmpty().toList())
        assertEquals("other item", File(outside, "0").readText())
        assertNull(DownloadedFilesOnDisk(context).trickplaySheet(itemId, invalid.toMediaSourceId(), 0))
        assertNull(DownloadedFilesOnDisk(context).trickplaySheet("../trickplay".toItemId(), "other-item".toMediaSourceId(), 0))
        download(failing = emptySet())
        assertEquals(listOf(0, 1, 2), requested)
    }

    private fun download(failing: Set<Int>, info: ItemTrickplayInfo = this.info, version: String = SOURCE_ID) {
        val tiles = info.tileWidth.toLong() * info.tileHeight
        val sheetsOnServer = if (tiles > 0 && info.thumbnailCount > 0)
            (info.thumbnailCount.toLong() - 1) / tiles + 1 else 0L
        val server =
            FakeRoles(ItemCatalog::class, PlaybackMedia::class, CurrentAccount::class) {
                _,
                method,
                args ->
                when (method.kotlinName) {
                    "getTrickplayData" -> {
                        val index = args[2] as Int
                        requested.add(index)
                        requestedVersions.add(args[3] as String?)
                        // A sheet that fails, or does not exist (the server answers 404), is null.
                        if (index in failing || index >= sheetsOnServer) null
                        else sheet(index).toByteArray()
                    }
                    else ->
                        throw IllegalStateException(
                            "${method.declaringClass.simpleName}.${method.kotlinName}",
                        )
                }
            }
        val store = RoomDownloadStore(room.getServerDatabaseDao())
        val downloader =
            DownloaderImpl(
                context,
                store,
                store,
                store,
                store,
                store,
                store,
                store,
                Provider { server.role() },
                Provider { server.role() },
                Provider { server.role() },
                TestDownloadSettings(),
                TestCurrentServerId(),
                Provider { error("No WorkManager in this test") },
                MediaDownloadEngine(OkHttpClient(), Online),
            )
        runBlocking { downloader.downloadTrickplayData(itemId, version.toMediaSourceId(), info) }
    }

    private fun storedSheets(): List<String> =
        File(context.filesDir, "trickplay/$itemId/$SOURCE_ID").list().orEmpty().sortedBy {
            it.toInt()
        }

    /** What the player gets for [index] of [version] of the downloaded item, server away. */
    private fun readOffline(index: Int, version: String? = null): String? {
        val away =
            fakeProxy(MediaServer::class.java.classLoader, arrayOf(MediaServer::class.java)) {
                _,
                method,
                _ ->
                throw IllegalStateException("MediaServer.${method.kotlinName}")
            }
                as MediaServer
        // #966: the sheets the download wrote, through the files port; nothing else is stored.
        val repository =
            FakeRepositoryStores()
                .repository(away, downloadedFiles = DownloadedFilesOnDisk(context))
        return runBlocking {
            repository.getTrickplayData(itemId, info.width, index, version?.toMediaSourceId())
        }
            ?.decodeToString()
    }

    private fun sheet(index: Int) = "sheet $index"

    private object Online : NetworkConnectivity {
        override fun isOnline() = true

        override fun isMetered() = false

        override fun isRoaming() = false
    }

    private companion object {
        const val SOURCE_ID = "source"
    }
}

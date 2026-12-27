package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import dev.jdtech.jellyfin.domain.playback.model.PlayerEngineId
import dev.jdtech.jellyfin.domain.playback.model.QualityNetwork
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.testing.FakePlayerSettings
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.asItemIdOrNull
import dev.jdtech.jellyfin.testing.kotlinName
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * #970 (step 15): what the queue asks the server for an item, and what it takes from the source
 * that plays. Pinned before `ResolvePlayback` moved to `application`, so the move asks and builds
 * the same.
 */
class PlaylistManagerResolvedStreamTest {
    private val episode = episode()

    /** The arguments of each getPlaybackSources call, after the item id. */
    private val requests = mutableListOf<List<Any?>>()

    @Test
    fun `a server stream is asked for once with the version and the cap, and carries them`() {
        val source =
            remote()
                .copy(transcoded = true, playSessionId = "session", defaultAudioStreamIndex = null)

        val item =
            playerItem(
                listOf(source),
                settings = caps(wifi = 4_000_000).apply { backend = "mpv" },
                mediaSourceId = "source",
            )

        assertEquals(
            listOf(
                listOf<Any?>(
                    PlaybackTarget.LocalPlayer(PlayerEngineId.MPV, true),
                    "source",
                    null,
                    4_000_000,
                ),
            ),
            requests,
        )
        assertEquals("source".toMediaSourceId(), item.mediaSourceId)
        assertEquals(REMOTE_PATH, item.mediaSourceUri)
        assertEquals(true, item.isTranscoded)
        assertEquals("session", item.playSessionId)
        assertEquals(4_000_000, item.streamCap)
    }

    @Test
    fun `the original is asked for without a cap and carries a cap of 0`() {
        val item = playerItem(listOf(remote()))

        assertEquals(
            listOf(
                listOf<Any?>(
                    PlaybackTarget.LocalPlayer(PlayerEngineId.EXOPLAYER, true),
                    null,
                    null,
                    null,
                ),
            ),
            requests,
        )
        assertEquals(false, item.isTranscoded)
        assertNull(item.playSessionId)
        assertEquals(0, item.streamCap)
    }

    @Test
    fun `on mobile data the mobile cap is asked for and carried`() {
        val item =
            playerItem(
                listOf(remote()),
                settings = caps(wifi = 8_000_000, mobile = 720_000),
                network = QualityNetwork.MOBILE,
            )

        assertEquals(720_000, requests.single().last())
        assertEquals(720_000, item.streamCap)
    }

    @Test
    fun `a finished download plays with no cap, though the request had one`() {
        val item = playerItem(listOf(remote(), download()), settings = caps(wifi = 4_000_000))

        assertEquals(4_000_000, requests.single().last())
        assertEquals(DOWNLOAD_PATH, item.mediaSourceUri)
        assertNull(item.streamCap)
    }

    @Test
    fun `unavailable finished copy does not fall back to its server twin`() {
        for (version in listOf(null, "source")) {
            requests.clear()
            val error = assertFailsWith<NoSuchElementException> {
                playerItem(listOf(remote(), download().copy(size = 0L)), mediaSourceId = version)
            }
            assertNull(error.message)
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun `a quality switch asks again for the playing version with the new cap`() {
        val manager = playlistManager(listOf(remote()), caps(wifi = 4_000_000))
        val first =
            runBlocking {
                manager.getInitialItem(episode.id, ItemKind.EPISODE, "source".toMediaSourceId())
            }!!

        val switched = runBlocking { manager.recreatePlayerItem(first, maxBitrate = 720_000) }

        assertEquals(listOf<Any?>(4_000_000, 720_000), requests.map { it.last() })
        assertEquals(listOf<Any?>("source", "source"), requests.map { it[1] })
        assertEquals(720_000, switched.streamCap)
    }

    @Test
    fun `a switch to the original asks without a cap and carries 0`() {
        val manager = playlistManager(listOf(remote()), caps(wifi = 4_000_000))
        val first = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!

        val switched = runBlocking { manager.recreatePlayerItem(first, maxBitrate = 0) }

        assertEquals(listOf<Any?>(4_000_000, null), requests.map { it.last() })
        assertEquals(0, switched.streamCap)
    }

    @Test
    fun `explicit version does not silently play another server source`() {
        val manager = playlistManager(listOf(remote()), FakePlayerSettings())
        val error = assertFailsWith<NoSuchElementException> {
            runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE, "missing".toMediaSourceId()) }
        }
        assertNull(error.message)
        assertEquals(listOf<Any?>("missing"), requests.map { it[1] })
    }

    @Test
    fun `explicit version selects the matching source rather than first available`() {
        val other = remote().copy(id = "other".toMediaSourceId(), path = "http://server/other")
        val item = playerItem(listOf(other, remote()), mediaSourceId = "source")
        assertEquals("source".toMediaSourceId(), item.mediaSourceId)
        assertEquals(REMOTE_PATH, item.mediaSourceUri)
    }

    @Test
    fun `explicit version still prefers its finished downloaded copy`() {
        val other = remote().copy(id = "other".toMediaSourceId(), path = "http://server/other")
        val item = playerItem(listOf(other, remote(), download()), mediaSourceId = "source")
        assertEquals("source".toMediaSourceId(), item.mediaSourceId)
        assertEquals(DOWNLOAD_PATH, item.mediaSourceUri)
        assertNull(item.streamCap)
    }

    @Test
    fun `bitrate retry cannot silently replace a disappearing version`() {
        val sources = mutableListOf(remote())
        val manager = playlistManager(sources, FakePlayerSettings())
        val first = runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!
        sources[0] = remote().copy(id = "other".toMediaSourceId(), path = "http://server/other")
        val error = assertFailsWith<NoSuchElementException> {
            runBlocking { manager.recreatePlayerItem(first, maxBitrate = 720_000) }
        }
        assertNull(error.message)
        assertEquals(listOf(null, "source"), requests.map { it[1] })
        assertEquals(REMOTE_PATH, first.mediaSourceUri)
    }

    private fun playerItem(
        sources: List<ItemSource>,
        settings: FakePlayerSettings = FakePlayerSettings(),
        network: QualityNetwork = QualityNetwork.WIFI,
        mediaSourceId: String? = null,
    ): PlayerItem {
        val manager = playlistManager(sources, settings, network)
        return runBlocking {
            manager.getInitialItem(episode.id, ItemKind.EPISODE, mediaSourceId?.toMediaSourceId())
        }!!
    }

    private fun playlistManager(
        sources: List<ItemSource>,
        settings: FakePlayerSettings,
        network: QualityNetwork = QualityNetwork.WIFI,
    ): PlaylistManager {
        val repository =
            FakeRoles(ItemCatalog::class, SeriesTrackPreferences::class, PlaybackMedia::class) {
                _,
                method,
                args ->
                when (method.kotlinName) {
                    "getEpisode" -> episode
                    "getPlaybackSources" -> {
                        assertEquals(episode.id, args!![0].asItemIdOrNull())
                        // The last argument is the continuation.
                        requests += args.toList().subList(1, args.size - 1)
                        sources
                    }
                    else -> null
                }
            }
        return PlaylistManager(
            repository.role(),
            repository.role(),
            resolvePlayback(repository.role(), settings, network),
        )
    }

    private fun caps(wifi: Int, mobile: Int? = null) =
        FakePlayerSettings(
            maxBitrates =
                listOfNotNull(
                        QualityNetwork.WIFI to wifi,
                        mobile?.let { QualityNetwork.MOBILE to it },
                    )
                    .toMap()
                    .toMutableMap(),
        )

    private fun remote() =
        ItemSource(
            id = "source".toMediaSourceId(),
            name = "Source",
            type = ItemSourceType.REMOTE,
            path = REMOTE_PATH,
            size = 0L,
            mediaStreams = emptyList(),
        )

    private fun download() =
        ItemSource(
            id = "source".toMediaSourceId(),
            name = "Source",
            type = ItemSourceType.LOCAL,
            path = DOWNLOAD_PATH,
            size = 4096L,
            mediaStreams = emptyList(),
            downloadId = 1L,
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
        const val REMOTE_PATH = "http://server/video"
        const val DOWNLOAD_PATH = "/downloads/Show/S01/S01E01 - Episode.mkv"
    }
}

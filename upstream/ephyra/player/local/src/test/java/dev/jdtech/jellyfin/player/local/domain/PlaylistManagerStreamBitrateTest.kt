package dev.jdtech.jellyfin.player.local.domain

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
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.kotlinName
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/** CE (#1016): the bitrates the quality dialog's line is made of, as the queue carries them. */
class PlaylistManagerStreamBitrateTest {
    private val episode = episode()

    @Test
    fun `the original carries the file's bitrate`() {
        val item = playerItem(remote(bitrate = 5_016_764, videoBitrate = 4_883_912))

        assertEquals(5_016_764, item.sourceBitrate)
        assertNull(item.transcodeBitrate)
    }

    @Test
    fun `without the file's bitrate, the video stream's`() {
        val item = playerItem(remote(bitrate = null, videoBitrate = 4_883_912))

        assertEquals(4_883_912, item.sourceBitrate)
    }

    @Test
    fun `a transcode carries the server's bitrate and the file's`() {
        val item =
            playerItem(
                remote(bitrate = 12_042_147, videoBitrate = null)
                    .copy(transcoded = true, transcodeBitrate = 4_000_000),
            )

        assertEquals(12_042_147, item.sourceBitrate)
        assertEquals(4_000_000, item.transcodeBitrate)
    }

    @Test
    fun `a download carries no bitrate`() {
        val item = playerItem(download())

        assertNull(item.streamCap)
        assertNull(item.sourceBitrate)
        assertNull(item.transcodeBitrate)
    }

    private fun playerItem(source: ItemSource): PlayerItem {
        val manager = playlistManager(fakeRepository(listOf(source)))
        return runBlocking { manager.getInitialItem(episode.id, ItemKind.EPISODE) }!!
    }

    private fun fakeRepository(sources: List<ItemSource>) =
        FakeRoles(ItemCatalog::class, SeriesTrackPreferences::class, PlaybackMedia::class) {
            _,
            method,
            _ ->
            when (method.kotlinName) {
                "getEpisode" -> episode
                "getPlaybackSources" -> sources
                else -> null
            }
        }

    private fun remote(bitrate: Int?, videoBitrate: Int?) =
        ItemSource(
            id = "source".toMediaSourceId(),
            name = "Source",
            type = ItemSourceType.REMOTE,
            path = "http://server/video",
            size = 0L,
            mediaStreams = listOf(video(videoBitrate)),
            bitrate = bitrate,
        )

    private fun download() =
        ItemSource(
            id = "source".toMediaSourceId(),
            name = "Source",
            type = ItemSourceType.LOCAL,
            path = "/downloads/Show/S01/S01E01 - Episode.mkv",
            size = 4096L,
            mediaStreams = listOf(video(null)),
            downloadId = 1L,
        )

    private fun video(bitRate: Int?) =
        MediaStream(
            title = "",
            displayTitle = null,
            language = "",
            type = MediaStreamType.VIDEO,
            codec = "h264",
            profile = null,
            isExternal = false,
            path = null,
            channelLayout = null,
            videoRangeType = null,
            height = 1080,
            width = 1920,
            videoDoViTitle = null,
            bitRate = bitRate,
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
}

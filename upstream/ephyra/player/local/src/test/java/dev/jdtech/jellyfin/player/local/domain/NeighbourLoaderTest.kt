package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.application.playback.port.SeriesTrackPreferences
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.Season
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.asItemId
import dev.jdtech.jellyfin.testing.asItemIdOrNull
import dev.jdtech.jellyfin.testing.kotlinName
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.resume
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test

/**
 * CE (#657): the items next to an item reach the player's playlist next to that item, however the
 * user moved through the queue while they were being fetched. A slow server is a request the test
 * holds ([slow]) until it [release]s it.
 */
class NeighbourLoaderTest {
    private val seriesId = UUID.randomUUID().toString().toItemId()
    private val seasonId = UUID.randomUUID().toString().toItemId()
    private val episodes = List(6) { episode(it + 1) }
    private val e1 = episodes[0].id
    private val e2 = episodes[1].id
    private val e3 = episodes[2].id
    private val e4 = episodes[3].id
    private val e5 = episodes[4].id
    private val e6 = episodes[5].id

    /** The next season, there only for the tests that set [seasons]. */
    private val season2Id = UUID.randomUUID().toString().toItemId()
    private val season2 = List(3) { episode(it + 1, season2Id, seasonNumber = 2) }
    private var seasons: List<Season> = emptyList()

    /** Requests to hold, as the method name and the item id it asks about. */
    private val slow = mutableListOf<Pair<String, ItemId>>()

    /** The held requests, oldest first, by the item id they ask about. */
    private val held = mutableListOf<Pair<ItemId, () -> Unit>>()

    private val manager = playlistManager(fakeRepository())
    private val loader = NeighbourLoader(manager)

    @Test
    fun `a next item that arrives after Previous goes after the item it was fetched for`() =
        runBlocking {
            val playlist = startAtThirdEpisode()
            moveTo(playlist, e4)

            slow += "getPlaybackSources" to e5
            val load = launch { loader.load(e4, playlist) }
            awaitHeld(e5)
            // Previous twice while e4's next item is on its way.
            moveTo(playlist, e3)
            moveTo(playlist, e2)
            release(e5)
            load.join()

            assertEquals(listOf(e2, e3, e4, e5), playlist.ids)
        }

    @Test
    fun `a previous item that arrives after Next goes before the item it was fetched for`() =
        runBlocking {
            val playlist = startAtThirdEpisode()
            moveTo(playlist, e2)

            slow += "getPlaybackSources" to e1
            val load = launch { loader.load(e2, playlist) }
            awaitHeld(e1)
            moveTo(playlist, e3)
            release(e1)
            load.join()

            assertEquals(listOf(e1, e2, e3, e4), playlist.ids)
        }

    @Test
    fun `a neighbour fetched twice is queued once`() = runBlocking {
        val playlist = startAtThirdEpisode()
        moveTo(playlist, e4)

        slow += "getPlaybackSources" to e5
        val first = launch { loader.load(e4, playlist) }
        awaitHeld(e5)
        // Back and forth while e5 is on its way: e4 asks for it again.
        moveTo(playlist, e3)
        loader.load(e3, playlist)
        moveTo(playlist, e4)
        slow += "getPlaybackSources" to e5
        val second = launch { loader.load(e4, playlist) }
        awaitHeld(e5, count = 2)
        release(e5)
        release(e5)
        first.join()
        second.join()

        assertEquals(listOf(e2, e3, e4, e5), playlist.ids)
    }

    @Test
    fun `a neighbour of an item that left the playlist is dropped and fetched again later`() =
        runBlocking {
            val playlist = startAtThirdEpisode()
            moveTo(playlist, e4)

            slow += "getPlaybackSources" to e5
            val load = launch { loader.load(e4, playlist) }
            awaitHeld(e5)
            // A jump in the queue (the TV's queue row) replaces the playlist.
            manager.jumpTo(e1)
            playlist.replace(e1)
            manager.setCurrentMediaItemIndex(e1)
            release(e5)
            load.join()
            assertEquals(listOf(e1), playlist.ids)

            // Walking up to e4 again queues e5 after it.
            loader.load(e1, playlist)
            for (id in listOf(e2, e3, e4)) {
                moveTo(playlist, id)
                loader.load(id, playlist)
            }
            assertEquals(listOf(e1, e2, e3, e4, e5), playlist.ids)
        }

    @Test
    fun `the neighbours of an item are its own, not the current item's`() = runBlocking {
        manager.getInitialItem(e3, ItemKind.EPISODE)
        manager.setCurrentMediaItemIndex(e1)

        assertEquals(e2, manager.getPreviousPlayerItem(e3)?.itemId)
        assertEquals(e4, manager.getNextPlayerItem(e3)?.itemId)
    }

    @Test
    fun `in a shuffled series a late next item goes after the item it was fetched for`() =
        runBlocking {
            manager.random = Random(657)
            val first = manager.getInitialItem(seriesId, ItemKind.SERIES, shuffle = true)!!
            val order = listOf(first.itemId) + manager.upcomingItems().map { it.id }
            val playlist = FakePlaylist(listOf(first.itemId))
            manager.setCurrentMediaItemIndex(first.itemId)
            loader.load(first.itemId, playlist)
            assertEquals(order.take(2), playlist.ids)

            moveTo(playlist, order[1])
            // A light queue fetches the episode in full first: that is the slow request.
            slow += "getEpisode" to order[2]
            val load = launch { loader.load(order[1], playlist) }
            awaitHeld(order[2])
            moveTo(playlist, order[0])
            release(order[2])
            load.join()

            assertEquals(order.take(3), playlist.ids)
        }

    @Test
    fun `two overlapping lookups at the season's last episode append the next season once`() =
        runBlocking {
            seasons = listOf(season(seasonId, 1), season(season2Id, 2))
            manager.getInitialItem(e6, ItemKind.EPISODE)
            manager.loadQueue()

            // The first lookup waits on the server for the seasons; the user leaves e6 and comes
            // back, and e6 asks again.
            slow += "getSeasons" to seriesId
            val first = launch { manager.getNextPlayerItem(e6) }
            awaitHeld(seriesId)
            val second = launch { manager.getNextPlayerItem(e6) }
            repeat(10) { yield() }
            release(seriesId)
            first.join()
            second.join()

            manager.setCurrentMediaItemIndex(e6)
            assertEquals(season2.map { it.id }, manager.upcomingItems().map { it.id })
        }

    @Test
    fun `same item jump stops old loader before its second lookup`() = runBlocking {
        manager.getInitialItem(e3, ItemKind.EPISODE)
        val playlist = FakePlaylist(listOf(e3))
        slow += "getPlaybackSources" to e2
        val old = launch { loader.load(e3, playlist) }
        awaitHeld(e2)
        manager.jumpTo(e3)
        playlist.replace(e3)
        release(e2)
        old.join()
        assertEquals(listOf(e3), playlist.ids)
        loader.load(e3, playlist)
        assertEquals(listOf(e2, e3, e4), playlist.ids)
    }

    @Test
    fun `closed session cannot receive deferred neighbour or start another lookup`() = runBlocking {
        manager.getInitialItem(e3, ItemKind.EPISODE)
        val playlist = FakePlaylist(listOf(e3))
        var owned = true
        slow += "getPlaybackSources" to e2
        val old = launch { loader.load(e3, playlist, sessionOwned = { owned }) }
        awaitHeld(e2)
        owned = false
        release(e2)
        old.join()
        assertEquals(listOf(e3), playlist.ids)
        assertEquals(e4, manager.getNextPlayerItem(e3)?.itemId)
    }

    /** e3 playing, with e2 and e4 queued around it. */
    private suspend fun startAtThirdEpisode(): FakePlaylist {
        manager.getInitialItem(e3, ItemKind.EPISODE)
        val playlist = FakePlaylist(listOf(e3))
        manager.setCurrentMediaItemIndex(e3)
        loader.load(e3, playlist)
        assertEquals(listOf(e2, e3, e4), playlist.ids)
        return playlist
    }

    /** What the player view model does when the player moves to [id]. */
    private fun moveTo(playlist: FakePlaylist, id: ItemId) {
        playlist.current = playlist.ids.indexOf(id)
        manager.setCurrentMediaItemIndex(id)
    }

    private suspend fun awaitHeld(id: ItemId, count: Int = 1) {
        repeat(1000) {
            if (held.count { it.first == id } >= count) return
            yield()
        }
        error("No request for $id was held")
    }

    private fun release(id: ItemId) {
        val request = held.first { it.first == id }
        held.remove(request)
        request.second()
    }

    /** The player's playlist, by item id, and the index it plays. */
    private class FakePlaylist(start: List<ItemId>) : NeighbourLoader.Playlist {
        val ids = start.toMutableList()
        var current = 0

        override fun itemIds(): List<ItemId> = ids.toList()

        override fun insert(index: Int, item: PlayerItem) {
            ids.add(index, item.itemId)
            if (index <= current) current++
        }

        fun replace(id: ItemId) {
            ids.clear()
            ids.add(id)
            current = 0
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun fakeRepository() =
        FakeRoles(ItemCatalog::class, SeriesTrackPreferences::class, PlaybackMedia::class) {
            _,
            method,
            args ->
            val answer: Any =
                when (method.kotlinName) {
                    "getEpisode" -> episodes.first { it.id == args[0].asItemIdOrNull() }
                    // A whole series (shuffle) or the season.
                    "getEpisodes" ->
                        if (args[1].asItemIdOrNull() == season2Id) season2 else episodes
                    "getSeasons" -> seasons
                    "getPlaybackSources" -> listOf(source())
                    else -> error("Unexpected call to ${method.kotlinName}")
                }
            val request = method.kotlinName to args?.getOrNull(0).asItemIdOrNull()
            if (request in slow) {
                slow.remove(request)
                val continuation = args.last() as Continuation<Any?>
                held += (args[0].asItemId()) to { continuation.intercepted().resume(answer) }
                COROUTINE_SUSPENDED
            } else {
                answer
            }
        }

    private fun episode(number: Int, season: ItemId = seasonId, seasonNumber: Int = 1) =
        Episode(
            id = UUID.randomUUID().toString().toItemId(),
            name = "Episode $number",
            originalTitle = null,
            overview = "",
            indexNumber = number,
            indexNumberEnd = null,
            parentIndexNumber = seasonNumber,
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = false,
            runtimeTicks = 0L,
            playbackPositionTicks = 0L,
            premiereDate = null,
            seriesId = seriesId,
            seriesName = "Show",
            seasonId = season,
            seasonName = "Season $seasonNumber",
            communityRating = null,
            people = emptyList(),
            missing = false,
            images = ItemImages(),
            chapters = emptyList(),
            trickplayInfo = null,
        )

    private fun season(id: ItemId, number: Int) =
        Season(
            id = id,
            name = "Season $number",
            seriesId = seriesId,
            seriesName = "Show",
            originalTitle = null,
            overview = "",
            sources = emptyList(),
            indexNumber = number,
            episodes = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = false,
            unplayedItemCount = null,
            images = ItemImages(),
        )

    private fun source() =
        ItemSource(
            id = "source".toMediaSourceId(),
            name = "Source",
            type = ItemSourceType.REMOTE,
            path = "http://server/video",
            size = 0L,
            mediaStreams = emptyList(),
        )
}

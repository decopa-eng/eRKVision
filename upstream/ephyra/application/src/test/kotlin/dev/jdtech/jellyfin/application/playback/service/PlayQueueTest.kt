package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.log.port.AppLog
import dev.jdtech.jellyfin.application.playback.port.PlaybackMedia
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.ItemImages
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.ItemSourceType
import dev.jdtech.jellyfin.domain.catalog.model.Movie
import dev.jdtech.jellyfin.domain.catalog.model.Season
import dev.jdtech.jellyfin.domain.common.model.toItemId
import dev.jdtech.jellyfin.domain.common.model.toMediaSourceId
import dev.jdtech.jellyfin.testing.FakeRoles
import dev.jdtech.jellyfin.testing.asItemIdOrNull
import dev.jdtech.jellyfin.testing.kotlinName
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test

/**
 * #970 (step 17): the play queue. The episode list is fetched after the first item, not before it
 * (moved from `PlaylistManagerQueueTest` in `player/local`), and the rules that were pinned on
 * `PlaylistManager` before the move (commit ee4801e31): which items are handed out and when again,
 * a jump, an item that is not queued, a failed episode list, where an item starts, and how a series
 * without next up or a kind without a queue starts.
 */
class PlayQueueTest {
    private val seriesId = UUID.randomUUID().toString().toItemId()
    private val season1 = season(1)
    private val season2 = season(2)
    private val first = episode(season1, 1)
    private val second = episode(season1, 2)
    private val third = episode(season1, 3)
    private val nextSeason = episode(season2, 1)
    private val movie = movie()
    private val calls = mutableListOf<String>()
    private var heldMethod: String? = null
    private var releaseHeld: (() -> Unit)? = null

    private var seasons = listOf(season1)
    private var nextUp = emptyList<Episode>()
    private var episodeListFailures = 0
    private var seasonsFailure: Exception? = null
    private val errors = mutableListOf<Throwable>()
    private val log =
        object : AppLog {
            override fun debug(message: String) = Unit

            override fun warn(error: Throwable?, message: String) = Unit

            override fun error(error: Throwable, message: String?) {
                errors += error
            }
        }

    // The episode list is fetched after the first item (PlaylistManagerQueueTest).

    @Test
    fun `the first episode is returned without fetching the season`() = runBlocking {
        val start = queue().startWith(first.id, ItemKind.EPISODE)

        assertNotNull(start)
        assertEquals(first.id, start.item.id)
        assertEquals(false, "getEpisodes" in calls)
    }

    @Test
    fun `loading the queue fills in the upcoming episodes once`() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()
        queue.loadQueue()

        assertEquals(listOf(second.id, third.id), queue.upcomingItems().map { it.id })
        assertEquals(1, calls.count { it == "getEpisodes" })
    }

    @Test
    fun `the next item waits for the queue`() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)

        assertEquals(second.id, queue.nextItem()?.id)
    }

    // The rules pinned on PlaylistManager before the move (ee4801e31).

    @Test
    fun `a movie has no previous or next item`() = runBlocking {
        val queue = queue()
        queue.startWith(movie.id, ItemKind.MOVIE)

        assertNull(queue.nextItem())
        assertNull(queue.previousItem())
        assertEquals(emptyList(), queue.upcomingItems())
    }

    @Test
    fun `the first episode has no previous item`() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)

        assertNull(queue.previousItem())
    }

    @Test
    fun `a neighbour is handed out once`() = runBlocking {
        val queue = queue()
        queue.startWith(second.id, ItemKind.EPISODE)

        assertEquals(third.id, queue.nextItem()?.id)
        assertNull(queue.nextItem(), "the next item again")
        assertEquals(first.id, queue.previousItem()?.id)
        assertNull(queue.previousItem(), "the previous item again")
    }

    @Test
    fun `the item that started the queue is not handed out as a neighbour`() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.nextItem()
        queue.setCurrent(second.id)

        assertNull(queue.previousItem())
    }

    @Test
    fun `a forgotten neighbour is handed out again`() = runBlocking {
        val queue = queue()
        queue.startWith(second.id, ItemKind.EPISODE)
        queue.nextItem()

        queue.forget(third.id)

        assertEquals(third.id, queue.nextItem()?.id)
    }

    @Test
    fun `a neighbour whose stream failed is handed out on the next lookup`() = runBlocking {
        val queue = queue()
        queue.startWith(second.id, ItemKind.EPISODE)

        assertNull(queue.next<Episode> { error("sources failed") }, "the failed lookup")
        assertEquals(third.id, queue.nextItem()?.id)
    }

    @Test
    fun `a cancelled next conversion propagates without logging and can be retried`() =
        runBlocking {
            val queue = queue()
            queue.startWith(second.id, ItemKind.EPISODE)
            val cancelled = CancellationException("next conversion cancelled")

            assertSame(
                cancelled,
                assertFailsWith<CancellationException> { queue.next<Episode> { throw cancelled } },
            )

            assertEquals(emptyList(), errors)
            assertEquals(third.id, queue.nextItem()?.id)
        }

    @Test
    fun `a cancelled previous conversion propagates without logging and can be retried`() =
        runBlocking {
            val queue = queue()
            queue.startWith(second.id, ItemKind.EPISODE)
            val cancelled = CancellationException("previous conversion cancelled")

            assertSame(
                cancelled,
                assertFailsWith<CancellationException> {
                    queue.previous<Episode> { throw cancelled }
                },
            )

            assertEquals(emptyList(), errors)
            assertEquals(first.id, queue.previousItem()?.id)
        }

    @Test
    fun `a cancelled next season lookup propagates without logging and can be retried`() =
        runBlocking {
            seasons = listOf(season1, season2)
            val queue = queue()
            queue.startWith(third.id, ItemKind.EPISODE)
            val cancelled = CancellationException("next season cancelled")
            seasonsFailure = cancelled

            assertSame(cancelled, assertFailsWith<CancellationException> { queue.nextItem() })

            assertEquals(emptyList(), errors)
            assertEquals(emptyList(), queue.upcomingItems())
            seasonsFailure = null
            assertEquals(nextSeason.id, queue.nextItem()?.id)
        }

    @Test
    fun `the neighbours of an item that is not queued are none`() = runBlocking {
        val queue = queue()
        queue.startWith(second.id, ItemKind.EPISODE)

        assertNull(queue.nextItem(movie.id))
        assertNull(queue.previousItem(movie.id))
        assertEquals(0, calls.count { it == "getSeasons" })
    }

    @Test
    fun `a jump starts the item over and hands out its neighbours again`() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.nextItem()

        val jumped = queue.jumpToItem(third.id)

        assertEquals(third.id, jumped?.id)
        assertEquals(emptyList(), queue.upcomingItems())
        assertEquals(second.id, queue.previousItem()?.id)
    }

    @Test
    fun `a jump to an item that is not queued is nothing`() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()

        assertNull(queue.jumpToItem(movie.id))
        assertEquals(listOf(second.id, third.id), queue.upcomingItems().map { it.id })
    }

    @Test
    fun `nothing is upcoming while the current item is not queued`() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()

        queue.setCurrent(movie.id)

        assertEquals(emptyList(), queue.upcomingItems())
    }

    @Test
    fun `an item that is not queued is not asked for again on a switch`() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        var converted = false

        assertNull(queue.again(movie.id) { converted = true })
        assertEquals(false, converted)
    }

    @Test
    fun `a failed episode list leaves the playing item alone and is asked for again`() =
        runBlocking {
            episodeListFailures = 1
            val queue = queue()
            queue.startWith(first.id, ItemKind.EPISODE)

            queue.loadQueue()
            assertEquals(emptyList(), queue.upcomingItems())

            queue.loadQueue()
            assertEquals(listOf(second.id, third.id), queue.upcomingItems().map { it.id })
        }

    @Test
    fun `an item starts at its resume position, or at 0 from the beginning`() = runBlocking {
        val resumed = first.copy(playbackPositionTicks = 50_000_000L)
        val queue = queue(episodeOverride = resumed)

        assertEquals(5_000L, queue.startWith(first.id, ItemKind.EPISODE)?.positionMs)
        assertEquals(
            0L,
            queue.startWith(first.id, ItemKind.EPISODE, startFromBeginning = true)?.positionMs,
        )
        assertEquals(1_000L, queue.startWith(movie.id, ItemKind.MOVIE)?.positionMs)
    }

    @Test
    fun `a series without next up starts with its first season's first episode`() = runBlocking {
        seasons = listOf(season1, season2)
        val queue = queue()

        val start = queue.startWith(seriesId, ItemKind.SERIES)

        assertEquals(first.id, start?.item?.id)
        assertNull(start?.sources, "its sources are asked for afterwards, not with the item")
        assertEquals(listOf(second.id, third.id), queue.upcomingItems().map { it.id })
    }

    @Test
    fun `a series with next up starts there and loads its season afterwards`() = runBlocking {
        nextUp = listOf(second)
        val queue = queue()

        val start = queue.startWith(seriesId, ItemKind.SERIES)

        assertEquals(second.id, start?.item?.id)
        assertEquals(emptyList(), queue.upcomingItems())
        queue.loadQueue()
        assertEquals(listOf(third.id), queue.upcomingItems().map { it.id })
    }

    @Test
    fun `a series without seasons, or a kind that has no queue, starts nothing`() = runBlocking {
        seasons = emptyList()
        val queue = queue()

        assertNull(queue.startWith(seriesId, ItemKind.SERIES))
        assertNull(queue.startWith(seriesId, ItemKind.BOX_SET))
    }

    @Test
    fun `a shuffled season does not go on with the next season`() = runBlocking {
        seasons = listOf(season1, season2)
        val queue = queue()
        queue.startWith(season1.id, ItemKind.SEASON, shuffle = true)
        val ids = listOf(first.id, second.id, third.id)
        var current = queue.upcomingItems().let { ids - it.map { item -> item.id }.toSet() }[0]

        repeat(2) {
            queue.setCurrent(current)
            current = queue.nextItem()!!.id
        }
        queue.setCurrent(current)

        assertNull(queue.nextItem())
        assertEquals(0, calls.count { it == "getSeasons" })
    }

    // The start position the player uses (VM initializePlayer before step 17).

    @Test
    fun `the player starts at its saved position, else where the queue said`() {
        assertEquals(7_000L, PlayQueue.startPositionMs(savedMs = 7_000L, itemMs = 5_000L))
        assertEquals(5_000L, PlayQueue.startPositionMs(savedMs = 0L, itemMs = 5_000L))
        assertEquals(0L, PlayQueue.startPositionMs(savedMs = 0L, itemMs = 0L))
        assertNull(PlayQueue.startPositionMs(savedMs = 0L, itemMs = null))
        assertEquals(7_000L, PlayQueue.startPositionMs(savedMs = 7_000L, itemMs = null))
    }


    @Test fun newerStartWinsEvenWhenOldConversionReturnsLast() = runBlocking {
        val queue = queue()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val old = async {
            queue.start(first.id, ItemKind.EPISODE) {
                entered.complete(Unit)
                resume.await()
                it
            }
        }
        entered.await()
        assertEquals(movie.id, queue.startWith(movie.id, ItemKind.MOVIE)?.item?.id)
        resume.complete(Unit)
        assertNull(old.await())
        assertNull(queue.nextItem())
        assertEquals(emptyList(), queue.upcomingItems())
    }

    @Test fun failedReplacementPreservesAdmittedQueueAndSuccessfulStartResetsOwnership() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        assertEquals(second.id, queue.nextItem()?.id)
        assertFailsWith<IllegalStateException> {
            queue.start(movie.id, ItemKind.MOVIE) { error("conversion failed") }
        }
        assertEquals(listOf(second.id, third.id), queue.upcomingItems().map { it.id })
        assertNull(queue.nextItem())
        queue.startWith(first.id, ItemKind.EPISODE)
        assertEquals(second.id, queue.nextItem()?.id)
    }

    @Test fun oldEpisodeListCannotReplaceNewMovieQueue() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        heldMethod = "getEpisodes"
        val old = launch { queue.loadQueue() }
        awaitHeld()
        queue.startWith(movie.id, ItemKind.MOVIE)
        resumeHeld()
        old.join()
        assertEquals(emptyList(), queue.upcomingItems())
        assertNull(queue.jumpToItem(first.id))
        assertNull(queue.nextItem())
    }

    @Test fun oldNextSeasonCannotAppendToReplacementQueue() = runBlocking {
        seasons = listOf(season1, season2)
        val queue = queue()
        queue.startWith(third.id, ItemKind.EPISODE)
        heldMethod = "getSeasons"
        val old = async { queue.nextItem(third.id) }
        awaitHeld()
        queue.startWith(movie.id, ItemKind.MOVIE)
        resumeHeld()
        assertNull(old.await())
        assertEquals(emptyList(), queue.upcomingItems())
        assertNull(queue.jumpToItem(nextSeason.id))
    }

    @Test fun oldNeighbourConversionCannotReserveItemInNewQueue() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val old = async {
            queue.next {
                entered.complete(Unit)
                resume.await()
                it
            }
        }
        entered.await()
        queue.startWith(first.id, ItemKind.EPISODE)
        resume.complete(Unit)
        assertNull(old.await())
        assertEquals(second.id, queue.nextItem()?.id)
    }

    @Test fun oldJumpAndRecreationCannotChangeReplacementQueue() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()
        val enteredJump = CompletableDeferred<Unit>()
        val enteredAgain = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val jump = async {
            queue.jumpTo(third.id) {
                enteredJump.complete(Unit)
                resume.await()
                it
            }
        }
        val again = async {
            queue.again(second.id) {
                enteredAgain.complete(Unit)
                resume.await()
                it
            }
        }
        enteredJump.await()
        enteredAgain.await()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()
        resume.complete(Unit)
        assertNull(jump.await())
        assertNull(again.await())
        assertEquals(listOf(second.id, third.id), queue.upcomingItems().map { it.id })
        assertEquals(second.id, queue.nextItem()?.id)
    }

    @Test fun jumpRecalculatesIndexWhenDeferredSeasonListArrives() = runBlocking {
        val queue = queue()
        queue.startWith(third.id, ItemKind.EPISODE)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val jump = async {
            queue.jumpTo(third.id) {
                entered.complete(Unit)
                resume.await()
                it
            }
        }
        entered.await()
        queue.loadQueue()
        resume.complete(Unit)
        assertEquals(third.id, jump.await()?.id)
        assertEquals(emptyList(), queue.upcomingItems())
        assertEquals(second.id, queue.previousItem()?.id)
    }

    @Test fun newerJumpWinsWithinSameQueueWhenOlderConversionReturnsLast() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val old = async {
            queue.jumpTo(third.id) {
                entered.complete(Unit)
                resume.await()
                it
            }
        }
        entered.await()
        assertEquals(second.id, queue.jumpToItem(second.id)?.id)
        resume.complete(Unit)
        assertNull(old.await())
        assertEquals(listOf(third.id), queue.upcomingItems().map { it.id })
        assertEquals(third.id, queue.nextItem()?.id)
    }

    @Test fun newerFailedJumpLeavesCurrentQueueAndSupersedesOlderJump() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val old = async {
            queue.jumpTo(third.id) {
                entered.complete(Unit)
                resume.await()
                it
            }
        }
        entered.await()
        assertFailsWith<IllegalStateException> {
            queue.jumpTo(second.id) { error("conversion failed") }
        }
        resume.complete(Unit)
        assertNull(old.await())
        assertEquals(listOf(second.id, third.id), queue.upcomingItems().map { it.id })
    }

    @Test fun validJumpSupersedesPendingStartBeforeItCanReplaceQueue() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val old = async {
            queue.start(movie.id, ItemKind.MOVIE) {
                entered.complete(Unit)
                resume.await()
                it
            }
        }
        entered.await()
        assertEquals(second.id, queue.jumpToItem(second.id)?.id)
        resume.complete(Unit)
        assertNull(old.await())
        assertEquals(listOf(third.id), queue.upcomingItems().map { it.id })
    }

    @Test fun sameItemJumpRetiresPendingNeighbourAndRecreationReservations() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()
        val generation = queue.ownershipGeneration
        val enteredNext = CompletableDeferred<Unit>()
        val enteredAgain = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val next = async {
            queue.next(first.id) { enteredNext.complete(Unit); resume.await(); it }
        }
        val again = async {
            queue.again(second.id) { enteredAgain.complete(Unit); resume.await(); it }
        }
        enteredNext.await()
        enteredAgain.await()
        assertEquals(first.id, queue.jumpToItem(first.id)?.id)
        assertEquals(generation + 1, queue.ownershipGeneration)
        resume.complete(Unit)
        assertNull(next.await())
        assertNull(again.await())
        assertEquals(second.id, queue.nextItem()?.id)
    }

    @Test fun failedJumpPreservesAdmittedNeighbourOwnership() = runBlocking {
        val queue = queue()
        queue.startWith(first.id, ItemKind.EPISODE)
        queue.loadQueue()
        val generation = queue.ownershipGeneration
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val next = async { queue.next(first.id) { entered.complete(Unit); resume.await(); it } }
        entered.await()
        assertFailsWith<IllegalStateException> { queue.jumpTo(first.id) { error("conversion failed") } }
        assertEquals(generation, queue.ownershipGeneration)
        resume.complete(Unit)
        assertEquals(second.id, next.await()?.id)
        assertNull(queue.nextItem())
    }

    private suspend fun awaitHeld() {
        repeat(1000) {
            if (releaseHeld != null) return
            yield()
        }
        error("No held catalog request")
    }

    private fun resumeHeld() {
        val release = checkNotNull(releaseHeld)
        releaseHeld = null
        release()
    }

    private fun queue(episodeOverride: Episode? = null): PlayQueue {
        val all = listOf(first, second, third, nextSeason)
        val episodes = { id: Any? ->
            all.first { it.id == id.asItemIdOrNull() }
                .let { if (it.id == episodeOverride?.id) episodeOverride else it }
        }
        val repository =
            FakeRoles(ItemCatalog::class, PlaybackMedia::class) { _, method, args ->
                calls += method.kotlinName
                val answer = when (method.kotlinName) {
                    "getMovie" -> movie
                    "getEpisode" -> episodes(args[0])
                    "getSeason" ->
                        listOf(season1, season2).first { it.id == args[0].asItemIdOrNull() }
                    "getSeasons" -> {
                        seasonsFailure?.let { throw it }
                        seasons
                    }
                    "getNextUp" -> nextUp
                    "getEpisodes" -> {
                        if (episodeListFailures > 0) {
                            episodeListFailures--
                            error("episode list failed")
                        }
                        when (args[1].asItemIdOrNull()) {
                            season1.id -> listOf(first, second, third)
                            season2.id -> listOf(nextSeason)
                            else -> all
                        }
                    }
                    "getPlaybackSources" -> listOf(source())
                    else -> error("Unexpected call to ${method.kotlinName}")
                }
                if (heldMethod == method.kotlinName) {
                    heldMethod = null
                    @Suppress("UNCHECKED_CAST")
                    val continuation = args.last() as Continuation<Any?>
                    releaseHeld = { continuation.intercepted().resume(answer) }
                    COROUTINE_SUSPENDED
                } else answer
            }
        return playQueue(repository, log)
    }

    private fun season(number: Int) =
        Season(
            id = UUID.randomUUID().toString().toItemId(),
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

    private fun episode(season: Season, number: Int) =
        Episode(
            id = UUID.randomUUID().toString().toItemId(),
            name = "Episode $number",
            originalTitle = null,
            overview = "",
            indexNumber = number,
            indexNumberEnd = null,
            parentIndexNumber = season.indexNumber,
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = false,
            runtimeTicks = 100_000_000L,
            playbackPositionTicks = 0L,
            premiereDate = null,
            seriesId = seriesId,
            seriesName = "Show",
            seasonId = season.id,
            seasonName = season.name,
            communityRating = null,
            people = emptyList(),
            missing = false,
            images = ItemImages(),
            chapters = emptyList(),
            trickplayInfo = null,
        )

    private fun movie() =
        Movie(
            id = UUID.randomUUID().toString().toItemId(),
            name = "Movie",
            originalTitle = null,
            overview = "",
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = false,
            runtimeTicks = 100_000_000L,
            playbackPositionTicks = 10_000_000L,
            premiereDate = null,
            people = emptyList(),
            genres = emptyList(),
            communityRating = null,
            officialRating = null,
            status = "",
            productionYear = null,
            endDate = null,
            trailer = null,
            images = ItemImages(),
            chapters = emptyList(),
            trickplayInfo = null,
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

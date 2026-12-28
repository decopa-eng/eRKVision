package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.application.catalog.port.ItemCatalog
import dev.jdtech.jellyfin.application.log.port.AppLog
import dev.jdtech.jellyfin.domain.catalog.model.Episode
import dev.jdtech.jellyfin.domain.catalog.model.EpisodeField
import dev.jdtech.jellyfin.domain.catalog.model.Item
import dev.jdtech.jellyfin.domain.catalog.model.ItemKind
import dev.jdtech.jellyfin.domain.catalog.model.ItemSource
import dev.jdtech.jellyfin.domain.catalog.model.Movie
import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.MediaSourceId
import dev.jdtech.jellyfin.domain.common.rule.Ticks
import dev.jdtech.jellyfin.domain.playback.model.PlaybackTarget
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The first item of a queue, as [PlayQueue.start] found it: where it starts ([positionMs]), the cap
 * of the network in use when it was asked for ([maxBitrate], #837), and its sources when they were
 * asked for next to the item itself ([sources]; null for a season, a series without next up and a
 * shuffled series, whose first item is resolved afterwards).
 */
class QueueStart(
    val item: Item,
    val positionMs: Long,
    val sources: List<ItemSource>?,
    val maxBitrate: Int,
)

/**
 * #970 (step 17): the play queue, for the local player and Cast. It holds the items of what the
 * user started (a movie, an episode with its season, a season, a series from its next-up episode, a
 * shuffle), which one plays, and which items it has handed out, and answers the previous and the
 * next item, going on with the next season at the end of one.
 *
 * It hands out items. What a player makes of one (the local player's `PlayerItem`, which resolves
 * its stream) is the `convert` function of each operation, which runs where it ran before the move:
 * an item counts as handed out only once its conversion succeeded. A neighbour is handed out once,
 * until it is forgotten ([forget]) or a jump starts the queue over ([jumpTo]).
 *
 * One per thing the user started. Not thread safe: its callers call it from the main thread, and
 * the port calls suspend there. [loadQueue] and the next season each take a lock of their own,
 * because two lookups can overlap while the server answers (#657).
 */
class PlayQueue(
    private val catalog: ItemCatalog,
    private val resolvePlayback: ResolvePlayback,
    private val log: AppLog,
) {
    private var startItem: Item? = null
    private var items: List<Item> = emptyList()
    private var navigationRequest = 0L
    private var generation = 0L
    /** Ownership of the admitted player playlist; ordinary next/previous playback does not advance it. */
    val ownershipGeneration: Long get() = generation

    /** CE (#638): the order of a shuffle; tests set a seeded one. */
    var random: Random = Random.Default

    /** CE (#638): a queue in random order does not go on with the next season at its end. */
    private var shuffled = false

    /**
     * CE (#638): the queue was fetched without trickplay and chapters (a whole series is too slow
     * with them), so each item is fetched in full when it is about to play.
     */
    private var lightQueue = false

    /** CE (#638): the items of a light queue that have been fetched in full. */
    private val fetchedInFull = mutableSetOf<ItemId>()

    /** The items handed out, which a neighbour lookup does not hand out again. */
    private val handedOut = mutableListOf<ItemId>()
    private var currentItemIndex: Int = 0

    private var currentItemId: ItemId? = null

    /**
     * Fetches the full episode list for the queue. Set when the first item could start playing
     * without it (an episode already knows its season); run by [loadQueue].
     */
    private var queueLoader: (suspend () -> List<Item>)? = null
    private val queueMutex = Mutex()

    /** CE (#657): one [appendNextSeason] at a time; see [next]. */
    private val nextSeasonMutex = Mutex()

    private suspend fun fetchEpisodes(seriesId: ItemId, seasonId: ItemId): List<Episode> =
        catalog
            .getEpisodes(
                seriesId = seriesId,
                seasonId = seasonId,
                fields = setOf(EpisodeField.CHAPTERS, EpisodeField.TRICKPLAY),
            )
            .filter { !it.missing }

    /**
     * CE (#594): [partial] as the server has it in full, with its trickplay and chapters. If that
     * fails, [partial] itself: playback without thumbnails is better than none.
     */
    private suspend fun fullEpisode(partial: Episode): Episode =
        try {
            catalog.getEpisode(partial.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e, "Failed to retrieve episode ${partial.id}")
            partial
        }

    /**
     * Builds the queue of [itemId], a [itemKind], and returns its first item as [convert] makes it,
     * or null when there is nothing to play. For a movie or episode, the item and its playback
     * sources are fetched concurrently, and the episode list for the queue is not fetched at all:
     * call [loadQueue] after the player is prepared (the neighbour lookups also wait for it).
     *
     * The item starts at its resume position, or at 0 when [startFromBeginning] or [shuffle] is
     * set. A failure of [convert] is the caller's.
     */
    suspend fun <T : Any> start(
        itemId: ItemId,
        itemKind: ItemKind,
        mediaSourceId: MediaSourceId? = null,
        startFromBeginning: Boolean = false,
        shuffle: Boolean = false,
        target: PlaybackTarget.LocalPlayer = resolvePlayback.localTarget(),
        convert: suspend (QueueStart) -> T,
    ): T? {
        log.debug("Retrieving initial player item")

        // Stage the entire replacement locally. A failed or superseded start must not
        // overwrite the currently admitted queue or its handed-out ownership.
        val request = ++navigationRequest
        var nextItems: List<Item> = emptyList()
        var nextLoader: (suspend () -> List<Item>)? = null
        var nextLightQueue = false
        val nextFetchedInFull = mutableSetOf<ItemId>()
        // Playback sources fetched while the item itself was still loading.
        var prefetchedSources: List<ItemSource>? = null
        // CE (#837): the cap of the network in use now, read once for the sources and the item.
        val maxBitrate = resolvePlayback.maxBitrateSetting()

        val initialItem =
            when (itemKind) {
                ItemKind.MOVIE -> {
                    val (movie, sources) =
                        coroutineScope {
                            val movie = async { catalog.getMovie(itemId) }
                            val sources = async {
                                resolvePlayback.sources(
                                    itemId,
                                    mediaSourceId,
                                    maxBitrate = maxBitrate,
                                    target = target,
                                )
                            }
                            movie.await() to sources.await()
                        }
                    prefetchedSources = sources

                    nextItems = listOf(movie)
                    movie
                }
                ItemKind.SERIES -> {
                    if (shuffle) {
                        // CE (#638): the whole series in one request, without trickplay and
                        // chapters: 578 episodes take 0.4 s that way, and over 10 s one season at
                        // a time with them. Specials are left out, unless the series has nothing
                        // else.
                        val all =
                            catalog.getEpisodes(seriesId = itemId, seasonId = null).filter {
                                !it.missing
                            }
                        val episodes =
                            all.filter { it.parentIndexNumber != 0 }
                                .ifEmpty { all }
                                .shuffled(random)

                        if (episodes.isEmpty()) {
                            return null
                        }

                        nextLightQueue = true
                        val episode = fullEpisode(episodes.first())
                        nextFetchedInFull += episode.id
                        nextItems = listOf(episode) + episodes.drop(1)
                        episode
                    } else {
                        val nextUpEpisode = catalog.getNextUp(itemId).firstOrNull()

                        if (nextUpEpisode != null) {
                            // CE (#594): next-up answers without trickplay and chapters (Home's
                            // rows do not need them), so the episode itself is fetched, next to its
                            // sources. The season's list only fills the queue.
                            val (episode, sources) =
                                coroutineScope {
                                    val episode = async { fullEpisode(nextUpEpisode) }
                                    val sources = async {
                                        resolvePlayback.sources(
                                            nextUpEpisode.id,
                                            mediaSourceId,
                                            maxBitrate = maxBitrate,
                                            target = target,
                                        )
                                    }
                                    episode.await() to sources.await()
                                }
                            prefetchedSources = sources
                            val seasonId = episode.seasonId
                            nextItems = listOf(episode)
                            nextLoader = { fetchEpisodes(itemId, seasonId) }
                            episode
                        } else {
                            val seasons = catalog.getSeasons(itemId)
                            if (seasons.isEmpty()) {
                                return null
                            }

                            val episodes = fetchEpisodes(itemId, seasons.first().id)
                            if (episodes.isEmpty()) {
                                return null
                            }

                            nextItems = episodes
                            episodes.first()
                        }
                    }
                }
                ItemKind.SEASON -> {
                    val season = catalog.getSeason(itemId)
                    // CE (#638): shuffle a single season too, not only a whole series.
                    val inOrder = fetchEpisodes(season.seriesId, season.id)
                    val episodes = if (shuffle) inOrder.shuffled(random) else inOrder

                    if (episodes.isEmpty()) {
                        return null
                    }

                    val episode = episodes.first()

                    nextItems = episodes
                    episode
                }
                ItemKind.EPISODE -> {
                    val (episode, sources) =
                        coroutineScope {
                            val episode = async { catalog.getEpisode(itemId) }
                            val sources = async {
                                resolvePlayback.sources(
                                    itemId,
                                    mediaSourceId,
                                    maxBitrate = maxBitrate,
                                    target = target,
                                )
                            }
                            episode.await() to sources.await()
                        }
                    prefetchedSources = sources

                    nextItems = listOf(episode)
                    nextLoader = { fetchEpisodes(episode.seriesId, episode.seasonId) }
                    episode
                }
                else -> null
            }

        if (initialItem == null) {
            return null
        }

        if (request != navigationRequest) return null
        currentCoroutineContext().ensureActive()
        val playbackPosition =
            if (shuffle || startFromBeginning) 0L
            else Ticks.toMilliseconds(initialItem.playbackPositionTicks)
        val converted =
            convert(QueueStart(initialItem, playbackPosition, prefetchedSources, maxBitrate))
        currentCoroutineContext().ensureActive()
        if (request != navigationRequest) return null
        generation++
        startItem = initialItem
        items = nextItems
        queueLoader = nextLoader
        shuffled = shuffle
        lightQueue = nextLightQueue
        fetchedInFull.clear()
        fetchedInFull.addAll(nextFetchedInFull)
        currentItemId = initialItem.id
        currentItemIndex = items.indexOfFirst { it.id == initialItem.id }
        handedOut.clear()
        handedOut.add(initialItem.id)

        return converted
    }

    /**
     * Fetches the episode list that [start] left out, so the queue (previous and next episodes)
     * works. Safe to call any number of times, also concurrently: it loads once. A failure leaves
     * the queue as just the playing item, and the next call tries again.
     */
    suspend fun loadQueue() {
        val expected = generation
        queueMutex.withLock {
            if (expected != generation) return
            val loader = queueLoader ?: return
            try {
                val episodes = loader()
                currentCoroutineContext().ensureActive()
                if (expected != generation) return
                items = episodes
                currentItemIndex = items.indexOfFirst { it.id == currentItemId }
                queueLoader = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(e, "Failed to retrieve the episode queue")
            }
        }
    }

    /**
     * The item before [itemId] in the queue, the current item by default, as [convert] makes it, or
     * `null` when it has none, it was handed out already, or [convert] failed (logged; the next
     * lookup tries again). Only the episodes of a series have neighbours. CE (#657): the caller
     * names the item, as the current one can change while this is fetched.
     */
    suspend fun <T : Any> previous(itemId: ItemId? = null, convert: suspend (Item) -> T): T? {
        log.debug("Retrieving previous player item")
        val expected = generation
        loadQueue()
        if (expected != generation) return null
        val index = queueIndex(itemId)
        val itemIndex = index - 1
        return when (startItem) {
            is Movie -> null
            is Episode -> {
                if (index <= 0) {
                    null
                } else {
                    neighbour(items[itemIndex], convert, "previous")
                }
            }
            else -> null
        }
    }

    /**
     * The item after [itemId], as [previous] is the item before it. At the end of a season the next
     * season with episodes is added first, unless the queue is shuffled or the season is the
     * specials (season 0).
     */
    suspend fun <T : Any> next(itemId: ItemId? = null, convert: suspend (Item) -> T): T? {
        log.debug("Retrieving next player item")
        val expected = generation
        loadQueue()
        if (expected != generation) return null
        val anchor = itemId ?: currentItemId
        val index = queueIndex(anchor)
        val itemIndex = index + 1
        return when (startItem) {
            is Movie -> null
            is Episode -> {
                if (index >= 0 && index == items.lastIndex && !shuffled) {
                    // CE (#657): two lookups for the last episode can overlap (the user left
                    // it and came back while the first waited on the server). The second
                    // checks again once the first is done, so the season goes in once.
                    nextSeasonMutex.withLock {
                        if (expected == generation && queueIndex(anchor) == items.lastIndex) appendNextSeason()
                    }
                }
                if (expected != generation) return null

                if (index < 0 || index == items.lastIndex) {
                    null
                } else {
                    neighbour(items[itemIndex], convert, "next")
                }
            }
            else -> null
        }
    }

    /** [item] as [convert] makes it, unless it was handed out; see [previous]. */
    private suspend fun <T : Any> neighbour(
        item: Item,
        convert: suspend (Item) -> T,
        which: String,
    ): T? {
        if (item.id in handedOut) return null
        val expected = generation
        val converted =
            try {
                val full = queued(item)
                if (expected != generation) return null
                convert(full)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(e, "Failed to retrieve $which player item")
                null
            }
        currentCoroutineContext().ensureActive()
        if (expected != generation) return null
        if (converted != null) handedOut.add(item.id)
        return converted
    }

    /**
     * Queue the episodes of the next season, so playback continues into it. Seasons are fetched
     * only when the current one runs out. Specials (season 0) do not roll over into season 1.
     */
    private suspend fun appendNextSeason() {
        val expected = generation
        val queuedEpisodes = items.filterIsInstance<Episode>()
        val seriesId = queuedEpisodes.lastOrNull()?.seriesId ?: return

        try {
            val seasons = catalog.getSeasons(seriesId).sortedBy { it.indexNumber }
            if (expected != generation) return
            // The highest queued season, not the last episode's: the server can end a season's
            // list with a special that airs after it, and that episode belongs to season 0.
            val queuedSeasonIds = queuedEpisodes.map { it.seasonId }
            val seasonNumber =
                seasons.lastOrNull { it.id in queuedSeasonIds }?.indexNumber ?: return
            if (seasonNumber == 0) {
                return
            }

            val nextEpisodes =
                seasons
                    .filter { it.indexNumber > seasonNumber }
                    .firstNotNullOfOrNull { season ->
                        catalog
                            .getEpisodes(
                                seriesId = seriesId,
                                seasonId = season.id,
                                fields = setOf(EpisodeField.CHAPTERS, EpisodeField.TRICKPLAY),
                            )
                            .filter { !it.missing }
                            .ifEmpty { null }
                    } ?: return

            currentCoroutineContext().ensureActive()
            if (expected == generation) items = items + nextEpisodes
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e, "Failed to retrieve next season")
        }
    }

    /** The index of [itemId] in the queue, or of the current item; -1 when it is not queued. */
    private fun queueIndex(itemId: ItemId?): Int =
        if (itemId == null) currentItemIndex else items.indexOfFirst { it.id == itemId }

    /**
     * CE (#657): [itemId] was handed out as a neighbour but did not go into the player (the item it
     * was fetched for had left the playlist), so the next lookup hands it out again.
     */
    fun forget(itemId: ItemId) {
        handedOut.removeAll { it == itemId }
    }

    /** [itemId] plays now. An item that is not queued leaves no current item. */
    fun setCurrent(itemId: ItemId) {
        currentItemId = itemId
        currentItemIndex = items.indexOfFirst { it.id == itemId }
    }

    /** CE (#131): the queued items after the current one, for the TV player's queue row. */
    fun upcomingItems(): List<Item> =
        if (currentItemIndex < 0) emptyList() else items.drop(currentItemIndex + 1)

    /**
     * CE (#131): start over at [itemId], a queued item, as [convert] makes it, or null when it is
     * not queued. Forgets which items were handed out, as the caller replaces the player's playlist
     * with the returned item. A failure of [convert] is the caller's, and changes nothing.
     */
    suspend fun <T : Any> jumpTo(itemId: ItemId, convert: suspend (Item) -> T): T? {
        val index = items.indexOfFirst { it.id == itemId }
        if (index < 0) return null
        val request = ++navigationRequest
        val expected = generation
        val full = queued(items[index])
        if (expected != generation || request != navigationRequest) return null
        val converted = convert(full)
        currentCoroutineContext().ensureActive()
        if (expected != generation || request != navigationRequest) return null
        // The deferred season list may have expanded while conversion was suspended.
        val currentIndex = items.indexOfFirst { it.id == itemId }
        if (currentIndex < 0) return null
        generation++
        handedOut.clear()
        handedOut.add(itemId)
        currentItemId = itemId
        currentItemIndex = currentIndex
        return converted
    }

    /**
     * [itemId] again, as [convert] makes it, for a new stream of a queued item (a quality or audio
     * switch). It stays handed out. Null when the item is not queued: the caller keeps what it has.
     * A failure of [convert] is the caller's.
     */
    suspend fun <T : Any> again(itemId: ItemId, convert: suspend (Item) -> T): T? {
        val item = items.firstOrNull { it.id == itemId } ?: return null
        val expected = generation
        val full = queued(item)
        if (expected != generation) return null
        val converted = convert(full)
        currentCoroutineContext().ensureActive()
        if (expected != generation) return null
        handedOut.removeAll { it == itemId }
        handedOut.add(itemId)
        return converted
    }

    /**
     * CE (#638): [item] as it plays: in full when the queue was fetched without its details. The
     * full episode replaces the light one in [items], so it is fetched once, however often the item
     * is converted (Previous, Next, a jump in the queue, a quality or audio switch).
     */
    private suspend fun queued(item: Item): Item {
        if (!lightQueue || item !is Episode || item.id in fetchedInFull) return item
        val expected = generation
        val full = fullEpisode(item)
        currentCoroutineContext().ensureActive()
        if (expected == generation) {
            fetchedInFull += full.id
            items = items.map { if (it.id == full.id) full else it }
        }
        return full
    }

    companion object {
        /**
         * Where the player starts the first item, in milliseconds: the position saved for the
         * player ([savedMs], kept across a configuration change or a process death), or, when there
         * is none (0), where the queue said the item starts ([itemMs]). Null when neither is known:
         * the player's own default.
         */
        fun startPositionMs(savedMs: Long, itemMs: Long?): Long? =
            if (savedMs == 0L) itemMs else savedMs
    }
}

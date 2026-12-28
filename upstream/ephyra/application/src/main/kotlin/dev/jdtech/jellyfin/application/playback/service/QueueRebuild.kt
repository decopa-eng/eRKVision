package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.domain.common.model.ItemId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The items of [queue] with new streams, as [recreate] makes them, for a quality or audio switch.
 * [idOf] tells the items apart. Queue entries must be immutable value snapshots: an
 * equal ID with different source/version/metadata is not the same rebuild input.
 *
 * CE (#721): the streams wait on the server, and meanwhile the neighbour lookup (the local player's
 * `NeighbourLoader`) can add items to the queue, or a jump in the queue replace it. So the queue is
 * read again once the streams are in, and the items that came in meanwhile get theirs too, until
 * nothing changed while waiting. The result is the queue as it is when this returns, in its order:
 * the order the player's current index counts, as long as the caller swaps it in without suspending
 * first.
 *
 * [recreate] marks an item as handed out in [PlayQueue]. An item that left the queue meanwhile (a
 * jump replaced it) is handed to [forget] at the end, also when the rebuild fails or is cancelled,
 * or the neighbour lookup would take it as queued and never put it back.
 *
 * Each pass recreates at least one missing or changed input. The result is published only
 * after the current snapshots all match their rebuild inputs, so a changed source with the
 * same ID cannot inherit a stale stream.
 *
 * Main thread only, like the player.
 */
suspend fun <T> rebuildQueue(
    queue: () -> List<T>,
    idOf: (T) -> ItemId,
    forget: (ItemId) -> Unit,
    recreate: suspend (T) -> T,
): List<T> {
    val rebuilt = mutableMapOf<ItemId, Pair<T, T>>()
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            // A copy: the queue can change while a stream is fetched.
            val items = queue().toList()
            check(items.map(idOf).toSet().size == items.size) { "Duplicate queue item ID" }
            val missing = items.filter { item ->
                val entry = rebuilt[idOf(item)]
                entry == null || entry.first != item
            }
            if (missing.isEmpty()) return items.map { rebuilt.getValue(idOf(it)).second }
            for (item in missing) {
                currentCoroutineContext().ensureActive()
                val result = recreate(item)
                rebuilt[idOf(item)] = item to result
                currentCoroutineContext().ensureActive()
                check(idOf(result) == idOf(item)) { "Rebuilt stream changed item ID" }
            }
        }
    } finally {
        val queued = queue().map(idOf).toSet()
        rebuilt.keys.filter { it !in queued }.forEach(forget)
    }
}

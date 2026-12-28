package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.domain.common.model.ItemId
import dev.jdtech.jellyfin.domain.common.model.toItemId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * #970 (step 18): [rebuildQueue] on its own, over a queue the test changes while a stream is asked
 * for. `QueueRebuildTest` in `player/local` runs it with the local player's neighbour lookup.
 */
class RebuildQueueTest {
    private val e1 = "e1".toItemId()
    private val e2 = "e2".toItemId()
    private val e3 = "e3".toItemId()
    private val e4 = "e4".toItemId()

    private data class Stream(val itemId: ItemId, val rebuilt: Boolean = false, val version: String = "original")

    private var queue = listOf(Stream(e2), Stream(e3))
    private val requests = mutableListOf<ItemId>()
    private val forgotten = mutableListOf<ItemId>()

    private suspend fun rebuild(onRequest: (ItemId) -> Unit = {}) =
        rebuildQueue({ queue }, { it.itemId }, { forgotten += it }) {
            requests += it.itemId
            onRequest(it.itemId)
            it.copy(rebuilt = true)
        }

    @Test
    fun `every item gets a new stream, in the queue's order`() = runTest {
        val rebuilt = rebuild()

        assertEquals(listOf(Stream(e2, true), Stream(e3, true)), rebuilt)
        assertEquals(listOf(e2, e3), requests, "stream requests")
        assertEquals(emptyList(), forgotten, "items forgotten")
    }

    @Test
    fun `items that come in while a stream is asked for get one too, in the queue's order`() =
        runTest {
            val rebuilt = rebuild { id ->
                // The neighbour lookup adds e1 before and e4 after while e3's stream is on its way.
                if (id == e3) queue = listOf(Stream(e1)) + queue + Stream(e4)
            }

            assertEquals(listOf(e1, e2, e3, e4), rebuilt.map { it.itemId }, "the rebuilt queue")
            assertEquals(true, rebuilt.all { it.rebuilt }, "every stream is new")
            assertEquals(listOf(e2, e3, e1, e4), requests, "stream requests")
        }

    @Test
    fun `an item that left the queue meanwhile is forgotten and not returned`() = runTest {
        val rebuilt = rebuild { id ->
            // A jump replaces the queue while e2's stream is on its way.
            if (id == e2) queue = listOf(Stream(e4))
        }

        assertEquals(listOf(Stream(e4, true)), rebuilt, "the rebuilt queue")
        assertEquals(listOf(e2, e3), forgotten, "items forgotten")
    }

    @Test
    fun `a failed rebuild still forgets what left the queue`() = runTest {
        assertFailsWith<IllegalStateException> {
            rebuild { id ->
                if (id == e2) queue = listOf(Stream(e4))
                if (id == e4) error("server error")
            }
        }

        assertEquals(listOf(e2, e3), forgotten, "items forgotten")
    }

    @Test fun changedSourceWithSameIdGetsFreshStream() = runTest {
        val seen = mutableListOf<Stream>()
        val result = rebuildQueue({ queue }, { it.itemId }, { forgotten += it }) { input ->
            seen += input
            if (input.itemId == e2 && input.version == "original") {
                queue = listOf(Stream(e2, version = "alternate"), Stream(e3))
            }
            input.copy(rebuilt = true)
        }
        assertEquals(listOf(Stream(e2, true, "alternate"), Stream(e3, true)), result)
        assertEquals(listOf(Stream(e2), Stream(e3), Stream(e2, version = "alternate")), seen)
        assertEquals(emptyList(), forgotten)
    }

    @Test fun duplicateIdsAreRejectedBeforeRecreatingAnything() = runTest {
        queue = listOf(Stream(e2), Stream(e2, version = "alternate"))
        assertFailsWith<IllegalStateException> { rebuild() }
        assertEquals(emptyList(), requests)
    }

    @Test fun wrongResultIdentityCannotBePublished() = runTest {
        assertFailsWith<IllegalStateException> {
            rebuildQueue({ queue }, { it.itemId }, { forgotten += it }) { Stream(e4, true) }
        }
    }
}

package dev.jdtech.jellyfin.player.local.presentation

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class PlaybackSurfaceOwnerTest {
    @Test fun replacementDetachesBeforeAttachingAndLateUnbindIsIgnored() {
        val owner = PlaybackSurfaceOwner<Any>()
        val first = Any()
        val second = Any()
        val player = Any()
        val events = mutableListOf<String>()
        assertTrue(owner.bind(first, player) { events += if (it == null) "old-detach" else "old-attach" })
        assertTrue(owner.bind(second, player) { events += if (it == null) "new-detach" else "new-attach" })
        owner.unbind(first)
        assertEquals(listOf("old-attach", "old-detach", "new-attach"), events)
        owner.unbind(second)
        owner.unbind(second)
        assertEquals(listOf("old-attach", "old-detach", "new-attach", "new-detach"), events)
    }

    @Test fun sameBindingIsIdempotentAndCloseRejectsLateAttach() {
        val owner = PlaybackSurfaceOwner<Any>()
        val view = Any()
        val player = Any()
        val events = mutableListOf<Any?>()
        assertTrue(owner.bind(view, player) { events += it })
        assertTrue(owner.bind(view, player) { error("duplicate attachment") })
        owner.close()
        owner.close()
        assertFalse(owner.bind(view, player) { error("late attachment") })
        assertEquals(listOf(player, null), events)
    }

    @Test fun sameViewCanBindDifferentPlayerOnlyAfterDetachingOldOne() {
        val owner = PlaybackSurfaceOwner<Any>()
        val view = Any()
        val old = Any()
        val next = Any()
        val events = mutableListOf<Any?>()
        owner.bind(view, old) { events += it }
        owner.bind(view, next) { events += it }
        owner.close()
        assertEquals(listOf(old, null, next, null), events)
    }

    @Test fun failedDetachBlocksNewBindingAndAllowsCleanupRetry() {
        val owner = PlaybackSurfaceOwner<Any>()
        val view = Any()
        var fail = true
        var detached = 0
        owner.bind(view, Any()) {
            if (it == null) {
                if (fail) error("fixture detach")
                detached++
            }
        }
        assertFailsWith<IllegalStateException> {
            owner.bind(Any(), Any()) { error("must not attach") }
        }
        fail = false
        owner.close()
        assertEquals(1, detached)
    }

    @Test fun partialAttachFailureRetainsCleanupOwnership() {
        val owner = PlaybackSurfaceOwner<Any>()
        val view = Any()
        val player = Any()
        var detached = 0
        assertFailsWith<IllegalStateException> {
            owner.bind(view, player) {
                if (it != null) error("fixture attach")
                detached++
            }
        }
        val events = mutableListOf<Any?>()
        assertTrue(owner.bind(view, player) { events += it })
        owner.close()
        assertEquals(1, detached)
        assertEquals(listOf(player, null), events)
    }
}

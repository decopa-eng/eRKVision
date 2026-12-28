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

    @Test fun engineHandoffKeepsViewOwnerAndRejectsStalePlayer() {
        val owner = PlaybackSurfaceOwner<Any>()
        val view = Any()
        val old = Any()
        val next = Any()
        val events = mutableListOf<Any?>()
        owner.bind(view, old) { events += it }
        assertFalse(owner.rebindPlayer(Any(), next))
        assertTrue(owner.rebindPlayer(old, old))
        assertTrue(owner.rebindPlayer(old, next))
        assertFalse(owner.rebindPlayer(old, Any()))
        owner.unbind(Any())
        owner.unbind(view)
        assertEquals(listOf(old, null, next, null), events)
    }

    @Test fun backgroundHandoffIsAllowedButClosedOwnerIsNot() {
        val owner = PlaybackSurfaceOwner<Any>()
        assertTrue(owner.rebindPlayer(Any(), Any()))
        owner.close()
        assertFalse(owner.rebindPlayer(Any(), Any()))
    }

    @Test fun engineHandoffFailureRetainsCleanupAndRefusesPartialBinding() {
        val owner = PlaybackSurfaceOwner<Any>()
        val view = Any()
        val old = Any()
        val next = Any()
        val events = mutableListOf<Any?>()
        var failDetach = true
        owner.bind(view, old) {
            events += it
            if (it == null && failDetach) error("detach")
            if (it === next) error("attach")
        }
        assertFailsWith<IllegalStateException> { owner.rebindPlayer(old, next) }
        assertEquals(listOf(old, null), events)
        failDetach = false
        assertFailsWith<IllegalStateException> { owner.rebindPlayer(old, next) }
        assertFalse(owner.rebindPlayer(old, Any()))
        assertFalse(owner.rebindPlayer(next, Any()))
        owner.close()
        assertEquals(listOf(old, null, null, next, null), events)
    }

    @Test fun closeDuringDetachCannotReattachClosedSession() {
        val owner = PlaybackSurfaceOwner<Any>()
        var detached = 0
        var attachedAfterClose = 0
        assertTrue(owner.bind(Any(), Any()) {
            if (it == null && ++detached == 1) owner.close()
        })
        assertFalse(owner.bind(Any(), Any()) { if (it != null) attachedAfterClose++ })
        assertEquals(1, detached)
        assertEquals(0, attachedAfterClose)
        assertFalse(owner.rebindPlayer(Any(), Any()))
    }

    @Test fun closeDuringAttachRevokesInFlightBinding() {
        val owner = PlaybackSurfaceOwner<Any>()
        val player = Any()
        val events = mutableListOf<Any?>()
        assertFalse(owner.bind(Any(), player) {
            events += it
            if (it != null) owner.close()
        })
        assertEquals(listOf(player, null), events)
        owner.close()
        assertEquals(listOf(player, null), events)
    }

    @Test fun nestedBindDuringDetachCannotReplaceCleanupOwnership() {
        val owner = PlaybackSurfaceOwner<Any>()
        val old = Any()
        val replacement = Any()
        val events = mutableListOf<Any?>()
        assertTrue(owner.bind(Any(), old) {
            events += it
            if (it == null) {
                assertFalse(owner.bind(Any(), Any()) { error("nested attach") })
            }
        })
        assertTrue(owner.bind(Any(), replacement) { events += it })
        owner.close()
        assertEquals(listOf(old, null, replacement, null), events)
    }
}

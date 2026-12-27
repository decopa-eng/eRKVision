package dev.jdtech.jellyfin.player.local

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

class PlaybackServiceOwnershipTest {
    private data class Session(val id: String)

    @Test fun replacingBackgroundSessionRemovesOnlyOldRegistrationsFirst() {
        val old = Session("old")
        val next = Session("next")
        val events = mutableListOf<String>()
        reconcileBackgroundSessions(listOf(old), next, { events += "remove ${it.id}" },
            { events += "add ${it.id}" })
        assertEquals(listOf("remove old", "add next"), events)
    }

    @Test fun currentRegistrationIsNotRemovedOrAddedAgain() {
        val current = Session("current")
        reconcileBackgroundSessions(listOf(current), current, { error("remove") }, { error("add") })
    }

    @Test fun serviceDestructionDoesNotRemoveUnregisteredNewOwner() {
        val old = Session("old")
        val next = Session("next")
        val removed = mutableListOf<Session>()
        reconcileBackgroundSessions(listOf(old), null, { removed += it }, { error("add") })
        assertEquals(listOf(old), removed)
        reconcileBackgroundSessions(emptyList(), next, { error("remove") }, { assertEquals(next, it) })
    }

    @Test fun equalValuesDoNotSubstituteForReferenceOwnership() {
        val old = Session("same")
        val next = Session("same")
        val events = mutableListOf<Pair<String, Session>>()
        reconcileBackgroundSessions(listOf(old), next, { events += "remove" to it }, { events += "add" to it })
        assertEquals(2, events.size)
        kotlin.test.assertSame(old, events[0].second)
        kotlin.test.assertSame(next, events[1].second)
    }
}

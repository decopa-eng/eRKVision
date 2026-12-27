package dev.jdtech.jellyfin.domain.playback.rule

import dev.jdtech.jellyfin.domain.playback.rule.StillWatchingPromptGate.Confirmation
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class StillWatchingPromptGateTest {
    @Test fun confirmsOnlyOnceBeforeDeadline() {
        val gate = StillWatchingPromptGate()
        assertNotNull(gate.open("a", 1000))
        assertNull(gate.open("duplicate", 2000))
        assertEquals(Confirmation.ACCEPTED, gate.confirm("a", 999))
        assertNull(gate.active)
        assertEquals(Confirmation.STALE, gate.confirm("a", 999))
    }

    @Test fun deadlineAndLateConfirmationNeverAdvance() {
        val gate = StillWatchingPromptGate()
        for (now in listOf(1000L, 1001L, 2000L)) {
            gate.open("a-$now", 1000)
            assertEquals(Confirmation.EXPIRED, gate.confirm("a-$now", now))
            assertNull(gate.active)
        }
    }

    @Test fun staleDialogCannotConfirmOrDismissNewPromptAtSameDeadline() {
        val gate = StillWatchingPromptGate()
        gate.open("old", 1000)
        assertTrue(gate.dismiss("old"))
        gate.open("new", 1000)
        assertFalse(gate.dismiss("old"))
        assertEquals(Confirmation.STALE, gate.confirm("old", 999))
        assertEquals("new", gate.active?.id)
        assertEquals(Confirmation.ACCEPTED, gate.confirm("new", 999))
    }

    @Test fun contextInvalidationAndTimeoutRevokeOutstandingDecision() {
        val gate = StillWatchingPromptGate()
        gate.open("seek", 1000)
        assertTrue(gate.invalidate())
        assertFalse(gate.invalidate())
        assertEquals(Confirmation.STALE, gate.confirm("seek", 500))
        gate.open("timeout", 2000)
        assertTrue(gate.dismiss("timeout"))
        assertEquals(Confirmation.STALE, gate.confirm("timeout", 2001))
        assertNull(gate.active)
    }
}

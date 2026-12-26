package dev.jdtech.jellyfin.core.presentation.household

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRenderStateTest {
    @Test fun firstFrameEnablesRecordOnlyAfterRender() {
        val waiting = LocalRenderState.AWAITING
        assertFalse(waiting.canRecord)
        assertNull(waiting.failure)
        val rendered = waiting.firstFrame()
        assertTrue(rendered.canRecord)
        assertNull(rendered.failure)
        assertSame(rendered, rendered.firstFrame())
    }

    @Test fun timeoutCannotBeReversedByLateFrame() {
        val failed = LocalRenderState.AWAITING.fail(LocalRenderFailure.FIRST_FRAME_TIMEOUT)
        assertFalse(failed.canRecord)
        assertSame(failed, failed.firstFrame())
        assertEquals(LocalRenderFailure.FIRST_FRAME_TIMEOUT, failed.failure)
    }

    @Test fun playerErrorBeforeOrAfterFirstFrameDisablesRecording() {
        for (start in listOf(LocalRenderState.AWAITING, LocalRenderState.AWAITING.firstFrame())) {
            val failed = start.fail(LocalRenderFailure.PLAYER_ERROR)
            assertFalse(failed.canRecord)
            assertSame(failed, failed.firstFrame())
            assertEquals(LocalRenderFailure.PLAYER_ERROR, failed.failure)
        }
    }

    @Test fun firstFailureReasonIsPreservedAcrossRepeatedEvents() {
        val failed = LocalRenderState.AWAITING.fail(LocalRenderFailure.SETUP_ERROR)
        for (reason in LocalRenderFailure.entries) assertSame(failed, failed.fail(reason))
        assertSame(failed, failed.firstFrame())
        assertFalse(failed.canRecord)
    }

    @Test fun newSelectionStartsWithIndependentAwaitingState() {
        val old = LocalRenderState.AWAITING.firstFrame().fail(LocalRenderFailure.PLAYER_ERROR)
        val next = LocalRenderState.AWAITING
        assertNull(next.failure)
        assertTrue(next.firstFrame().canRecord)
        assertFalse(old.canRecord)
    }

    @Test fun firstFrameBudgetDoesNotChargeBeforePlayOrWhileStopped() {
        val budget = LocalFirstFrameBudget()
        budget.setActive(false, 0)
        assertFalse(budget.expired(120_000))
        budget.setActive(true, 120_000)
        budget.setActive(false, 125_000)
        assertFalse(budget.expired(400_000))
        budget.setActive(true, 400_000)
        assertFalse(budget.expired(424_999))
        assertTrue(budget.expired(425_000))
    }

    @Test fun repeatedActiveNotificationsDoNotRestartBudget() {
        val budget = LocalFirstFrameBudget(1000)
        budget.setActive(true, 10)
        budget.setActive(true, 410)
        budget.setActive(true, 810)
        assertFalse(budget.expired(1009))
        assertTrue(budget.expired(1010))
    }

    @Test fun repeatedInactiveNotificationsDoNotSpendBudget() {
        val budget = LocalFirstFrameBudget(1000)
        budget.setActive(true, 0)
        budget.setActive(false, 400)
        budget.setActive(false, 100_000)
        budget.setActive(true, 200_000)
        assertFalse(budget.expired(200_599))
        assertTrue(budget.expired(200_600))
    }

    @Test fun elapsedBudgetRemainsExpiredAfterPauseAndResume() {
        val budget = LocalFirstFrameBudget(1000)
        budget.setActive(true, 0)
        budget.setActive(false, 1001)
        assertTrue(budget.expired(1001))
        budget.setActive(true, 120_000)
        assertTrue(budget.expired(120_000))
    }

    @Test fun newSessionHasIndependentBudget() {
        val old = LocalFirstFrameBudget(1000)
        old.setActive(true, 0)
        assertTrue(old.expired(1000))
        val next = LocalFirstFrameBudget(1000)
        next.setActive(true, 1000)
        assertFalse(next.expired(1000))
        assertTrue(next.expired(2000))
    }

    @Test fun remainingActiveTimeDistinguishesSuspendedFromExhausted() {
        val budget = LocalFirstFrameBudget(1000)
        assertNull(budget.remainingActiveMs(0))
        budget.setActive(true, 100)
        assertEquals(750L, budget.remainingActiveMs(350))
        budget.setActive(false, 350)
        assertNull(budget.remainingActiveMs(90_000))
        budget.setActive(true, 90_000)
        assertEquals(750L, budget.remainingActiveMs(90_000))
        assertEquals(0L, budget.remainingActiveMs(90_750))
        budget.setActive(false, 90_750)
        assertEquals(0L, budget.remainingActiveMs(120_000))
    }

}

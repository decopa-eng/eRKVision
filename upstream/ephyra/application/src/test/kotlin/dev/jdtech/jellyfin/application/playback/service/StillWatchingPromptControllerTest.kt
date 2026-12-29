package dev.jdtech.jellyfin.application.playback.service

import dev.jdtech.jellyfin.domain.playback.rule.StillWatchingPromptGate.Prompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class StillWatchingPromptControllerTest {
    private class Fixture(scope: CoroutineScope) {
        var now = 100L
        var sequence = 0
        val published = mutableListOf<Prompt?>()
        val waits = mutableListOf<Pair<Long, CompletableDeferred<Unit>>>()
        val controller = StillWatchingPromptController(scope, { now }, { published.add(it) },
            { "prompt-${++sequence}" }, { duration ->
                val release = CompletableDeferred<Unit>()
                waits.add(duration to release)
                release.await()
            })
        val active: Prompt get() = requireNotNull(published.last())
    }

    @Test fun confirmsExactDecisionOnceAndCancelsTimer() = runBlocking {
        val f = Fixture(this)
        var pauses = 0
        assertTrue(f.controller.open(1000) { pauses++ })
        assertFalse(f.controller.open(2000) { pauses++ })
        assertEquals(1, pauses)
        yield()
        assertEquals(900L, f.waits.single().first)
        val id = f.active.id
        f.now = 999
        assertEquals(999L, f.controller.confirm(id))
        assertNull(f.controller.confirm(id))
        assertEquals(2, f.published.size)
        assertNull(f.published.last())
        assertFalse(f.controller.hasActive)
    }

    @Test fun confirmationAtDeadlineExpiresEvenBeforeTimerRuns() = runBlocking {
        val f = Fixture(this)
        assertTrue(f.controller.open(1000) {})
        val id = f.active.id
        f.now = 1000
        assertNull(f.controller.confirm(id))
        assertFalse(f.controller.hasActive)
        assertNull(f.published.last())
    }

    @Test fun scheduledTimeoutRechecksElapsedClockAndExpires() = runBlocking {
        val f = Fixture(this)
        assertTrue(f.controller.open(1000) {})
        val id = f.active.id
        yield()
        f.now = 700
        f.waits.single().second.complete(Unit)
        yield()
        assertEquals(listOf(900L, 300L), f.waits.map { it.first })
        f.now = 1000
        f.waits.last().second.complete(Unit)
        yield()
        assertFalse(f.controller.hasActive)
        assertNull(f.published.last())
        assertNull(f.controller.confirm(id))
    }

    @Test fun deadlineDuringPauseNeverPublishesExpiredDecision() = runBlocking {
        val f = Fixture(this)
        var pauses = 0
        assertFalse(f.controller.open(1000) {
            pauses++
            f.now = 1000
        })
        yield()
        assertEquals(1, pauses)
        assertFalse(f.controller.hasActive)
        assertEquals(listOf<Prompt?>(null), f.published)
        assertTrue(f.waits.isEmpty())
        assertNull(f.controller.confirm("prompt-1"))

        assertTrue(f.controller.open(2000) { pauses++ })
        val replacement = f.active
        assertEquals("prompt-2", replacement.id)
        assertNull(f.controller.confirm("prompt-1"))
        assertEquals(replacement, f.active)
        f.controller.dismiss(replacement.id)
        assertFalse(f.controller.hasActive)
    }

    @Test fun invalidationDuringPauseNeverPublishesRevokedDecision() = runBlocking {
        val f = Fixture(this)
        assertFalse(f.controller.open(1000) { f.controller.invalidate() })
        assertFalse(f.controller.hasActive)
        assertEquals(listOf<Prompt?>(null), f.published)
        assertTrue(f.waits.isEmpty())
    }

    @Test fun oldCallbacksAndCancelledTimerCannotConsumeReplacement() = runBlocking {
        val f = Fixture(this)
        assertTrue(f.controller.open(1000) {})
        val old = f.active.id
        yield()
        val oldWait = f.waits.single().second
        f.controller.invalidate()
        assertTrue(f.controller.open(1000) {})
        val replacement = f.active
        f.controller.dismiss(old)
        assertNull(f.controller.confirm(old))
        oldWait.complete(Unit)
        yield()
        assertEquals(replacement, f.active)
        assertTrue(f.controller.hasActive)
        f.controller.dismiss(replacement.id)
        assertFalse(f.controller.hasActive)
    }
}

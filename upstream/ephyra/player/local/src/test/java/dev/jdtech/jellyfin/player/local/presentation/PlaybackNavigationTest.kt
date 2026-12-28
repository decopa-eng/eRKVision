package dev.jdtech.jellyfin.player.local.presentation

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackNavigationTest {
    @Test fun latestNavigationCancelsEarlierSuspendedWork() = runTest {
        val nav = PlaybackNavigation(this)
        val pending = CompletableDeferred<Unit>()
        val published = mutableListOf<String>()
        assertFalse(nav.isActive)
        nav.launch {
            pending.await()
            ensureActive()
            published += "old"
        }
        runCurrent()
        assertTrue(nav.isActive)
        nav.launch { published += "new" }
        pending.complete(Unit)
        runCurrent()
        assertEquals(listOf("new"), published)
        assertFalse(nav.isActive)
        nav.close()
    }

    @Test fun episodeFallbackCanReplaceItsOwnNavigationWithoutCancellingNewLoad() = runTest {
        val nav = PlaybackNavigation(this)
        val published = mutableListOf<String>()
        nav.launch {
            nav.launch { published += "fallback" }
            ensureActive()
            published += "superseded"
        }
        runCurrent()
        assertEquals(listOf("fallback"), published)
        nav.close()
    }

    @Test fun closeCancelsPendingNavigationAndRejectsLateRequests() = runTest {
        val nav = PlaybackNavigation(this)
        val pending = CompletableDeferred<Unit>()
        val published = mutableListOf<String>()
        nav.launch {
            pending.await()
            ensureActive()
            published += "pending"
        }
        runCurrent()
        nav.close()
        nav.close()
        nav.launch { published += "late" }
        pending.complete(Unit)
        runCurrent()
        assertEquals(emptyList(), published)
        assertFalse(nav.isActive)
    }
}

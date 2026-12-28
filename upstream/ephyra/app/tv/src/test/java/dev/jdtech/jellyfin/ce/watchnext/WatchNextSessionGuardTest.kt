package dev.jdtech.jellyfin.ce.watchnext

import dev.jdtech.jellyfin.domain.server.port.ActiveServer
import dev.jdtech.jellyfin.domain.server.port.ActiveServerHolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class WatchNextSessionGuardTest {
    private val holder = ActiveServerHolder(ActiveServer(baseUrl = "https://old.invalid"))
    private val snapshot = holder.value
    private val current = { holder.value === snapshot }

    @Test
    fun `switch during resume skips next request`() = runBlocking {
        var nextCalls = 0
        val result = loadCurrentWatchNextCandidates(
            current,
            { holder.switchTo(ActiveServer(baseUrl = "https://new.invalid")); emptyList() },
            { nextCalls++; emptyList() },
            false,
        )
        assertNull(result)
        assertEquals(0, nextCalls)
    }

    @Test
    fun `switch during next request discards both results`() = runBlocking {
        val result = loadCurrentWatchNextCandidates(
            current,
            { emptyList() },
            { holder.switchTo(ActiveServer(baseUrl = "https://new.invalid")); emptyList() },
            false,
        )
        assertNull(result)
    }

    @Test
    fun `invalidated privacy gate skips requests and publication`() = runBlocking {
        var calls = 0
        assertNull(loadCurrentWatchNextCandidates(
            { false }, { calls++; emptyList() }, { calls++; emptyList() }, true,
        ))
        assertFalse(publishCurrentWatchNext({ false }) { calls++ })
        assertEquals(0, calls)
    }

    @Test
    fun `switch during publication is reported for cleanup`() {
        assertFalse(publishCurrentWatchNext(current) {
            holder.switchTo(ActiveServer(baseUrl = "https://new.invalid"))
        })
    }

    @Test
    fun `unchanged session loads and publishes normally`() = runBlocking {
        var calls = 0
        assertEquals(emptyList<WatchNextEntry>(), loadCurrentWatchNextCandidates(
            current, { calls++; emptyList() }, { calls++; emptyList() }, false,
        ))
        assertTrue(publishCurrentWatchNext(current) { calls++ })
        assertEquals(3, calls)
    }
}

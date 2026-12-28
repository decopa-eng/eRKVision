package dev.jdtech.jellyfin.ce.watchnext

import dev.jdtech.jellyfin.domain.server.port.ActiveServer
import dev.jdtech.jellyfin.domain.server.port.ActiveServerHolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class WatchNextWorkLocksTest {
    @Test
    fun `local cleanup completes while remote fetch is suspended and stale results cannot publish`() = runBlocking {
        withTimeout(5_000) {
            val locks = WatchNextWorkLocks()
            val holder = ActiveServerHolder(ActiveServer(baseUrl = "https://old.invalid"))
            val snapshot = holder.value
            val current = { holder.value === snapshot }
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val work = async(start = CoroutineStart.UNDISPATCHED) {
                locks.network.withLock {
                    locks.provider.withLock { events += "prepare" }
                    val result = loadCurrentWatchNextCandidates(
                        current,
                        { entered.complete(Unit); resume.await(); emptyList() },
                        { events += "next"; emptyList() },
                        false,
                    )
                    locks.provider.withLock {
                        if (result == null) events += "discard"
                        else publishCurrentWatchNext(current) { events += "publish" }
                    }
                    result
                }
            }
            entered.await()
            holder.switchTo(ActiveServer(baseUrl = "https://new.invalid"))
            locks.provider.withLock { events += "cleanup" }
            assertEquals(listOf("prepare", "cleanup"), events)
            assertFalse(work.isCompleted)
            resume.complete(Unit)
            assertNull(work.await())
            assertEquals(listOf("prepare", "cleanup", "discard"), events)
        }
    }

    @Test
    fun `network workers remain serialized and provider writes exclude local cleanup`() = runBlocking {
        withTimeout(5_000) {
            val locks = WatchNextWorkLocks()
            val leave = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                locks.network.withLock {
                    locks.provider.withLock {
                        events += "write"
                        leave.await()
                    }
                }
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                locks.network.withLock { events += "second network" }
            }
            val cleanup = async(start = CoroutineStart.UNDISPATCHED) {
                locks.provider.withLock { events += "cleanup" }
            }
            assertEquals(listOf("write"), events)
            assertFalse(second.isCompleted)
            assertFalse(cleanup.isCompleted)
            leave.complete(Unit)
            first.await()
            second.await()
            cleanup.await()
            assertEquals(setOf("write", "second network", "cleanup"), events.toSet())
            assertTrue(events.first() == "write")
        }
    }
}

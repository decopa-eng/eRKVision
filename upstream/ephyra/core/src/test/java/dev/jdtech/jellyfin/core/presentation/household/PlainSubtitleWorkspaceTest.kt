package dev.jdtech.jellyfin.core.presentation.household

import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlainSubtitleWorkspaceTest {
    @Test fun cleanupWaitsForEveryAdmittedUserAndRejectsLateAdmission(): Unit = runBlocking {
        val root = Files.createTempDirectory("plain-subtitle-").toFile()
        try {
            val workspace = PlainSubtitleWorkspace()
            val original = root.resolve("original.srt").apply { writeText("original") }
            val entered = List(2) { CompletableDeferred<Unit>() }
            val done = List(2) { CompletableDeferred<Unit>() }
            val users = List(2) { i -> launch {
                workspace.withUse {
                    entered[i].complete(Unit)
                    done[i].await()
                    assertEquals("original", original.readText())
                    root.resolve("derived-$i.srt").writeText("derived")
                }
            } }
            entered.forEach { it.await() }
            val finish = async { workspace.finish(true) { root.deleteRecursively() } }
            yield()
            assertFalse(finish.isCompleted)
            assertFailsWith<IOException> { workspace.withUse { Unit } }
            done[0].complete(Unit)
            users[0].join()
            assertFalse(finish.isCompleted)
            assertTrue(original.exists())
            done[1].complete(Unit)
            users[1].join()
            assertTrue(finish.await())
            assertFalse(root.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun failedReleaseNeverCallsCleanup(): Unit = runBlocking {
        val workspace = PlainSubtitleWorkspace()
        assertFalse(workspace.finish(false) { error("must retain root") })
        assertFailsWith<IOException> { workspace.withUse { Unit } }
    }

    @Test fun undrainedUserTimesOutAndRetainsWorkspace(): Unit = runBlocking {
        val workspace = PlainSubtitleWorkspace(1)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val user = launch { workspace.withUse { entered.complete(Unit); release.await() } }
        entered.await()
        try {
            assertFalse(workspace.finish(true) { error("must retain root") })
            assertFailsWith<IOException> { workspace.withUse { Unit } }
        } finally { release.complete(Unit); user.join() }
    }

    @Test fun cancellationAndFailureReleaseAdmission(): Unit = runBlocking {
        val workspace = PlainSubtitleWorkspace()
        assertFailsWith<CancellationException> { workspace.withUse { throw CancellationException("test") } }
        assertFailsWith<IOException> { workspace.withUse { throw IOException("test") } }
        var calls = 0
        assertTrue(workspace.finish(true) { calls++; true })
        assertEquals(1,calls)
        assertFailsWith<IllegalStateException> { workspace.finish(true) { error("duplicate cleanup") } }
    }
}

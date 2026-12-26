package dev.jdtech.jellyfin.core.presentation.household

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalPlayerReleaseTest {
    @Test fun completionFollowsDetachRestoreAndActualRelease(): Unit = runBlocking {
        val signal = CompletableDeferred<Boolean>()
        val steps = mutableListOf<String>()
        completeLocalPlayerRelease(signal,
            detach = { assertFalse(signal.isCompleted); steps += "detach" },
            restore = { assertFalse(signal.isCompleted); steps += "restore" },
            release = { assertFalse(signal.isCompleted); steps += "release" })
        assertEquals(listOf("detach", "restore", "release"), steps)
        assertTrue(signal.await())
    }

    @Test fun failedDetachStillRestoresAndReleases(): Unit = runBlocking {
        val signal = CompletableDeferred<Boolean>()
        val steps = mutableListOf<String>()
        val error = assertFailsWith<IOException> {
            completeLocalPlayerRelease(signal,
                detach = { steps += "detach"; throw IOException("detach") },
                restore = { steps += "restore" },
                release = { steps += "release" })
        }
        assertEquals("detach", error.message)
        assertEquals(listOf("detach", "restore", "release"), steps)
        assertTrue(signal.await())
    }

    @Test fun failedRestoreStillReleases(): Unit = runBlocking {
        val signal = CompletableDeferred<Boolean>()
        var released = false
        assertFailsWith<IOException> {
            completeLocalPlayerRelease(signal, {}, { throw IOException("restore") }, { released = true })
        }
        assertTrue(released)
        assertTrue(signal.await())
    }

    @Test fun failedReleaseCompletesFalseAndRetainsWorkspace(): Unit = runBlocking {
        val signal = CompletableDeferred<Boolean>()
        assertFailsWith<IOException> {
            completeLocalPlayerRelease(signal, {}, {}, { throw IOException("release") })
        }
        assertFalse(signal.await())
        assertFalse(PlainSubtitleWorkspace().finish(signal.await()) { error("unsafe cleanup") })
    }
}

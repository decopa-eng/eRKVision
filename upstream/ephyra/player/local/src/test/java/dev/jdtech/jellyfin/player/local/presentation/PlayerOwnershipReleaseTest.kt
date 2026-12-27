package dev.jdtech.jellyfin.player.local.presentation

import kotlin.test.assertEquals
import kotlin.test.assertSame
import org.junit.jupiter.api.Test

class PlayerOwnershipReleaseTest {
    private val steps = listOf("surface", "listener", "background", "session", "engine")

    @Test fun controlOwnersAreReleasedBeforeTheEngine() {
        val events = mutableListOf<String>()
        releasePlayerOwnership(
            { events += "surface" },
            { events += "listener" },
            { events += "background" },
            { events += "session" },
            { events += "engine" },
            { error("Unexpected cleanup failure") },
        )
        assertEquals(steps, events)
    }

    @Test fun eachCleanupFailureStillReleasesRemainingOwners() {
        for (failed in steps) {
            val events = mutableListOf<String>()
            val errors = mutableListOf<Exception>()
            val failure = IllegalStateException("fixture")
            fun step(name: String): () -> Unit = {
                events += name
                if (name == failed) throw failure
            }
            releasePlayerOwnership(step("surface"), step("listener"), step("background"),
                step("session"), step("engine"), { errors += it })
            assertEquals(steps, events)
            assertEquals(1, errors.size)
            assertSame(failure, errors.single())
        }
    }
}

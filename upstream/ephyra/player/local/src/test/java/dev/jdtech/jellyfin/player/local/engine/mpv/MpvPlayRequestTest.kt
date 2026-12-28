package dev.jdtech.jellyfin.player.local.engine.mpv

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class MpvPlayRequestTest {
    private class Fixture(var ready: Boolean = true, var granted: Boolean = false) {
        var current = false
        var released = false
        val events = mutableListOf<String>()

        fun request(play: Boolean) = applyMpvPlayRequest(
            released, current, play, ready,
            requestFocus = { events += "focus"; granted },
            setPaused = { events += "pause:$it" },
            publish = { current = it; events += "publish:$it" },
        )
    }

    @Test fun deniedFocusRemainsPausedAndCanRetry() {
        val f = Fixture()
        f.request(true)
        assertFalse(f.current)
        assertEquals(listOf("focus", "pause:true"), f.events)
        f.granted = true
        f.events.clear()
        f.request(true)
        assertTrue(f.current)
        assertEquals(listOf("focus", "pause:false", "publish:true"), f.events)
    }

    @Test fun deniedBeforePreparationNeverPublishesPlayIntent() {
        val f = Fixture(ready = false)
        f.request(true)
        assertFalse(f.current)
        assertEquals(listOf("focus", "pause:true"), f.events)
    }

    @Test fun grantedBeforePreparationPublishesIntentWithoutPrematureUnpause() {
        val f = Fixture(ready = false, granted = true)
        f.request(true)
        assertTrue(f.current)
        assertEquals(listOf("focus", "publish:true"), f.events)
    }

    @Test fun pauseDoesNotRequestFocusAndQueuesBeforePublication() {
        val f = Fixture(granted = true)
        f.request(true)
        f.events.clear()
        f.request(false)
        assertFalse(f.current)
        assertEquals(listOf("pause:true", "publish:false"), f.events)
    }

    @Test fun duplicateAndRetiredRequestsDoNothing() {
        val f = Fixture(granted = true)
        f.request(false)
        f.request(true)
        f.events.clear()
        f.request(true)
        f.released = true
        f.request(false)
        assertTrue(f.current)
        assertTrue(f.events.isEmpty())
    }
}

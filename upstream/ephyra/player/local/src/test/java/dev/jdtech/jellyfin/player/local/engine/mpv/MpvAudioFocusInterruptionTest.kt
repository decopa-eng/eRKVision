package dev.jdtech.jellyfin.player.local.engine.mpv

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class MpvAudioFocusInterruptionTest {
    @Test fun duplicateDuckRestoresExactlyOnce() {
        val focus = MpvAudioFocusInterruption()
        assertTrue(focus.duck())
        assertFalse(focus.duck())
        assertEquals(MpvAudioFocusInterruption.Previous(true, false), focus.clear())
        assertEquals(MpvAudioFocusInterruption.Previous(false, false), focus.clear())
    }

    @Test fun transientPauseCannotBeOverwrittenByDuck() {
        val focus = MpvAudioFocusInterruption()
        assertTrue(focus.suspendPlayback())
        assertFalse(focus.duck())
        assertFalse(focus.suspendPlayback())
        assertEquals(MpvAudioFocusInterruption.Previous(false, true), focus.clear())
    }

    @Test fun duckThenTransientRetainsBothRestorationObligations() {
        val focus = MpvAudioFocusInterruption()
        assertTrue(focus.duck())
        assertTrue(focus.suspendPlayback())
        assertFalse(focus.duck())
        assertEquals(MpvAudioFocusInterruption.Previous(true, true), focus.clear())
        assertEquals(MpvAudioFocusInterruption.Previous(false, false), focus.clear())
    }

    @Test fun permanentLossOrExplicitGrantConsumesOldInterruption() {
        val focus = MpvAudioFocusInterruption()
        focus.duck()
        focus.suspendPlayback()
        focus.clear()
        // A subsequent gain has no stale pause or volume action to execute.
        assertEquals(MpvAudioFocusInterruption.Previous(false, false), focus.clear())
        assertTrue(focus.duck())
        assertEquals(MpvAudioFocusInterruption.Previous(true, false), focus.clear())
    }
}

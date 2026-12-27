package dev.jdtech.jellyfin

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/**
 * #447: the PiP button passes its params to enterPictureInPictureMode, and the system keeps them.
 * With auto-enter on in those params, Home entered PiP for the rest of the session although the PiP
 * home gesture was off.
 */
class PipAutoEnterTest {
    @Test
    fun `gesture off never auto-enters`() {
        assertFalse(pipAutoEnterEnabled(gestureEnabled = false, isPlaying = true))
        assertFalse(pipAutoEnterEnabled(gestureEnabled = false, isPlaying = false))
    }

    @Test
    fun `gesture on auto-enters only while playing`() {
        assertTrue(pipAutoEnterEnabled(gestureEnabled = true, isPlaying = true))
        assertFalse(pipAutoEnterEnabled(gestureEnabled = true, isPlaying = false))
    }

    @Test
    fun `locked controls and subtitle picker suppress auto enter`() {
        assertFalse(pipAutoEnterEnabled(true, true, controlsLocked = true))
        assertFalse(pipAutoEnterEnabled(true, true, pickingSubtitle = true))
        assertFalse(pipAutoEnterEnabled(true, true, controlsLocked = true, pickingSubtitle = true))
        assertTrue(pipAutoEnterEnabled(true, true, controlsLocked = false, pickingSubtitle = false))
    }

    @Test
    fun `lock and unlock during playback require new system params`() {
        val unlocked = pipAutoEnterEnabled(true, true)
        val locked = pipAutoEnterEnabled(true, true, controlsLocked = true)
        assertTrue(pipParamsNeedUpdate(unlocked, locked, refreshAnyway = false))
        assertTrue(pipParamsNeedUpdate(locked, unlocked, refreshAnyway = false))
        assertFalse(pipParamsNeedUpdate(locked, locked, refreshAnyway = false))
    }

    // #480: the params kept auto-enter on after the gesture was turned off with the player open.
    @Test
    fun `params follow a changed auto-enter`() {
        assertTrue(pipParamsNeedUpdate(autoEnterSet = true, autoEnter = false, false))
        assertTrue(pipParamsNeedUpdate(autoEnterSet = false, autoEnter = true, false))
    }

    @Test
    fun `unchanged params are not built again unless asked`() {
        assertFalse(pipParamsNeedUpdate(autoEnterSet = false, autoEnter = false, false))
        assertFalse(pipParamsNeedUpdate(autoEnterSet = true, autoEnter = true, false))
        assertTrue(pipParamsNeedUpdate(autoEnterSet = true, autoEnter = true, refreshAnyway = true))
    }
}

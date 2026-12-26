package dev.jdtech.jellyfin.application.downloads.service

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/** Unit tests for [nextDownloadSpeed] — the fix for the queue speed/ETA flashing. */
class DownloadSpeedTest {

    @Test
    fun `advancing bytes compute a real speed`() {
        // 2 MB more, 1000 ms later -> 2 MB/s
        val result =
            nextDownloadSpeed(
                prevSample = 0L to 1_000L,
                currentBytes = 2_000_000L,
                nowMs = 2_000L,
                previousSpeed = 0L,
            )
        assertEquals(2_000_000L, result.bytesPerSecond)
        assertTrue(result.advanced)
    }

    @Test
    fun `a flat poll keeps the previous speed and does not advance`() {
        // THE flashing case: byte count unchanged since the last sample must NOT report 0.
        val result =
            nextDownloadSpeed(
                prevSample = 5_000_000L to 1_000L,
                currentBytes = 5_000_000L,
                nowMs = 2_000L,
                previousSpeed = 8_000_000L,
            )
        assertEquals(8_000_000L, result.bytesPerSecond)
        assertFalse(result.advanced)
    }

    @Test
    fun `the first sample reports no speed yet but starts the clock`() {
        val result =
            nextDownloadSpeed(
                prevSample = null,
                currentBytes = 1_000L,
                nowMs = 1_000L,
                previousSpeed = 0L,
            )
        assertEquals(0L, result.bytesPerSecond)
        assertTrue(result.advanced)
    }

    @Test
    fun `an unknown byte count keeps the previous speed and does not advance`() {
        val result =
            nextDownloadSpeed(
                prevSample = 100L to 1_000L,
                currentBytes = -1L,
                nowMs = 2_000L,
                previousSpeed = 4_000_000L,
            )
        assertEquals(4_000_000L, result.bytesPerSecond)
        assertFalse(result.advanced)
    }

    @Test
    fun `small speed fluctuations are not significant`() {
        assertFalse(isSignificantSpeedChange(2_000_000L, 2_000_000L))
        assertFalse(isSignificantSpeedChange(2_000_000L, 2_100_000L))
    }

    @Test
    fun `large speed changes and zero crossings are significant`() {
        assertTrue(isSignificantSpeedChange(2_000_000L, 2_200_000L))
        assertTrue(isSignificantSpeedChange(2_000_000L, 1_000_000L))
        assertTrue(isSignificantSpeedChange(0L, 500L))
        assertTrue(isSignificantSpeedChange(500L, 0L))
    }

    @Test
    fun `polls every two seconds only with several active downloads`() {
        assertEquals(1_000L, pollIntervalMs(0))
        assertEquals(1_000L, pollIntervalMs(1))
        assertEquals(2_000L, pollIntervalMs(2))
    }

    @Test
    fun `a restarted byte counter resets speed and accepts a new baseline`() {
        val restarted = nextDownloadSpeed(8_000L to 1000L, 100L, 2000L, 4000L)
        assertEquals(0L, restarted.bytesPerSecond)
        assertTrue(restarted.advanced)
        val resumed = nextDownloadSpeed(100L to 2000L, 2100L, 3000L, restarted.bytesPerSecond)
        assertEquals(2000L, resumed.bytesPerSecond)
        assertTrue(resumed.advanced)
    }

}

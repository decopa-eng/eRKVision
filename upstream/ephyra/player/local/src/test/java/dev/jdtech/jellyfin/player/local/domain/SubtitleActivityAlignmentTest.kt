package dev.jdtech.jellyfin.player.local.domain

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import org.junit.jupiter.api.Test

class SubtitleActivityAlignmentTest {
    private val cues = listOf(
        ActivityInterval(4000, 4900), ActivityInterval(8200, 9600),
        ActivityInterval(14000, 14600), ActivityInterval(18100, 19700),
        ActivityInterval(27000, 28100), ActivityInterval(33500, 34200),
    )

    private fun shifted(delay: Long) =
        cues.map { ActivityInterval(it.startMs + delay, it.endMs + delay) }

    @Test
    fun positiveNegativeAndZeroOffsets() {
        for (delay in listOf(-1700, 0, 2300)) {
            val result = SubtitleActivityAlignment.estimate(cues, shifted(delay.toLong()), 40000, 5000)
            assertEquals(delay, result?.delayMs)
            assertEquals(1.0, result?.overlapScore)
        }
    }

    @Test
    fun silenceAndSparseActivityAreRejected() {
        assertNull(SubtitleActivityAlignment.estimate(cues, emptyList(), 40000, 5000))
        assertNull(SubtitleActivityAlignment.estimate(cues.take(2), cues.take(2), 40000, 5000))
    }

    @Test
    fun ambiguousRepeatedPatternIsRejected() {
        val repeated = (1..7).map { ActivityInterval(it * 4000L, it * 4000L + 1000) }
        assertNull(SubtitleActivityAlignment.estimate(repeated.subList(1, 6), repeated, 40000, 10000))
    }

    @Test
    fun searchBoundaryIsNotAnAcceptedOffset() {
        assertNull(SubtitleActivityAlignment.estimate(cues, shifted(5000), 40000, 5000))
    }

    @Test
    fun clippedAndOverlappingIntervalsPreserveOffsetAndConfidence() {
        val base = cues + ActivityInterval(4300, 4800) + ActivityInterval(39900, 42500)
        // The final cue is clipped at the window boundary. Keep the same evidence
        // inside the window while shifting the main cues.
        val delayed = shifted(2300) + ActivityInterval(6600, 7100)
        val result = SubtitleActivityAlignment.estimate(base, delayed, 40000, 5000)
        assertEquals(2300, result?.delayMs)
        val unchanged = SubtitleActivityAlignment.estimate(
            cues + ActivityInterval(4300, 4800), shifted(2300), 40000, 5000,
        )
        assertEquals(1.0, unchanged?.overlapScore)
        assertEquals(2300, unchanged?.delayMs)
    }

    @Test
    fun shortWindowWithWiderSearchDoesNotAccessOutsideRaster() {
        val short = listOf(
            ActivityInterval(500, 1500), ActivityInterval(2700, 3900),
            ActivityInterval(5200, 6800), ActivityInterval(8100, 9100),
        )
        val speech = short.map { ActivityInterval(it.startMs + 200, it.endMs + 200) }
        val result = SubtitleActivityAlignment.estimate(short, speech, 10000, 30000)
        assertEquals(200, result?.delayMs)
        assertEquals(1.0, result?.overlapScore)
    }

    @Test
    fun malformedIntervalIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            SubtitleActivityAlignment.estimate(listOf(ActivityInterval(1000, 0)), cues, 40000, 5000)
        }
    }
}

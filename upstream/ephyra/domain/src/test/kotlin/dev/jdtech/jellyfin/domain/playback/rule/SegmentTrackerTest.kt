package dev.jdtech.jellyfin.domain.playback.rule

import dev.jdtech.jellyfin.domain.catalog.model.Segment
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType.COMMERCIAL
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType.INTRO
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType.OUTRO
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType.PREVIEW
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType.RECAP
import dev.jdtech.jellyfin.domain.catalog.model.SegmentType.UNKNOWN
import dev.jdtech.jellyfin.domain.playback.model.MediaSegmentAction
import dev.jdtech.jellyfin.domain.playback.model.MediaSegmentAction.ASK
import dev.jdtech.jellyfin.domain.playback.model.MediaSegmentAction.IGNORE
import dev.jdtech.jellyfin.domain.playback.model.MediaSegmentAction.SKIP
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class SegmentTrackerTest {
    private val duration = 1_400_000L // 23:20
    private val recap = Segment(RECAP, startTicks = 0L, endTicks = 30_000L)
    private val intro = Segment(INTRO, startTicks = 60_000L, endTicks = 150_000L)
    private val outro = Segment(OUTRO, startTicks = 1_310_000L, endTicks = 1_398_000L)

    private fun tracker(
        actions: Map<SegmentType, MediaSegmentAction> =
            mapOf(
                INTRO to ASK,
                OUTRO to ASK,
                RECAP to IGNORE,
                PREVIEW to IGNORE,
                COMMERCIAL to IGNORE,
            ),
        buttonDurationMs: Long = 5_000L,
        thresholdMs: Long = 5_000L,
        onlyInPip: Boolean = false,
        segments: List<Segment> = listOf(recap, intro, outro),
    ) =
        SegmentTracker(actions, buttonDurationMs, thresholdMs, onlyInPip).apply {
            setSegments(segments)
        }

    private fun SegmentTracker.at(
        positionMs: Long,
        hasNext: Boolean = true,
        inPip: Boolean = false,
        isPlaying: Boolean = true,
    ) = update(positionMs, duration, hasNext, inPip, isPlaying)

    // --- active segment ---------------------------------------------------------------------

    @Test
    fun `active segment covers start to just before the end`() {
        val t = tracker()
        assertNull(t.activeSegment(59_999L))
        assertEquals(intro, t.activeSegment(60_000L))
        assertEquals(intro, t.activeSegment(149_899L))
        assertNull(t.activeSegment(149_900L))
        assertNull(t.activeSegment(150_000L))
    }

    @Test
    fun `no segments means nothing is ever active`() {
        val t = tracker(segments = emptyList())
        assertNull(t.activeSegment(70_000L))
        assertEquals(SegmentDecision.None, t.at(70_000L))
    }

    @Test
    fun `back-to-back segments hand over at the boundary`() {
        val first = Segment(RECAP, 0L, 20_000L)
        val second = Segment(INTRO, 20_000L, 50_000L)
        val t =
            tracker(actions = mapOf(RECAP to ASK, INTRO to ASK), segments = listOf(first, second))
        assertEquals(first, (t.at(19_000L) as SegmentDecision.Ask).segment)
        val next = t.at(20_000L) as SegmentDecision.Ask
        assertEquals(second, next.segment)
        assertTrue(next.inButtonWindow, message = "entering the second segment opens a new window")
    }

    // --- manual skip admission -------------------------------------------------------------

    @Test
    fun `manual skip only accepts a currently active displayed marker`() {
        val t = tracker()
        assertEquals(SkipTarget.SeekTo(intro.endTicks), t.manualSkipTarget(intro, 60_000L, duration, true))
        assertNull(t.manualSkipTarget(intro, 59_999L, duration, true))
        assertNull(t.manualSkipTarget(intro, 149_900L, duration, true))
        assertNull(t.manualSkipTarget(intro, 150_000L, duration, true))
        assertNull(t.manualSkipTarget(intro, 1_350_000L, duration, true))
    }

    @Test
    fun `manual skip rejects old equal markers after item replacement`() {
        val t = tracker()
        val newIntro = intro.copy()
        t.setSegments(emptyList())
        assertNull(t.manualSkipTarget(intro, 70_000L, duration, true))
        t.setSegments(listOf(newIntro))
        assertNull(t.manualSkipTarget(intro, 70_000L, duration, true))
        assertEquals(SkipTarget.SeekTo(newIntro.endTicks), t.manualSkipTarget(newIntro, 70_000L, duration, true))
    }

    @Test
    fun `manual outro skip retains current queue semantics`() {
        val t = tracker()
        assertEquals(SkipTarget.NextItem, t.manualSkipTarget(outro, 1_350_000L, duration, true))
        assertEquals(SkipTarget.SeekTo(outro.endTicks), t.manualSkipTarget(outro, 1_350_000L, duration, false))
    }

    // --- actions ----------------------------------------------------------------------------

    @Test
    fun `ignored types and types without a setting give nothing`() {
        val t = tracker(segments = listOf(recap, Segment(UNKNOWN, 200_000L, 210_000L)))
        assertEquals(SegmentDecision.None, t.at(10_000L))
        assertEquals(SegmentDecision.None, t.at(205_000L))
    }

    @Test
    fun `isActive is false only when every type is ignored`() {
        assertTrue(tracker().isActive)
        assertFalse(tracker(actions = SegmentType.entries.associateWith { IGNORE }).isActive)
        assertFalse(tracker(actions = emptyMap()).isActive)
    }

    // --- button window ----------------------------------------------------------------------

    @Test
    fun `button shows for the duration after entering, then hides`() {
        val t = tracker()
        assertTrue((t.at(60_000L) as SegmentDecision.Ask).inButtonWindow)
        assertTrue((t.at(64_999L) as SegmentDecision.Ask).inButtonWindow)
        val late = t.at(65_000L) as SegmentDecision.Ask
        assertFalse(late.inButtonWindow)
        assertEquals(
            intro,
            late.segment,
            message = "still in the segment, so the controls can offer it",
        )
    }

    @Test
    fun `seeking into the middle of a segment starts the window there`() {
        val t = tracker()
        assertTrue((t.at(100_000L) as SegmentDecision.Ask).inButtonWindow)
        assertTrue((t.at(104_000L) as SegmentDecision.Ask).inButtonWindow)
        assertFalse((t.at(105_000L) as SegmentDecision.Ask).inButtonWindow)
    }

    @Test
    fun `seeking back inside the segment opens the window again`() {
        val t = tracker()
        t.at(60_000L)
        assertFalse((t.at(80_000L) as SegmentDecision.Ask).inButtonWindow)
        assertTrue((t.at(70_000L) as SegmentDecision.Ask).inButtonWindow)
    }

    @Test
    fun `leaving the segment early hides it and re-entering starts a new window`() {
        val t = tracker()
        t.at(60_000L)
        t.at(80_000L)
        assertEquals(SegmentDecision.None, t.at(200_000L))
        assertTrue((t.at(90_000L) as SegmentDecision.Ask).inButtonWindow)
    }

    @Test
    fun `the button hides when the segment ends`() {
        val t = tracker()
        t.at(146_000L)
        assertEquals(SegmentDecision.None, t.at(149_950L))
    }

    @Test
    fun `a new item forgets the old one's window`() {
        val t = tracker()
        t.at(60_000L)
        t.at(80_000L)
        t.setSegments(listOf(intro))
        assertTrue((t.at(80_000L) as SegmentDecision.Ask).inButtonWindow)
    }

    // --- auto-skip --------------------------------------------------------------------------

    @Test
    fun `auto-skip fires once per entry`() {
        val t = tracker(actions = mapOf(INTRO to SKIP))
        assertEquals(SegmentDecision.AutoSkip(intro, SkipTarget.SeekTo(150_000L)), t.at(60_500L))
        assertEquals(SegmentDecision.None, t.at(61_500L), message = "the seek has not landed yet")
        t.at(200_000L)
        assertTrue(
            t.at(70_000L) is SegmentDecision.AutoSkip,
            message = "seeking back in skips again",
        )
    }

    @Test
    fun `auto-skip only in picture-in-picture asks outside it`() {
        val t = tracker(actions = mapOf(INTRO to SKIP), onlyInPip = true)
        assertTrue(t.at(60_000L, inPip = false) is SegmentDecision.Ask)
        assertTrue(t.at(61_000L, inPip = true) is SegmentDecision.AutoSkip)
    }

    @Test
    fun `inactive segment does not consume automatic skip`() {
        val t = tracker(actions = mapOf(OUTRO to SKIP))
        repeat(3) { assertEquals(SegmentDecision.None, t.at(1_320_000L, isPlaying = false)) }
        assertEquals(SegmentDecision.AutoSkip(outro, SkipTarget.NextItem), t.at(1_320_000L))
        assertEquals(SegmentDecision.None, t.at(1_321_000L))
    }

    @Test
    fun `abandoned skip can retry without releasing a newer equal decision`() {
        val t = tracker(actions = mapOf(OUTRO to SKIP))
        val first = t.at(1_320_000L) as SegmentDecision.AutoSkip
        t.retryAutoSkip(first)
        val second = t.at(1_320_000L) as SegmentDecision.AutoSkip
        assertEquals(first, second)
        assertFalse(first === second)
        t.retryAutoSkip(first)
        assertEquals(SegmentDecision.None, t.at(1_321_000L))
        t.setSegments(listOf(outro))
        val third = t.at(1_320_000L) as SegmentDecision.AutoSkip
        t.retryAutoSkip(second)
        assertEquals(SegmentDecision.None, t.at(1_321_000L))
        t.retryAutoSkip(third)
        assertTrue(t.at(1_321_000L) is SegmentDecision.AutoSkip)
    }

    // --- skip target ------------------------------------------------------------------------

    @Test
    fun `skipping an intro lands at its end`() {
        val decision = tracker().at(70_000L) as SegmentDecision.Ask
        assertEquals(SkipTarget.SeekTo(150_000L), decision.target)
    }

    @Test
    fun `an outro that runs to the end goes to the next item`() {
        val decision = tracker().at(1_320_000L) as SegmentDecision.Ask
        assertEquals(SkipTarget.NextItem, decision.target)
    }

    @Test
    fun `an outro on the last item lands at its end`() {
        val decision = tracker().at(1_320_000L, hasNext = false) as SegmentDecision.Ask
        assertEquals(SkipTarget.SeekTo(1_398_000L), decision.target)
    }

    @Test
    fun `an outro followed by more than the threshold lands at its end`() {
        val t = tracker()
        val early = Segment(OUTRO, 1_300_000L, 1_390_000L) // 10 s before the end
        assertEquals(
            SkipTarget.SeekTo(1_390_000L),
            t.skipTarget(early, duration, hasNextItem = true),
        )
        val closing = Segment(OUTRO, 1_300_000L, 1_395_001L)
        assertEquals(SkipTarget.NextItem, t.skipTarget(closing, duration, hasNextItem = true))
    }

    @Test
    fun `an unknown runtime never goes to the next item`() {
        val t = tracker()
        assertEquals(SkipTarget.SeekTo(1_398_000L), t.skipTarget(outro, 0L, hasNextItem = true))
        assertEquals(
            SkipTarget.SeekTo(1_398_000L),
            t.skipTarget(outro, Long.MIN_VALUE + 1, hasNextItem = true),
        )
    }

    @Test
    fun `only outros go to the next item`() {
        val t = tracker()
        val lateIntro = Segment(INTRO, 1_310_000L, 1_398_000L)
        assertEquals(SkipTarget.SeekTo(1_398_000L), t.skipTarget(lateIntro, duration, true))
    }

    @Test
    fun `automatic outro skip with autoplay off ends the item`() {
        assertEquals(
            SkipTarget.EndItem,
            SegmentTracker.autoSkipTarget(SkipTarget.NextItem, autoPlayNext = false),
        )
        assertEquals(
            SkipTarget.NextItem,
            SegmentTracker.autoSkipTarget(SkipTarget.NextItem, autoPlayNext = true),
        )
        assertEquals(
            SkipTarget.SeekTo(150_000L),
            SegmentTracker.autoSkipTarget(SkipTarget.SeekTo(150_000L), autoPlayNext = false),
        )
    }

    // --- closing outro (#272) ------------------------------------------------------------------

    @Test
    fun `closing outro start is the outro that runs to the end`() {
        val t = tracker(actions = mapOf(OUTRO to IGNORE))
        assertEquals(1_310_000L, t.closingOutroStartMs(duration, hasNextItem = true))
        assertNull(t.closingOutroStartMs(duration, hasNextItem = false))
    }

    @Test
    fun `an outro that ends early does not close the item`() {
        val early = Segment(OUTRO, startTicks = 1_200_000L, endTicks = 1_300_000L)
        val t = tracker(segments = listOf(early))
        assertNull(t.closingOutroStartMs(duration, hasNextItem = true))
    }
}

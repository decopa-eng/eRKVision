package dev.jdtech.jellyfin.domain.playback.rule

import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class ChapterNavigationTest {
    private val chapters = listOf(0L, 10_000L, 20_000L)

    @Test
    fun `selection requires matching item and actual marker`() {
        assertTrue(ChapterNavigation.matchesSelection("episode-a", "episode-a", "episode-a", 10_000L, 10_000L))
        assertTrue(ChapterNavigation.matchesSelection("episode-a", "episode-a", "episode-a", 0L, 0L))
        assertFalse(ChapterNavigation.matchesSelection("episode-a", "episode-b", "episode-b", 10_000L, 10_000L))
        assertFalse(ChapterNavigation.matchesSelection("episode-a", "episode-a", "episode-b", 10_000L, 10_000L))
        assertFalse(ChapterNavigation.matchesSelection("episode-a", "episode-a", null, 10_000L, 10_000L))
        assertFalse(ChapterNavigation.matchesSelection(null, null, null, 0L, 0L))
        assertFalse(ChapterNavigation.matchesSelection("episode-a", "episode-a", "episode-a", 10_000L, 20_000L))
        assertFalse(ChapterNavigation.matchesSelection("episode-a", "episode-a", "episode-a", 10_000L, null))
        assertFalse(ChapterNavigation.matchesSelection("episode-a", "episode-a", "episode-a", -1L, -1L))
    }

    @Test
    fun `exact chapter start belongs to that chapter`() {
        assertEquals(0, ChapterNavigation.currentIndex(chapters, 0L) { it })
        assertEquals(1, ChapterNavigation.currentIndex(chapters, 10_000L) { it })
        assertEquals(2, ChapterNavigation.nextIndex(chapters, 10_000L) { it })
        assertEquals(1, ChapterNavigation.previousIndex(chapters, 20_000L) { it })
    }

    @Test
    fun `next before first marker seeks first marker`() {
        val delayed = listOf(5_000L)
        assertNull(ChapterNavigation.currentIndex(delayed, 0L) { it })
        assertEquals(0, ChapterNavigation.nextIndex(delayed, 0L) { it })
    }

    @Test
    fun `previous restarts current only beyond five seconds`() {
        assertEquals(0, ChapterNavigation.previousIndex(chapters, 15_000L) { it })
        assertEquals(1, ChapterNavigation.previousIndex(chapters, 15_001L) { it })
    }

    @Test
    fun `last and empty navigation retain bounded behavior`() {
        assertEquals(2, ChapterNavigation.nextIndex(chapters, 21_000L) { it })
        assertNull(ChapterNavigation.nextIndex(emptyList<Long>(), 0L) { it })
        assertNull(ChapterNavigation.previousIndex(emptyList<Long>(), 0L) { it })
    }

    @Test
    fun `out of order chapter timestamps retain original server indices`() {
        val markers = listOf(20_000L, 0L, 10_000L)
        assertEquals(2, ChapterNavigation.currentIndex(markers, 12_000L) { it })
        assertEquals(0, ChapterNavigation.nextIndex(markers, 12_000L) { it })
        assertEquals(1, ChapterNavigation.previousIndex(markers, 12_000L) { it })
        assertEquals(2, ChapterNavigation.previousIndex(markers, 16_000L) { it })
        assertFalse(ChapterNavigation.isLast(markers, 12_000L) { it })
        assertTrue(ChapterNavigation.isLast(markers, 20_000L) { it })
        assertEquals(0, ChapterNavigation.nextIndex(markers, 21_000L) { it })
    }

    @Test
    fun `negative markers never become navigation targets`() {
        val markers = listOf(-1000L, 10_000L, -1L, 20_000L)
        assertNull(ChapterNavigation.currentIndex(markers, 0L) { it })
        assertEquals(1, ChapterNavigation.nextIndex(markers, 0L) { it })
        assertEquals(1, ChapterNavigation.previousIndex(markers, 10_000L) { it })
        assertEquals(3, ChapterNavigation.nextIndex(markers, 10_000L) { it })
        assertNull(ChapterNavigation.nextIndex(listOf(-1L), 0L) { it })
        assertFalse(ChapterNavigation.isLast(listOf(-1L), 0L) { it })
    }

    @Test
    fun `duplicate timestamps do not trap navigation at the same chapter time`() {
        val markers = listOf(10_000L, 0L, 10_000L, 20_000L, 20_000L)
        assertEquals(2, ChapterNavigation.currentIndex(markers, 10_000L) { it })
        assertEquals(3, ChapterNavigation.nextIndex(markers, 10_000L) { it })
        assertEquals(1, ChapterNavigation.previousIndex(markers, 10_000L) { it })
        assertEquals(4, ChapterNavigation.nextIndex(markers, 20_000L) { it })
        assertTrue(ChapterNavigation.isLast(markers, 20_000L) { it })
        assertEquals(0, ChapterNavigation.nextIndex(listOf(Long.MAX_VALUE), 0L) { it })
    }

    @Test
    fun `known duration excludes end and beyond end markers without renumbering`() {
        val markers = listOf(30_000L, 0L, 10_000L, 20_000L, 15_000L, -1L)
        val duration = 20_000L
        assertEquals(2, ChapterNavigation.currentIndex(markers, 12_000L, duration) { it })
        assertEquals(4, ChapterNavigation.nextIndex(markers, 12_000L, duration) { it })
        assertEquals(4, ChapterNavigation.currentIndex(markers, 30_000L, duration) { it })
        assertEquals(4, ChapterNavigation.nextIndex(markers, 16_000L, duration) { it })
        assertEquals(2, ChapterNavigation.previousIndex(markers, 16_000L, duration) { it })
        assertFalse(ChapterNavigation.isLast(markers, 12_000L, duration) { it })
        assertTrue(ChapterNavigation.isLast(markers, 16_000L, duration) { it })
    }

    @Test
    fun `no playable marker in a known empty or malformed interval`() {
        for (duration in listOf(0L, -1L, 10_000L)) {
            val markers = listOf(-1L, 10_000L, Long.MAX_VALUE)
            assertNull(ChapterNavigation.currentIndex(markers, Long.MAX_VALUE, duration) { it })
            assertNull(ChapterNavigation.nextIndex(markers, 0L, duration) { it })
            assertNull(ChapterNavigation.previousIndex(markers, Long.MAX_VALUE, duration) { it })
            assertFalse(ChapterNavigation.isLast(markers, Long.MAX_VALUE, duration) { it })
        }
    }

    @Test
    fun `direct start admission preserves unknown duration and rejects known end`() {
        assertFalse(ChapterNavigation.isSeekableStart(-1L, null))
        assertTrue(ChapterNavigation.isSeekableStart(0L, null))
        assertTrue(ChapterNavigation.isSeekableStart(Long.MAX_VALUE, null))
        assertFalse(ChapterNavigation.isSeekableStart(0L, 0L))
        assertTrue(ChapterNavigation.isSeekableStart(19_999L, 20_000L))
        assertFalse(ChapterNavigation.isSeekableStart(20_000L, 20_000L))
        assertFalse(ChapterNavigation.isSeekableStart(Long.MAX_VALUE, 20_000L))
        assertTrue(ChapterNavigation.isSeekableStart(Long.MAX_VALUE - 1, Long.MAX_VALUE))
        assertFalse(ChapterNavigation.isSeekableStart(Long.MAX_VALUE, Long.MAX_VALUE))
        assertEquals(0, ChapterNavigation.nextIndex(listOf(20_000L), 0L, null) { it })
    }

    @Test
    fun `visible rows preserve source indices and server order across rejected markers`() {
        val markers = listOf(-1L, 15_000L, 20_000L, 0L, 30_000L, 15_000L)
        assertEquals(listOf(1, 3, 5), ChapterNavigation.visibleIndices(markers, 20_000L) { it })
        assertEquals(listOf(1, 2, 3, 4, 5), ChapterNavigation.visibleIndices(markers, null) { it })
        assertEquals(emptyList(), ChapterNavigation.visibleIndices(markers, 0L) { it })
        assertEquals(emptyList(), ChapterNavigation.visibleIndices(emptyList<Long>(), 20_000L) { it })
    }

    @Test
    fun `seek bar fractions exclude invalid markers and unknown duration`() {
        val markers = listOf(-1L, 15_000L, 20_000L, 0L, 30_000L, 15_000L)
        assertEquals(listOf(0.75f, 0f, 0.75f), ChapterNavigation.markerFractions(markers, 20_000L) { it })
        assertEquals(emptyList(), ChapterNavigation.markerFractions(markers, 0L) { it })
        assertEquals(emptyList(), ChapterNavigation.markerFractions(markers, Long.MIN_VALUE + 1) { it })
        assertEquals(emptyList(), ChapterNavigation.markerFractions(listOf(20_000L), 20_000L) { it })
    }

    @Test
    fun `timeline duration updates preserve source indices and reject foreign items`() {
        val markers = listOf(-1L, 15_000L, 0L, 20_000L, 30_000L)
        val unknown = ChapterNavigation.Timeline("episode-a")
        val known = unknown.copy(durationMs = 20_000L)
        assertEquals(listOf(1, 2, 3, 4), unknown.visibleIndices("episode-a", markers) { it })
        assertEquals(emptyList(), unknown.markerFractions("episode-a", markers) { it })
        assertEquals(listOf(1, 2), known.visibleIndices("episode-a", markers) { it })
        assertEquals(listOf(0.75f, 0f), known.markerFractions("episode-a", markers) { it })
        assertEquals(emptyList(), known.visibleIndices("episode-b", markers) { it })
        assertEquals(emptyList(), known.markerFractions("episode-b", markers) { it })
        assertEquals(emptyList(), known.visibleIndices(null, markers) { it })
        assertEquals(emptyList(), ChapterNavigation.Timeline().visibleIndices(null, markers) { it })
        assertEquals(listOf(2), known.copy(durationMs = 10_000L).visibleIndices("episode-a", markers) { it })
    }

    @Test
    fun `previous threshold does not overflow at large chapter starts`() {
        assertEquals(0, ChapterNavigation.previousIndex(listOf(0L, Long.MAX_VALUE - 2), Long.MAX_VALUE) { it })
    }
}

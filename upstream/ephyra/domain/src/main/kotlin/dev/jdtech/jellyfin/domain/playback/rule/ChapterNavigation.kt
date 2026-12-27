package dev.jdtech.jellyfin.domain.playback.rule

/** Navigation over chapter starts in playlist order, in milliseconds. */
object ChapterNavigation {
    /** Reject a dialog selection that no longer belongs to the playing item and marker. */
    fun matchesSelection(
        expectedItemId: String?,
        stateItemId: String?,
        playingItemId: String?,
        expectedStartMs: Long,
        actualStartMs: Long?,
    ): Boolean =
        expectedItemId != null && expectedItemId == stateItemId && expectedItemId == playingItemId &&
            expectedStartMs >= 0 && expectedStartMs == actualStartMs

    fun <T> currentIndex(chapters: List<T>, positionMs: Long, start: (T) -> Long): Int? =
        chapters.indices.reversed().firstOrNull { start(chapters[it]) <= positionMs }

    fun <T> nextIndex(chapters: List<T>, positionMs: Long, start: (T) -> Long): Int? {
        if (chapters.isEmpty()) return null
        return minOf(chapters.lastIndex, (currentIndex(chapters, positionMs, start) ?: -1) + 1)
    }

    fun <T> previousIndex(chapters: List<T>, positionMs: Long, start: (T) -> Long): Int? {
        val current = currentIndex(chapters, positionMs, start) ?: return null
        val chapterStart = start(chapters[current])
        // Subtract from the current position, rather than overflowing chapterStart + 5 seconds.
        return if (chapterStart >= 0 && positionMs - chapterStart > 5_000L) current
        else maxOf(0, current - 1)
    }
}

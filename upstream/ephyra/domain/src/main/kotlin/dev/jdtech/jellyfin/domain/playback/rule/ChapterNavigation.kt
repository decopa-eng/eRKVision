package dev.jdtech.jellyfin.domain.playback.rule

/** Navigation over chapter start timestamps in milliseconds, retaining original marker indices. */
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

    /** Select the latest valid timestamp at or before the position, not the last list entry. */
    fun <T> currentIndex(chapters: List<T>, positionMs: Long, start: (T) -> Long): Int? {
        var best: Int? = null
        var bestStart = -1L
        for ((index, chapter) in chapters.withIndex()) {
            val timestamp = start(chapter)
            if (timestamp >= 0 && timestamp <= positionMs && timestamp >= bestStart) {
                best = index
                bestStart = timestamp
            }
        }
        return best
    }

    fun <T> nextIndex(chapters: List<T>, positionMs: Long, start: (T) -> Long): Int? {
        var next: Int? = null
        var nextStart = Long.MAX_VALUE
        for ((index, chapter) in chapters.withIndex()) {
            val timestamp = start(chapter)
            if (timestamp >= 0 && timestamp > positionMs && (next == null || timestamp < nextStart)) {
                next = index
                nextStart = timestamp
            }
        }
        return next ?: currentIndex(chapters, positionMs, start)
    }

    fun <T> previousIndex(chapters: List<T>, positionMs: Long, start: (T) -> Long): Int? {
        val current = currentIndex(chapters, positionMs, start) ?: return null
        val chapterStart = start(chapters[current])
        // Both values are nonnegative; subtraction cannot overflow.
        return if (positionMs - chapterStart > 5_000L) current
        else currentIndex(chapters, chapterStart - 1, start) ?: current
    }

    fun <T> isLast(chapters: List<T>, positionMs: Long, start: (T) -> Long): Boolean {
        val current = currentIndex(chapters, positionMs, start) ?: return false
        return nextIndex(chapters, positionMs, start) == current
    }
}

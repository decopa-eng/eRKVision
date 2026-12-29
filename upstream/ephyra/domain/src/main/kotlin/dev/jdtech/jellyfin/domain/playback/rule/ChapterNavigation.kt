package dev.jdtech.jellyfin.domain.playback.rule

/** Navigation over chapter start timestamps in milliseconds, retaining original marker indices. */
object ChapterNavigation {
    /** Item-bound duration snapshot. Unknown duration is null, not a zero-length item. */
    data class Timeline(val itemId: String? = null, val durationMs: Long? = null) {
        fun owns(expectedItemId: String?): Boolean = expectedItemId != null && expectedItemId == itemId

        fun <T> visibleIndices(expectedItemId: String?, chapters: List<T>, start: (T) -> Long): List<Int> =
            if (owns(expectedItemId)) ChapterNavigation.visibleIndices(chapters, durationMs, start) else emptyList()

        fun <T> markerFractions(expectedItemId: String?, chapters: List<T>, start: (T) -> Long): List<Float> =
            if (owns(expectedItemId)) ChapterNavigation.markerFractions(chapters, durationMs ?: 0L, start) else emptyList()
    }

    /** A chapter must start inside playable media. Null means duration is not known yet. */
    fun isSeekableStart(startMs: Long, durationMs: Long?): Boolean =
        startMs >= 0 && (durationMs == null || startMs < durationMs)

    /** Indices into the original server list, never compacted or renumbered. */
    fun <T> visibleIndices(chapters: List<T>, durationMs: Long?, start: (T) -> Long): List<Int> =
        chapters.indices.filter { isSeekableStart(start(chapters[it]), durationMs) }

    /** No seek-bar fractions until the playable duration is known and positive. */
    fun <T> markerFractions(chapters: List<T>, durationMs: Long, start: (T) -> Long): List<Float> =
        if (durationMs <= 0L) emptyList()
        else visibleIndices(chapters, durationMs, start).map {
            (start(chapters[it]).toDouble() / durationMs.toDouble()).toFloat()
        }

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
    fun <T> currentIndex(chapters: List<T>, positionMs: Long, durationMs: Long? = null, start: (T) -> Long): Int? {
        var best: Int? = null
        var bestStart = -1L
        for ((index, chapter) in chapters.withIndex()) {
            val timestamp = start(chapter)
            if (isSeekableStart(timestamp, durationMs) && timestamp <= positionMs && timestamp >= bestStart) {
                best = index
                bestStart = timestamp
            }
        }
        return best
    }

    fun <T> nextIndex(chapters: List<T>, positionMs: Long, durationMs: Long? = null, start: (T) -> Long): Int? {
        var next: Int? = null
        var nextStart = Long.MAX_VALUE
        for ((index, chapter) in chapters.withIndex()) {
            val timestamp = start(chapter)
            if (isSeekableStart(timestamp, durationMs) && timestamp > positionMs && (next == null || timestamp < nextStart)) {
                next = index
                nextStart = timestamp
            }
        }
        return next ?: currentIndex(chapters, positionMs, durationMs, start)
    }

    fun <T> previousIndex(chapters: List<T>, positionMs: Long, durationMs: Long? = null, start: (T) -> Long): Int? {
        val current = currentIndex(chapters, positionMs, durationMs, start) ?: return null
        val chapterStart = start(chapters[current])
        // Both values are nonnegative; subtraction cannot overflow.
        return if (positionMs - chapterStart > 5_000L) current
        else currentIndex(chapters, chapterStart - 1, durationMs, start) ?: current
    }

    fun <T> isLast(chapters: List<T>, positionMs: Long, durationMs: Long? = null, start: (T) -> Long): Boolean {
        val current = currentIndex(chapters, positionMs, durationMs, start) ?: return false
        return nextIndex(chapters, positionMs, durationMs, start) == current
    }
}

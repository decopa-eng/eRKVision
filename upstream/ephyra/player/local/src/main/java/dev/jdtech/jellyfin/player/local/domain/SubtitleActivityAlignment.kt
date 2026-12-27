package dev.jdtech.jellyfin.player.local.domain

import kotlin.math.abs

/** Half-open activity interval on the same media timeline, in milliseconds. */
internal data class ActivityInterval(val startMs: Long, val endMs: Long)

internal data class SubtitleAlignment(val delayMs: Int, val overlapScore: Double, val peakMargin: Double)

/** Constant-offset proposal only. Input speech activity must come from a separate verified detector.
 * Positive delay moves subtitle cues later. No audio decoding, I/O, or automatic application here.
 */
internal object SubtitleActivityAlignment {
    private const val STEP_MS = 100
    private const val MAX_WINDOW_MS = 600_000
    private const val MAX_SHIFT_MS = 30_000
    private const val MAX_INTERVALS = 5_000

    fun estimate(
        subtitles: List<ActivityInterval>,
        speech: List<ActivityInterval>,
        windowMs: Int,
        maxShiftMs: Int = MAX_SHIFT_MS,
    ): SubtitleAlignment? {
        require(windowMs in 10_000..MAX_WINDOW_MS && windowMs % STEP_MS == 0)
        require(maxShiftMs in STEP_MS..MAX_SHIFT_MS && maxShiftMs % STEP_MS == 0)
        require(subtitles.size <= MAX_INTERVALS && speech.size <= MAX_INTERVALS)
        val bins = windowMs / STEP_MS
        val a = raster(subtitles, bins)
        val b = raster(speech, bins)
        val na = a.count { it }
        val nb = b.count { it }
        if (na < 30 || nb < 30 || na > bins * 0.75 || nb > bins * 0.75 ||
            runs(a) < 3 || runs(b) < 3) return null
        val range = maxShiftMs / STEP_MS
        val scores = DoubleArray(range * 2 + 1)
        // Visit only occupied subtitle bins. Silent bins can never add overlap.
        // Reuse a compact primitive array across every tested shift.
        val active = IntArray(na)
        var next = 0
        for (i in a.indices) if (a[i]) active[next++] = i
        for (shift in -range..range) {
            var overlap = 0
            for (i in active) {
                val j = i + shift
                if (j < 0) continue
                if (j >= bins) break
                if (b[j]) overlap++
            }
            // Fixed denominator penalizes moving evidence outside the window.
            scores[shift + range] = 2.0 * overlap / (na + nb)
        }
        val best = scores.indices.maxByOrNull { scores[it] } ?: return null
        val peak = scores[best]
        // Adjacent samples represent one broad peak, not independent evidence.
        val rival = scores.indices.filter { abs(it - best) >= 5 }.maxOfOrNull { scores[it] } ?: return null
        val margin = peak - rival
        if (peak < 0.62 || margin < 0.08 || best == 0 || best == scores.lastIndex) return null
        return SubtitleAlignment((best - range) * STEP_MS, peak, margin)
    }

    private fun raster(intervals: List<ActivityInterval>, bins: Int): BooleanArray {
        val window = bins.toLong() * STEP_MS
        val delta = IntArray(bins + 1)
        for (interval in intervals) {
            require(interval.startMs >= 0 && interval.endMs > interval.startMs)
            val start = interval.startMs.coerceAtMost(window)
            val end = interval.endMs.coerceAtMost(window)
            // Mark bins whose center lies in the interval. Merge overlaps by union.
            val first = ((start + STEP_MS / 2 - 1) / STEP_MS).toInt()
            val last = ((end + STEP_MS / 2 - 1) / STEP_MS).toInt()
            if (first < last) {
                delta[first]++
                delta[last]--
            }
        }
        var active = 0
        return BooleanArray(bins) { i ->
            active += delta[i]
            active > 0
        }
    }

    private fun runs(activity: BooleanArray): Int = activity.indices.count { i ->
        activity[i] && (i == 0 || !activity[i - 1])
    }
}

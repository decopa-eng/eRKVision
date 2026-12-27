package dev.jdtech.jellyfin.player.local.domain

import kotlin.random.Random
import kotlin.system.measureNanoTime

// Descriptive local JVM microbenchmark, not device CPU or end-to-end latency.
fun main() {
    val window = 600_000
    val shift = 30_000
    val repeats = 5
    val samples = 11
    for (density in listOf(10, 30, 60, 70)) {
        val random = Random(377 + density)
        val cues = List(60) { block ->
            val start = (block * 100 + random.nextInt(0, 99 - density)) * 100L
            ActivityInterval(start, start + density * 100L)
        }
        val speech = cues.map { ActivityInterval(it.startMs + 1300, it.endMs + 1300) }
        val expected = ReferenceAlignment.estimate(cues, speech, window, shift)
        check(expected == SubtitleActivityAlignment.estimate(cues, speech, window, shift))
        fun old() { check(ReferenceAlignment.estimate(cues, speech, window, shift) == expected) }
        fun new() { check(SubtitleActivityAlignment.estimate(cues, speech, window, shift) == expected) }
        repeat(25) { old(); new() }
        val before = mutableListOf<Long>()
        val after = mutableListOf<Long>()
        repeat(samples) { i ->
            if (i % 2 == 0) {
                before += measureNanoTime { repeat(repeats) { old() } }
                after += measureNanoTime { repeat(repeats) { new() } }
            } else {
                after += measureNanoTime { repeat(repeats) { new() } }
                before += measureNanoTime { repeat(repeats) { old() } }
            }
        }
        fun median(values: List<Long>) = values.sorted()[samples / 2].toDouble() / repeats
        val a = median(before); val b = median(after)
        println("density=$density old_ns=$a new_ns=$b ratio=${b/a} before=$before after=$after result=$expected")
    }
}

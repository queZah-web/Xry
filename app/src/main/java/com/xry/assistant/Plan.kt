package com.xry.assistant

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/** [error] is how far, in pixels, a sampled curve may stray; [spacing] caps the distance between touch points. */
enum class Speed(val label: String, val error: Float, val spacing: Float, val gapMs: Long) {
    FAST("سريع", 1.2f, 110f, 16), BALANCED("متوازن", 0.5f, 60f, 30), PRECISE("دقيق", 0.2f, 26f, 50)
}

/** Strokes sent to the system together, played one after another. */
class Batch(val color: Int, val strokes: List<Stroke>, val starts: LongArray, val durations: LongArray) {
    val millis = starts.last() + durations.last()
}

/** Times the strokes. Android reports the finger position only once per [sampleMs], so tight curves must be drawn slower. */
class Plan(strokes: List<Stroke>, private val speed: Speed, private val sampleMs: Long) {
    val batches: List<Batch> = buildList {
        var i = 0
        while (i < strokes.size) {
            val first = i
            val starts = ArrayList<Long>(); val durations = ArrayList<Long>()
            var clock = 0L
            while (i < strokes.size && i - first < MAX_STROKES && strokes[i].color == strokes[first].color && (i == first || clock < MAX_BATCH_MS)) {
                val d = duration(strokes[i])
                starts += clock; durations += d
                clock += d + speed.gapMs
                i++
            }
            add(Batch(strokes[first].color, strokes.subList(first, i), starts.toLongArray(), durations.toLongArray()))
        }
    }

    val millis: Long = batches.sumOf { it.millis + speed.gapMs + DISPATCH_MS } +
        batches.zipWithNext().count { (a, b) -> a.color != b.color } * COLOR_MS

    private fun duration(s: Stroke): Long {
        val p = s.points
        var turn = 0.0
        for (i in 2 until p.size - 2 step 2) {
            var a = atan2(p[i + 3] - p[i + 1], p[i + 2] - p[i]) - atan2(p[i + 1] - p[i - 1], p[i] - p[i - 2])
            if (a > PI) a -= (2 * PI).toFloat() else if (a < -PI) a += (2 * PI).toFloat()
            turn += abs(a)
        }
        // A chord of length c on radius r strays by c² / 8r.
        val radius = if (turn < 0.05) Float.MAX_VALUE else (s.length / turn).toFloat()
        val spacing = sqrt(8f * radius.coerceAtMost(1e6f) * speed.error).coerceIn(2.5f, speed.spacing)
        return (max(3f, s.length / spacing + 1) * sampleMs).toLong().coerceAtMost(20_000)
    }

    companion object {
        /** Android accepts at most 20 strokes in one gesture. */
        const val MAX_STROKES = 18
        private const val MAX_BATCH_MS = 1500L
        private const val DISPATCH_MS = 20L
        const val COLOR_MS = 500L
    }
}

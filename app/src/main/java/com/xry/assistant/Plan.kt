package com.xry.assistant

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/** [error] is how far, in pixels, a sampled curve may stray; [spacing] caps the distance between touch points. */
enum class Speed(val label: String, val error: Float, val spacing: Float, val gapMs: Long) {
    FAST("سريع", 1.2f, 40f, 16), BALANCED("متوازن", 0.5f, 30f, 30), PRECISE("دقيق", 0.2f, 16f, 50)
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
        // Android extrapolates a moving finger by up to half a sample, so on radius r the line strays by about c² / 3r.
        val spacing = sqrt(3f * tightRadius(s.points) * speed.error).coerceIn(2.5f, speed.spacing)
        // A whole number of samples puts the last one exactly on the end; otherwise extrapolation overshoots it.
        val samples = ceil(s.length / spacing).toLong().coerceIn(3, 20_000 / sampleMs)
        return samples * sampleMs
    }

    /** The finger moves at one speed along a stroke, so its tighter bends decide that speed, not the average one. */
    private fun tightRadius(p: FloatArray): Float {
        val n = p.size / 2
        val reach = 4
        if (n < 2 * reach + 1) return if (n <= 2) FLAT else 20f
        val bends = FloatArray(n - 2 * reach) { k ->
            val i = k + reach
            val ax = p[2 * i] - p[2 * (i - reach)]; val ay = p[2 * i + 1] - p[2 * (i - reach) + 1]
            val bx = p[2 * (i + reach)] - p[2 * i]; val by = p[2 * (i + reach) + 1] - p[2 * i + 1]
            abs(atan2(ax * by - ay * bx, ax * bx + ay * by)) * 2 / (hypot(ax, ay) + hypot(bx, by) + 1e-3f)
        }.apply { sort() }
        return 1 / max(bends[(bends.size - 1) * 85 / 100], 1 / FLAT)
    }

    companion object {
        private const val FLAT = 1e5f

        /** Android accepts at most 20 strokes in one gesture. */
        const val MAX_STROKES = 18
        private const val MAX_BATCH_MS = 1500L
        private const val DISPATCH_MS = 20L
        const val COLOR_MS = 500L
    }
}

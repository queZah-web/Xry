package com.xry.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class DrawingTest {
    private fun picture(w: Int = 200, h: Int = 200, rgb: (Int, Int) -> Int) = Pixels(w, h, IntArray(w * h) { rgb(it % w, it / w) })
    private fun List<Stroke>.points() = flatMap { s -> (s.points.indices step 2).map { s.points[it] to s.points[it + 1] } }

    @Test fun outlinesFollowTheShape() {
        val disc = picture { x, y -> if (hypot(x - 100f, y - 100f) < 60) 0x202020 else 0xFFFFFF }
        val strokes = Artist(disc, 0.6f, 3f).draw(Style.LINES)
        assertTrue(strokes.points().all { (x, y) -> abs(hypot(x - 100, y - 100) - 60) < 4 })
        assertTrue(strokes.sumOf { it.length.toDouble() } > 300)
    }

    @Test fun darkerAreasGetMoreInk() {
        val halves = picture { x, y -> if (y < 20) 0xFFFFFF else if (x < 100) 0x303030 else 0xB0B0B0 }
        val p = Artist(halves, 0.5f, 2f).draw(Style.SHADED).points()
        assertTrue(p.count { it.first < 90 } > 2 * p.count { it.first > 110 })
    }

    @Test fun fillsStayInsideTheirArea() {
        val square = picture { x, y -> if (x in 50..149 && y in 50..149) 0xE01010 else 0xFFFFFF }
        val red = Artist(square, 0.5f, 4f).draw(Style.COLOR, intArrayOf(0x000000, 0xFF0000)).filter { it.color == 1 }
        assertTrue(red.size >= 25)
        assertTrue(red.points().all { (x, y) -> x in 49f..151f && y in 49f..151f })
    }

    @Test fun similarShadesMergeButRealEdgesStay() {
        // A soft gradient beside a clearly different square.
        val soft = picture { x, y -> if (x in 120..170 && y in 60..140) 0x2040D0 else (90 + x / 3).let { it shl 16 or (it shl 8) or it } }
        val palette = intArrayOf(0x606060, 0x7F7F7F, 0x9A9A9A, 0x2040D0)
        fun colors(merge: Float) = Artist(soft, 0.5f, 3f, merge, outline = false).run { draw(Style.COLOR, palette); areas!!.distinct() }
        assertEquals(4, colors(0f).size)
        assertTrue("${colors(1f)}", colors(1f).size < 4)
        assertTrue(3 in colors(1f))
    }

    @Test fun blankPictureDrawsNothing() =
        Style.entries.forEach { assertEquals(0, Artist(picture { _, _ -> 0xFFFFFF }, 1f, 3f).draw(it, intArrayOf(0), bucket = true).size) }

    @Test fun plansRespectSystemLimits() {
        val strokes = List(100) { Stroke(floatArrayOf(0f, it.toFloat(), 300f, it.toFloat()), it / 50) }
        val batches = Plan(strokes, Speed.FAST, 16).batches
        assertEquals(strokes, batches.flatMap { it.strokes })
        for (b in batches) {
            assertTrue(b.strokes.size <= 20 && b.strokes.all { it.color == b.color })
            assertTrue(b.durations.all { it % 16 == 0L })
            for (i in 1 until b.strokes.size) assertTrue(b.starts[i] > b.starts[i - 1] + b.durations[i - 1])
        }
    }

    @Test fun tightCurvesAreDrawnSlower() {
        fun arc(r: Float) = Stroke(FloatArray(200) { i -> val t = i / 2 * (100 / r / 99); if (i % 2 == 0) r * kotlin.math.cos(t) else r * kotlin.math.sin(t) })
        fun millis(s: Stroke) = Plan(listOf(s), Speed.BALANCED, 16).batches.single().millis
        assertTrue(millis(arc(8f)) > 2 * millis(arc(200f)))
    }

    @Test fun longLinesAreSplitWithoutGaps() {
        val spiral = Stroke(FloatArray(20000) { i -> val t = i / 2 * 0.05f; 600 + t * if (i % 2 == 0) kotlin.math.cos(t) else kotlin.math.sin(t) })
        val batches = Plan(listOf(spiral), Speed.BALANCED, 16).batches
        assertTrue(batches.size > 1 && batches.all { it.millis < 25_000 })
        val parts = batches.flatMap { it.strokes }
        for ((a, b) in parts.zipWithNext()) assertEquals(a.points.takeLast(2), b.points.take(2))
        assertEquals(spiral.length, parts.sumOf { it.length.toDouble() }.toFloat(), 1f)
    }

    @Test fun facesGetFinerLines() {
        // Faint short marks: too weak for the normal setting, but not inside the focus area.
        val rgb = IntArray(200 * 200) { val x = it % 200; val y = it / 200; if (y < 8) 0 else if (x % 20 in 8..9 && y % 60 in 10..48) 0xC8C8C8 else 0xFFFFFF }
        val focus = FloatArray(200 * 200) { if (it % 200 < 100) 1f else 0f }
        val lines = Artist(Pixels(200, 200, rgb, focus), 0.3f, 2f).draw(Style.LINES).points().filter { it.second > 15 }
        assertTrue("${lines.count { it.first < 95 }} vs ${lines.count { it.first > 105 }}", lines.count { it.first < 95 } > 5 * lines.count { it.first > 105 } + 10)
    }

    @Test fun understandsRequests() {
        assertEquals("أسد", Request.subject("ارسم لي أسد."))
        assertEquals("قطة", Request.subject("ارسملي بزونة"))
        assertEquals("برج إيفل", Request.subject("ممكن ارسم صورة برج إيفل"))
        assertEquals("سيارة", Request.subject("سيارة"))
    }
}

package com.xry.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

/** A tiny paint app with a hard round brush and a four-way paint bucket. */
private class Paper(val w: Int, val h: Int, val pen: Float) {
    val rgb = IntArray(w * h) { 0xFFFFFF }

    fun brush(s: Stroke, color: Int) {
        val p = s.points
        for (i in 0 until p.size - 2 step 2) {
            val steps = (hypot(p[i + 2] - p[i], p[i + 3] - p[i + 1]) * 3).toInt() + 1
            for (k in 0..steps) dot(p[i] + (p[i + 2] - p[i]) * k / steps, p[i + 1] + (p[i + 3] - p[i + 1]) * k / steps, color)
        }
    }

    private fun dot(cx: Float, cy: Float, color: Int) {
        val r = pen / 2
        for (y in (cy - r).toInt() - 1..(cy + r).toInt() + 1) for (x in (cx - r).toInt() - 1..(cx + r).toInt() + 1)
            if (x in 0 until w && y in 0 until h && hypot(x + 0.5f - cx, y + 0.5f - cy) <= r) rgb[y * w + x] = color
    }

    fun bucket(s: Stroke, color: Int): Int {
        val start = s.points[1].toInt() * w + s.points[0].toInt()
        val old = rgb[start]
        if (old == color) return 0
        val stack = ArrayDeque(listOf(start)); rgb[start] = color
        var n = 1
        while (stack.isNotEmpty()) {
            val i = stack.removeLast()
            for (j in listOf(if (i % w > 0) i - 1 else -1, if (i % w < w - 1) i + 1 else -1, i - w, i + w))
                if (j in rgb.indices && rgb[j] == old) { rgb[j] = color; n++; stack.addLast(j) }
        }
        return n
    }

    fun shot() = Pixels(w, h, rgb.copyOf())
}

class ScreenTest {
    private val palette = intArrayOf(0x000000, 0xE02020, 0x2060E0)

    /** A red ring and a blue square touching it, so there is a hole and a shared border. */
    private val scene = Pixels(240, 240, IntArray(240 * 240) {
        val x = it % 240; val y = it / 240; val d = hypot(x - 100f, y - 120f)
        if (d in 35f..80f) 0xE02020 else if (x in 170..225 && y in 90..200) 0x2060E0 else 0xFFFFFF
    })

    @Test fun bucketFillsWithoutLeaking() {
        val strokes = Artist(scene, 0.5f, 4f).draw(Style.COLOR, palette, bucket = true).filter { it.color != 0 }
        assertEquals(2, strokes.count { it.fill != null })
        val paper = Paper(240, 240, 4f)
        for (s in strokes) {
            val fill = s.fill
            if (fill == null) paper.brush(s, palette[s.color])
            else { val n = paper.bucket(s, palette[s.color]); assertTrue("$n for ${fill.area}", n > fill.area * 0.6f && n < fill.area * 1.1f) }
        }
        val wrong = paper.rgb.indices.count { paper.rgb[it] != scene.rgb[it] }
        assertTrue("$wrong wrong", wrong < 1200)
    }

    @Test fun brushedColoursTouchWithoutGaps() {
        val artist = Artist(scene, 0.5f, 4f, outline = false)
        val strokes = artist.draw(Style.COLOR, palette)
        assertEquals(strokes.size, artist.fills)
        val paper = Paper(240, 240, 4f)
        strokes.forEach { paper.brush(it, palette[it.color]) }
        // Deep inside each colour and on the border the two share, nothing stays white.
        val bare = paper.rgb.indices.count { i ->
            val x = i % 240; val y = i / 240
            paper.rgb[i] == 0xFFFFFF && (-2..2).all { dy -> (-2..2).all { dx -> scene.rgb[(y + dy).coerceIn(0, 239) * 240 + (x + dx).coerceIn(0, 239)] != 0xFFFFFF } }
        }
        assertTrue("$bare bare", bare < 12)
    }

    @Test fun tidiesGapsBetweenColours() {
        val target = IntArray(200 * 100) { if (it % 200 < 100) 1 else 2 }
        val paper = Paper(200, 100, 4f)
        for (i in target.indices) paper.rgb[i] = palette[target[i]]
        // A pale ridge on the border, a scratch inside, and a harmless mixture of both colours.
        for (y in 5..94) { paper.rgb[y * 200 + 99] = 0xF0E8E8; paper.rgb[y * 200 + 40] = 0xFFFFFF }
        paper.rgb[50 * 200 + 100] = 0x804088
        val strokes = Screen.tidy(target, palette, paper.shot(), 4f) { false }
        assertTrue("${strokes.size}", strokes.size in 2..6)
        strokes.forEach { paper.brush(it, palette[it.color]) }
        assertEquals(0, Screen.tidy(target, palette, paper.shot(), 4f) { false }.size)
        assertTrue(target.indices.count { Screen.gap(paper.rgb[it], palette[target[it]]) > 60 } < 200)
        // A page that looks nothing like the drawing is left alone.
        assertEquals(0, Screen.tidy(target, palette, Paper(200, 100, 4f).shot(), 4f) { false }.size)
    }

    @Test fun measuresTheBrush() {
        for (pen in listOf(3f, 7f, 18f)) for (path in listOf(floatArrayOf(60f, 60f, 60.5f, 60.5f), floatArrayOf(40f, 50f, 70f, 60f, 90f, 80f))) {
            val paper = Paper(130, 130, pen); val before = paper.shot()
            paper.brush(Stroke(path), 0x3050A0)
            val ink = Screen.ink(before, paper.shot(), path)
            assertNotNull(ink)
            assertEquals(pen, ink!!.width, pen * 0.15f + 0.3f)
            assertEquals(0x3050A0, ink.rgb)
        }
        val still = Paper(100, 100, 3f).shot()
        assertNull(Screen.ink(still, still, floatArrayOf(5f, 5f, 9f, 9f)))
        assertNull(Screen.ink(still, Pixels(100, 100, IntArray(10000)), floatArrayOf(5f, 5f, 9f, 9f)))
    }

    @Test fun findsWhatIsMissing() {
        val strokes = List(8) { Stroke(floatArrayOf(20f, 20f + it * 20, 180f, 20f + it * 20)) }
        val paper = Paper(200, 200, 4f); val before = paper.shot()
        strokes.forEachIndexed { i, s -> if (i == 2) return@forEachIndexed else if (i == 5) paper.brush(Stroke(floatArrayOf(20f, 120f, 90f, 120f)), 0) else paper.brush(s, 0) }
        fun missing() = Screen.missing(strokes, 4f, 200, 200, { 0 }, { x, y -> paper.rgb[y * 200 + x] }, { x, y -> before.rgb[y * 200 + x] })
        val gaps = missing()
        assertEquals(2, gaps.size)
        assertTrue(gaps[0].length > 150 && gaps[0].points[1] == 60f)
        assertTrue(abs(gaps[1].points[0] - 92f) < 5 && gaps[1].points[1] == 120f)
        gaps.forEach { paper.brush(it, 0) }
        assertEquals(0, missing().size)
    }

    @Test fun coveredPaintIsNotMissing() {
        val under = Stroke(floatArrayOf(20f, 50f, 180f, 50f), 1); val over = Stroke(floatArrayOf(100f, 10f, 100f, 90f), 0)
        val paper = Paper(200, 100, 6f)
        paper.brush(under, palette[1]); paper.brush(over, palette[0])
        assertEquals(0, Screen.missing(listOf(under, over), 6f, 200, 100, { palette[it.color] }, { x, y -> paper.rgb[y * 200 + x] }, { _, _ -> 0xFFFFFF }).size)
    }

    @Test fun findsRoundAndTouchingPalettes() {
        val colors = List(12) { (it * 0x14A5C3 + 0x201040) and 0xFFFFFF }
        val round = Pixels(540, 900, IntArray(540 * 900) {
            val x = it % 540; val y = it / 540
            val c = (x - 45) / 75; val r = (y - 700) / 75
            if (x >= 45 && y >= 700 && c < 6 && r < 2 && hypot(x - 82f - c * 75, y - 737f - r * 75) < 28) colors[r * 6 + c]
            // A picture on the canvas must not be mistaken for the palette.
            else if (hypot(x - 270f, y - 300f) < 60) 0xFF8800 else 0xF4F4F4
        })
        val found = Screen.palette(round, 1.5f)
        assertEquals(colors, found.map { it.rgb })
        assertTrue(abs(found[7].x - 157) < 2 && abs(found[7].y - 812) < 2)
        val strip = Pixels(540, 900, IntArray(540 * 900) { if (it / 540 in 33..92) colors[it % 540 / 45] else 0xFFFFFF })
        assertEquals(12, Screen.palette(strip, 1.5f).size)
        assertEquals(0, Screen.palette(Pixels(540, 900, IntArray(540 * 900) { 0xFFFFFF }), 1.5f).size)
    }
}

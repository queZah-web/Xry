package com.xry.assistant

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** What a brush leaves on the canvas: its [width] in screen pixels and its colour. */
class Ink(val width: Float, val rgb: Int)

/** A colour button on the screen of the drawing app. */
class Swatch(val x: Float, val y: Float, val rgb: Int)

/** Reads the drawing app's screen from screenshots. Pure Kotlin, so it runs in unit tests. */
object Screen {
    /** The largest difference between two colours in any channel. */
    fun gap(a: Int, b: Int) = max(abs((a shr 16 and 255) - (b shr 16 and 255)), max(abs((a shr 8 and 255) - (b shr 8 and 255)), abs((a and 255) - (b and 255))))

    /**
     * Measures the brush from one [path] drawn between two shots of the same area.
     * Null when nothing was drawn, or when so much changed that the mark cannot be told apart.
     */
    fun ink(before: Pixels, after: Pixels, path: FloatArray): Ink? {
        val w = before.w; val h = before.h
        val change = IntArray(w * h) { gap(before.rgb[it], after.rgb[it]) }
        val strong = change.filter { it > 24 }.sorted().let { if (it.size < 4) return null else it[it.size * 9 / 10] }
        val edge = (0 until w).flatMap { listOf(it, (h - 1) * w + it) } + (0 until h).flatMap { listOf(it * w, it * w + w - 1) }
        if (edge.count { change[it] > 24 } > edge.size / 20) return null
        // Adding up partly covered pixels measures the area more finely than counting whole ones.
        var area = 0.0
        for (c in change) if (c > 8) area += min(1f, c.toFloat() / strong)
        val length = Stroke(path).length.toDouble()
        // A round brush covers length × width plus two half discs.
        val width = (sqrt(length * length + PI * area) - length) * 2 / PI
        val solid = change.indices.filter { change[it] >= strong * 0.9f }
        fun middle(shift: Int) = solid.map { after.rgb[it] shr shift and 255 }.sorted()[solid.size / 2]
        return Ink(width.toFloat(), (middle(16) shl 16) or (middle(8) shl 8) or middle(0))
    }

    /**
     * The parts of [strokes] that are missing on the canvas. [expected] gives the ink colour of a stroke, and
     * [seen] and [empty] the canvas now and before drawing. Paint that a later stroke covers is not missing.
     */
    fun missing(strokes: List<Stroke>, pen: Float, w: Int, h: Int, expected: (Stroke) -> Int, seen: (Int, Int) -> Int, empty: (Int, Int) -> Int): List<Stroke> {
        val brushed = strokes.filter { it.fill == null }
        val owner = IntArray(w * h) { -1 }
        val r = max(0, (pen / 2).toInt())
        fun walk(s: Stroke, visit: (Float, Float) -> Unit) {
            val p = s.points
            visit(p[0], p[1])
            var left = STEP
            for (i in 2 until p.size step 2) {
                val dx = p[i] - p[i - 2]; val dy = p[i + 1] - p[i - 1]
                val d = hypot(dx, dy)
                while (left <= d) { visit(p[i - 2] + dx * left / d, p[i - 1] + dy * left / d); left += STEP }
                left -= d
            }
        }
        brushed.forEachIndexed { n, s ->
            walk(s) { x, y ->
                for (yy in max(0, y.toInt() - r)..min(h - 1, y.toInt() + r)) for (xx in max(0, x.toInt() - r)..min(w - 1, x.toInt() + r)) owner[yy * w + xx] = n
            }
        }
        val result = mutableListOf<Stroke>()
        brushed.forEachIndexed { n, s ->
            val ink = expected(s)
            var run = ArrayList<Float>(); var bad = 0
            fun close() {
                // One odd sample is noise; a real gap spans several.
                if (bad >= 3 && bad * 2 >= run.size / 2) result += Stroke(run.toFloatArray(), s.color)
                run = ArrayList(); bad = 0
            }
            var good = 0
            walk(s) { x, y ->
                val xi = x.toInt(); val yi = y.toInt()
                if (xi !in 0 until w || yi !in 0 until h || brushed[owner[yi * w + xi]].let { it !== s && it.color != s.color }) { close(); return@walk }
                val before = empty(xi, yi)
                val change = gap(before, ink)
                // The brightest sign of ink nearby, so a stroke that is one pixel off still counts.
                var painted = change < 40
                for (dy in -1..1) for (dx in -1..1) if (!painted) {
                    val now = seen((xi + dx).coerceIn(0, w - 1), (yi + dy).coerceIn(0, h - 1))
                    painted = gap(now, ink) < change * 0.6f
                }
                if (painted) { if (++good >= 2) close() } else { good = 0; bad++; run.add(x); run.add(y) }
            }
            close()
        }
        return result
    }

    /**
     * Strokes that cover flaws between and inside painted areas: pale gaps, ridges and stray pixels.
     * [target] is the palette colour each pixel of [now] should have, or -1 where the canvas stays empty. [skip] marks what was drawn on top.
     * Empty when so much differs that the canvas cannot be the expected drawing.
     */
    fun tidy(target: IntArray, palette: IntArray, now: Pixels, pen: Float, skip: (Int) -> Boolean): List<Stroke> {
        val w = now.w; val h = now.h
        val flaw = BooleanArray(w * h)
        var painted = 0; var flaws = 0
        val near = IntArray(9)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            if (target[i] < 0) continue
            painted++
            val rgb = now.rgb[i]
            if (gap(rgb, palette[target[i]]) <= FLAW || skip(i)) continue
            var n = 0; var empty = false
            for (dy in -2..2 step 2) for (dx in -2..2 step 2) {
                val j = (y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)
                if (target[j] < 0) empty = true else if ((0 until n).none { near[it] == target[j] }) near[n++] = target[j]
            }
            // Next to the empty canvas a soft edge is right, and between two colours their mixture is.
            if (empty || (0 until n).any { a -> (0..a).any { b -> mixed(rgb, palette[near[a]], palette[near[b]]) <= FLAW } }) continue
            flaw[i] = true; flaws++
        }
        if (flaws > painted / 5) return emptyList()
        val result = mutableListOf<Stroke>()
        val r = pen / 2
        val reach = max(2, (pen * 1.5f).toInt())
        fun wipe(cx: Int, cy: Int, c: Int): Int {
            val q = max(1, r.toInt())
            var n = 0
            for (y in max(0, cy - q)..min(h - 1, cy + q)) for (x in max(0, cx - q)..min(w - 1, cx + q)) {
                val i = y * w + x
                if (flaw[i] && target[i] == c && (x - cx) * (x - cx) + (y - cy) * (y - cy) <= q * q + 1) { flaw[i] = false; n++ }
            }
            return n
        }
        /** Shifts a dab of [c] over (x, y) so that it spills as little as possible onto other colours. */
        fun settle(x: Int, y: Int, c: Int, into: ArrayList<Float>) {
            var bx = x; var by = y; var best = -1f
            val most = max(0, (r - 0.5f).toInt())
            for (dy in -most..most) for (dx in -most..most) {
                val far = hypot(dx.toFloat(), dy.toFloat())
                if (far > most) continue
                var inside = 0
                for (k in 0 until 12) {
                    val a = k * PI / 6
                    val px = (x + dx + r * kotlin.math.cos(a)).toInt(); val py = (y + dy + r * kotlin.math.sin(a)).toInt()
                    if (px in 0 until w && py in 0 until h && target[py * w + px] == c) inside++
                }
                val score = inside - far * 0.2f
                if (score > best) { best = score; bx = x + dx; by = y + dy }
            }
            into += bx + 0.5f; into += by + 0.5f
        }
        for (start in flaw.indices) {
            if (!flaw[start]) continue
            val c = target[start]
            var x = start % w; var y = start / w
            val path = ArrayList<Float>()
            var covered = 0
            while (true) {
                settle(x, y, c, path)
                covered += wipe(x, y, c)
                var next = -1; var closest = Int.MAX_VALUE
                for (yy in max(0, y - reach)..min(h - 1, y + reach)) for (xx in max(0, x - reach)..min(w - 1, x + reach)) {
                    val d = (xx - x) * (xx - x) + (yy - y) * (yy - y)
                    if (flaw[yy * w + xx] && target[yy * w + xx] == c && d < closest) { closest = d; next = yy * w + xx }
                }
                if (next < 0) break
                x = next % w; y = next / w
            }
            // One or two odd pixels cannot be seen.
            if (covered >= 3) result += Stroke(if (path.size == 2) floatArrayOf(path[0], path[1], path[0] + 0.5f, path[1] + 0.5f) else path.toFloatArray(), c)
        }
        return result.sortedBy { it.color }
    }

    /** How far [rgb] is from every mixture of [a] and [b]. */
    private fun mixed(rgb: Int, a: Int, b: Int): Float {
        var along = 0f; var length = 0f
        for (s in 0..16 step 8) { val d = ((b shr s and 255) - (a shr s and 255)).toFloat(); along += d * ((rgb shr s and 255) - (a shr s and 255)); length += d * d }
        val t = if (length == 0f) 0f else (along / length).coerceIn(0f, 1f)
        return (0..16 step 8).maxOf { s -> abs((a shr s and 255) + t * ((b shr s and 255) - (a shr s and 255)) - (rgb shr s and 255)) }
    }

    /** Finds a palette: many even spots of similar size lined up in rows or columns. [unit] is the pixels per dp. */
    fun palette(shot: Pixels, unit: Float): List<Swatch> {
        val w = shot.w; val h = shot.h
        val label = IntArray(w * h) { -1 }
        val stack = IntArray(w * h)
        class Spot(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val rgb: Int) {
            val cx = (x0 + x1) / 2f; val cy = (y0 + y1) / 2f
            val sw = x1 - x0 + 1; val sh = y1 - y0 + 1
        }
        val spots = mutableListOf<Spot>()
        for (start in 0 until w * h) {
            if (label[start] >= 0) continue
            val rgb = shot.rgb[start]
            var n = 0; var at = 0
            var x0 = w; var y0 = h; var x1 = 0; var y1 = 0
            stack[n++] = start; label[start] = start
            while (at < n) {
                val i = stack[at++]
                val x = i % w; val y = i / w
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                fun visit(j: Int) { if (label[j] < 0 && gap(shot.rgb[j], rgb) <= 6) { label[j] = start; stack[n++] = j } }
                if (x > 0) visit(i - 1); if (x < w - 1) visit(i + 1); if (y > 0) visit(i - w); if (y < h - 1) visit(i + w)
            }
            val sw = x1 - x0 + 1; val sh = y1 - y0 + 1
            if (min(sw, sh) >= 12 * unit && max(sw, sh) <= 90 * unit && max(sw, sh) < min(sw, sh) * 2.2f && n > sw * sh * 0.6f) spots += Spot(x0, y0, x1, y1, rgb)
        }
        var best = emptyList<Spot>()
        for (s in spots) {
            val alike = spots.filter { abs(it.sw - s.sw) <= s.sw * 0.25f && abs(it.sh - s.sh) <= s.sh * 0.25f }
            fun row(o: Spot) = alike.filter { abs(it.cy - o.cy) < o.sh * 0.2f }
            fun column(o: Spot) = alike.filter { abs(it.cx - o.cx) < o.sw * 0.2f }
            // Keep spots that share a line with at least three others, reachable from this one in small hops.
            val lined = alike.filter { row(it).size >= 4 || column(it).size >= 4 }
            val group = mutableListOf<Spot>()
            if (s in lined) group += s
            var k = 0
            while (k < group.size) {
                val o = group[k++]
                lined.filterTo(group) { it !in group && abs(it.cx - o.cx) < o.sw * 2.2f && abs(it.cy - o.cy) < o.sh * 2.2f }
            }
            if (group.distinctBy { it.rgb and 0xF8F8F8 }.size > best.size) best = group.distinctBy { it.rgb and 0xF8F8F8 }
        }
        return if (best.size < 4) emptyList() else best.sortedWith(compareBy({ (it.cy / it.sh).toInt() }, { it.cx })).map { Swatch(it.cx, it.cy, it.rgb) }
    }

    private const val STEP = 2f
    /** Colour differences up to this are normal softness of a brush. */
    private const val FLAW = 28
}

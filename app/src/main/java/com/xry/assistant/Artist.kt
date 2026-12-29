package com.xry.assistant

import java.util.stream.IntStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * An opaque RGB image, 0xRRGGBB per pixel. [focus] (0..1) marks areas such as faces that deserve finer lines.
 * [shape] (0..1) is the cut-out subject, whose outline is always drawn; the caller has already whitened the rest.
 */
class Pixels(val w: Int, val h: Int, val rgb: IntArray, val focus: FloatArray? = null, val shape: FloatArray? = null)

enum class Style { LINES, SHADED, COLOR, MANGA, PENCIL, DOTS, ONE_LINE }

/** Paint-bucket details of a stroke that is a single tap: the [area] it should cover, and how to paint it [instead] by brush. */
class Fill(val area: Float, val instead: List<Stroke>)

/** One finger drag. [points] holds x0, y0, x1, y1, … and [color] is an index into the palette, or -1 for the current pen. */
class Stroke(val points: FloatArray, val color: Int = -1, val fill: Fill? = null) {
    /** This stroke enlarged by [k], then moved by [dx], [dy]. */
    fun placed(k: Float, dx: Float, dy: Float): Stroke = Stroke(
        FloatArray(points.size) { points[it] * k + if (it and 1 == 0) dx else dy }, color,
        fill?.let { f -> Fill(f.area * k * k, f.instead.map { it.placed(k, dx, dy) }) },
    )

    val length: Float = (2 until points.size step 2).sumOf {
        hypot((points[it] - points[it - 2]).toDouble(), (points[it + 1] - points[it - 1]).toDouble())
    }.toFloat()
}

/**
 * Turns a picture into finger strokes.
 *
 * LINES: flow-guided difference of Gaussians, thinned to centre lines and traced.
 * SHADED: the same outlines plus lines that follow the shape of the subject and pack closer where it is darker.
 * COLOR: areas filled with the nearest palette colours, by brush or paint bucket, then outlined with the darkest one.
 * MANGA: outlines, solid blacks and one hatched mid tone.
 * PENCIL: straight hatching in up to four crossed layers.
 * DOTS: blue-noise stippling. ONE_LINE: a single spiral that swings with the darkness.
 *
 * Pure Kotlin, so it runs in unit tests. [detail] is 0..1; [pen] is the brush width in the pixels of [image].
 * In COLOR, [merge] (0..1) is how readily similar neighbouring colours join,
 * [outline] adds the dark lines on top, and [vivid] strengthens colours before they are matched, so they do not turn grey or brown. 
 * Fill strokes lie closer by [slack], how far a drawn line may stray. [checkpoint] runs now and then and may throw to abandon the drawing.
 */
class Artist(private val image: Pixels, private val detail: Float, private val pen: Float,
    private val merge: Float = 0.5f, private val outline: Boolean = true, private val vivid: Float = 1.25f, private val slack: Float = 0f, private val checkpoint: () -> Unit = {}) {
    /** The palette colour planned for each pixel, or -1 where the canvas stays empty. Set by a COLOR drawing. */
    var areas: IntArray? = null
        private set
    /** How many of the strokes drawn last are fills; the outlines follow them. */
    var fills = 0
        private set
    private val w = image.w
    private val h = image.h
    private val gray = stretch(FloatArray(w * h) { luma(image.rgb[it]) })

    /** [paper] is the colour of the empty canvas. [bucket] allows taps with the paint bucket for large areas. */
    fun draw(style: Style, palette: IntArray = intArrayOf(), paper: Int = WHITE, bucket: Boolean = false): List<Stroke> = when (style) {
        Style.LINES -> lines(detail)
        Style.SHADED -> lines(detail * 0.6f) + shading()
        Style.COLOR -> {
            val painted = fills(palette, paper, bucket)
            fills = painted.size
            painted + if (outline) lines(detail * 0.7f).map { Stroke(it.points, darkest(palette)) } else emptyList()
        }
        Style.MANGA -> manga()
        Style.PENCIL -> lines(detail * 0.7f) + pencil()
        Style.DOTS -> dots(2500 + (4000 * detail).toInt()).map { (x, y) -> Stroke(floatArrayOf(x, y, x + 0.5f, y + 0.5f)) }
        Style.ONE_LINE -> oneLine()
    }

    /** Works on every row, using all the processor's cores. [work] may only write to its own row. */
    private fun eachRow(work: (Int) -> Unit) {
        checkpoint()
        IntStream.range(0, h).parallel().forEach { work(it) }
    }

    // ---- Outlines ----

    private fun lines(detail: Float): List<Stroke> {
        val focus = image.focus
        val strength = edges(detail)
        if (focus != null) {
            val fine = edges(min(1f, detail + 0.4f))
            for (i in strength.indices) strength[i] += (fine[i] - strength[i]) * focus[i]
        }
        image.shape?.let { shape ->
            val inverse = blur(FloatArray(w * h) { 1 - shape[it] }, 1.2f)
            val (tx, ty) = tangents(inverse, 2.5f, 0f)
            val around = flowDog(inverse, tx, ty, 1.4f)
            for (i in strength.indices) strength[i] = max(strength[i], -around[i] / 0.025f)
        }
        val mask = hysteresis(strength, 1f, 2.2f)
        thin(mask)
        // Lines closer than the brush would merge into a blob, so a thick brush keeps only the longer ones.
        val shortest = max(26f - 18f * detail, pen * 1.6f)
        return link(trace(mask)).map(::smooth).filter { s ->
            val mid = s.points.size / 4 * 2
            val close = focus?.get(s.points[mid + 1].toInt() * w + s.points[mid].toInt()) ?: 0f
            s.length >= shortest * (1 - 0.55f * close)
        }.sortedByDescending { it.length }
    }

    /** How strongly each pixel belongs to a line; 1 is just enough. */
    private fun edges(detail: Float): FloatArray {
        val base = blur(gray, 1.6f - detail)
        val (tx, ty) = tangents(base, 2.5f, 0f)
        val response = flowDog(base, tx, ty, 1.7f - 0.8f * detail)
        val enough = 0.014f - 0.009f * detail
        return FloatArray(w * h) { -response[it] / enough }
    }

    private fun flowDog(src: FloatArray, tx: FloatArray, ty: FloatArray, sigma: Float): FloatArray {
        val wide = sigma * 1.6f
        val reach = ceil(wide * 2.5f).toInt()
        val kernel = FloatArray(2 * reach + 1)
        var a = 0f; var b = 0f
        for (i in -reach..reach) { a += gauss(i.toFloat(), sigma); b += gauss(i.toFloat(), wide) }
        for (i in -reach..reach) kernel[i + reach] = gauss(i.toFloat(), sigma) / a - gauss(i.toFloat(), wide) / b
        val across = FloatArray(w * h)
        eachRow { y -> for (x in 0 until w) {
            val i = y * w + x
            var sum = 0f
            for (t in -reach..reach) sum += kernel[t + reach] * sample(src, x - ty[i] * t, y + tx[i] * t)
            across[i] = sum
        } }
        val steps = 8
        val weights = FloatArray(steps + 1) { gauss(it.toFloat(), 3.2f) }
        val out = FloatArray(w * h)
        eachRow { y -> for (x in 0 until w) {
            var sum = across[y * w + x] * weights[0]
            var total = weights[0]
            for (dir in intArrayOf(1, -1)) {
                var px = x.toFloat(); var py = y.toFloat()
                var dx = tx[y * w + x] * dir; var dy = ty[y * w + x] * dir
                for (s in 1..steps) {
                    px += dx; py += dy
                    if (px < 0 || py < 0 || px > w - 1 || py > h - 1) break
                    sum += sample(across, px, py) * weights[s]; total += weights[s]
                    val j = (py + 0.5f).toInt() * w + (px + 0.5f).toInt()
                    val sign = if (tx[j] * dx + ty[j] * dy < 0) -1 else 1
                    dx = tx[j] * sign; dy = ty[j] * sign
                }
            }
            out[y * w + x] = sum / total
        } }
        return out
    }

    private fun hysteresis(r: FloatArray, weak: Float, strong: Float): BooleanArray {
        val mask = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var n = 0
        for (i in r.indices) if (r[i] > strong) { mask[i] = true; stack[n++] = i }
        while (n > 0) {
            val i = stack[--n]
            neighbours(i) { j -> if (!mask[j] && r[j] > weak) { mask[j] = true; stack[n++] = j } }
        }
        for (x in 0 until w) { mask[x] = false; mask[(h - 1) * w + x] = false }
        for (y in 0 until h) { mask[y * w] = false; mask[y * w + w - 1] = false }
        return mask
    }

    private inline fun neighbours(i: Int, visit: (Int) -> Unit) {
        val x = i % w; val y = i / w
        for (dy in -1..1) for (dx in -1..1) {
            if ((dx != 0 || dy != 0) && x + dx in 0 until w && y + dy in 0 until h) visit(i + dy * w + dx)
        }
    }

    /** Zhang-Suen thinning. The border of [m] must be empty. */
    private fun thin(m: BooleanArray) {
        val ring = intArrayOf(-w, -w + 1, 1, w + 1, w, w - 1, -1, -w - 1)
        val remove = IntArray(m.size)
        var changed = true
        while (changed) {
            changed = false
            for (pass in 0..1) {
                var n = 0
                for (y in 1 until h - 1) for (x in 1 until w - 1) {
                    val i = y * w + x
                    if (!m[i]) continue
                    var count = 0; var turns = 0
                    for (k in 0..7) {
                        val here = m[i + ring[k]]
                        if (here) count++
                        if (!here && m[i + ring[(k + 1) and 7]]) turns++
                    }
                    if (count !in 2..6 || turns != 1) continue
                    val up = m[i - w]; val right = m[i + 1]; val down = m[i + w]; val left = m[i - 1]
                    val keep = if (pass == 0) (up && right && down) || (right && down && left) else (up && right && left) || (up && down && left)
                    if (!keep) remove[n++] = i
                }
                for (k in 0 until n) m[remove[k]] = false
                if (n > 0) changed = true
            }
        }
    }

    private fun trace(m: BooleanArray): MutableList<MutableList<Int>> {
        val seen = BooleanArray(m.size)
        val result = mutableListOf<MutableList<Int>>()
        fun walk(start: Int) {
            val path = mutableListOf(start)
            seen[start] = true
            // Reattach a branch to the line it leaves.
            var joint = -1
            neighbours(start) { if (joint < 0 && m[it] && seen[it]) joint = it }
            if (joint >= 0) path.add(0, joint)
            var at = start
            while (true) {
                val back = path[max(0, path.size - 6)]
                val dx = (at % w - back % w).toFloat(); val dy = (at / w - back / w).toFloat()
                var best = -1; var score = -Float.MAX_VALUE
                neighbours(at) { j ->
                    if (m[j] && !seen[j]) {
                        val nx = (j % w - at % w).toFloat(); val ny = (j / w - at / w).toFloat()
                        val s = (nx * dx + ny * dy) / hypot(nx, ny)
                        if (s > score) { score = s; best = j }
                    }
                }
                if (best < 0) break
                seen[best] = true; path += best; at = best
            }
            if (path.size > 3) result += path
        }
        for (i in m.indices) if (m[i] && !seen[i]) { var n = 0; neighbours(i) { if (m[it]) n++ }; if (n == 1) walk(i) }
        for (i in m.indices) if (m[i] && !seen[i]) walk(i)
        return result
    }

    /** Joins strokes whose ends nearly touch and point the same way, giving long confident lines. */
    private fun link(paths: MutableList<MutableList<Int>>): List<List<Int>> {
        paths.sortByDescending { it.size }
        val used = BooleanArray(paths.size)
        val out = mutableListOf<List<Int>>()
        for (a in paths.indices) {
            if (used[a]) continue
            used[a] = true
            var path: List<Int> = paths[a]
            repeat(2) {
                var grown = true
                while (grown) {
                    grown = false
                    val end = path.last(); val from = path[max(0, path.size - 8)]
                    val ex = end % w; val ey = end / w
                    val dx = (ex - from % w).toFloat(); val dy = (ey - from / w).toFloat()
                    var best = -1; var flip = false; var score = 0.6f
                    for (b in paths.indices) {
                        if (used[b]) continue
                        for (reversed in booleanArrayOf(false, true)) {
                            val q = paths[b]
                            val s = if (reversed) q.last() else q.first()
                            val gx = (s % w - ex).toFloat(); val gy = (s / w - ey).toFloat()
                            val gap = hypot(gx, gy)
                            if (gap > 7f) continue
                            val t = if (reversed) q[max(0, q.size - 8)] else q[min(q.size - 1, 7)]
                            val ox = (t % w - s % w).toFloat(); val oy = (t / w - s / w).toFloat()
                            val c = (dx * ox + dy * oy) / (hypot(dx, dy) * hypot(ox, oy) + 1e-6f) - gap * 0.02f
                            if (c > score) { score = c; best = b; flip = reversed }
                        }
                    }
                    if (best >= 0) { used[best] = true; path = path + if (flip) paths[best].reversed() else paths[best]; grown = true }
                }
                path = path.reversed()
            }
            out += path
        }
        return out
    }

    private fun smooth(path: List<Int>): Stroke {
        val n = path.size
        val closed = n > 12 && hypot((path[0] % w - path[n - 1] % w).toFloat(), (path[0] / w - path[n - 1] / w).toFloat()) < 2.5f
        val reach = 5
        val weights = FloatArray(reach + 1) { gauss(it.toFloat(), 2f) }
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            var x = 0f; var y = 0f; var t = 0f
            // Shrinking the window near an open end keeps the end in place.
            val r = if (closed) reach else min(reach, min(i, n - 1 - i))
            for (k in -r..r) {
                val p = path[Math.floorMod(i + k, n)]
                val g = weights[abs(k)]
                x += (p % w) * g; y += (p / w) * g; t += g
            }
            out[2 * i] = x / t; out[2 * i + 1] = y / t
        }
        return Stroke(if (closed) out + floatArrayOf(out[0], out[1]) else out)
    }

    // ---- Shading ----

    private fun shading(): List<Stroke> {
        val tone = blur(gray, 1.2f)
        val (tx, ty) = tangents(blur(gray, 1.5f), 6f, 0.00004f)
        val widest = pen * (9f - 3f * detail)
        // Brush coverage equals pen / spacing, so this spacing reproduces the darkness of the picture.
        val gap = FloatArray(w * h) {
            val dark = (1f - tone[it]).coerceIn(0f, 1f).pow(1.25f)
            if (dark < pen / widest) Float.MAX_VALUE else max(pen * 1.02f, pen / dark)
        }
        val near = Near(w, h)
        val random = Random(7)
        val seeds = (0 until w * h).filter { gap[it] < Float.MAX_VALUE && random.nextInt(3) == 0 }.shuffled(random).sortedBy { (gap[it] / pen).toInt() }
        val strokes = mutableListOf<Stroke>()
        val longest = max(w, h) * 0.45f
        val step = 1.5f
        for (seed in seeds) {
            val sx = (seed % w).toFloat(); val sy = (seed / w).toFloat()
            if (!near.free(sx, sy, gap[seed])) continue
            val halves = List(2) { side ->
                val half = ArrayList<Float>()
                var x = sx; var y = sy
                var dx = tx[seed] * (1 - 2 * side); var dy = ty[seed] * (1 - 2 * side)
                var walked = 0f
                while (walked < longest / 2) {
                    x += dx * step; y += dy * step; walked += step
                    if (x < 1 || y < 1 || x > w - 2 || y > h - 2) break
                    val j = (y + 0.5f).toInt() * w + (x + 0.5f).toInt()
                    if (gap[j] == Float.MAX_VALUE || !near.free(x, y, gap[j] * 0.72f)) break
                    half += x; half += y
                    val sign = if (tx[j] * dx + ty[j] * dy < 0) -1 else 1
                    dx = tx[j] * sign; dy = ty[j] * sign
                }
                half
            }
            val points = ArrayList<Float>()
            for (i in halves[1].size - 2 downTo 0 step 2) { points += halves[1][i]; points += halves[1][i + 1] }
            points += sx; points += sy
            points += halves[0]
            if (points.size * step / 2 < max(6f, pen * 1.5f)) continue
            for (i in points.indices step 2) near.add(points[i], points[i + 1])
            strokes += Stroke(points.toFloatArray())
        }
        return strokes.sortedByDescending { it.length }
    }

    // ---- Manga and pencil ----

    private fun manga(): List<Stroke> {
        val tone = blur(gray, 1.2f)
        // At most about a third of the picture turns solid, so night scenes keep their shapes.
        val black = min(0.3f, tone.sortedArray()[w * h / 3])
        val index = IntArray(w * h) { if (tone[it] <= black && tone[it] < 0.45f) 1 else 0 }
        absorbSpecks(index, 2, (pen * pen * (16 - 12 * detail)).toInt())
        val depth = depths { index[it] == 1 }
        val core = BooleanArray(w * h) { depth[it] > pen / 2 }
        val solid = contours(core).map(::Stroke).filter { it.length > pen * 2 } + hatch(0f, pen * 0.8f, 0f) { core[it] }
        val mid = hatch(45f, pen * 3f, pen * 4) { index[it] == 0 && tone[it] < black + 0.2f }
        return lines(detail * 0.8f) + solid + mid
    }

    private fun pencil(): List<Stroke> {
        val tone = blur(gray, 1.6f)
        val gap = pen * (3.2f - 0.9f * detail)
        // Each darker tone adds a layer in a new direction.
        return listOf(0.72f to 50f, 0.46f to -40f, 0.27f to 85f, 0.13f to 10f).flatMap { (level, angle) ->
            hatch(angle, gap, pen * 3) { tone[it] < level }
        }
    }

    /** Parallel lines [gap] apart at [angle] degrees over [inside], dropping those shorter than [least]. */
    private fun hatch(angle: Float, gap: Float, least: Float, inside: (Int) -> Boolean): List<Stroke> {
        val dx = cos(angle * PI.toFloat() / 180); val dy = sin(angle * PI.toFloat() / 180)
        val half = hypot(w.toFloat(), h.toFloat()) / 2
        val result = mutableListOf<Stroke>()
        var offset = -half + gap / 2
        while (offset < half) {
            val ox = w / 2f - dy * offset; val oy = h / 2f + dx * offset
            var from = Float.NaN; var last = 0f
            var t = -half
            while (t <= half + 1) {
                val x = ox + dx * t; val y = oy + dy * t
                val on = t <= half && x >= 0 && y >= 0 && x < w && y < h && inside(y.toInt() * w + x.toInt())
                if (on) { if (from.isNaN()) from = t; last = t }
                else if (!from.isNaN() && t - last > 2) {
                    if (last - from >= least) result += Stroke(floatArrayOf(ox + dx * from, oy + dy * from, ox + dx * last, oy + dy * last))
                    from = Float.NaN
                }
                t += 1f
            }
            offset += gap
        }
        return result
    }

    // ---- Dots ----

    /** About [count] points, denser where the picture is darker or has an outline. */
    private fun dots(count: Int): List<Pair<Float, Float>> {
        val tone = blur(gray, 1f)
        val edge = blur(edges(detail * 0.7f).also { e -> for (i in e.indices) e[i] = if (e[i] > 1.5f) 1f else 0f }, 1f)
        val dark = FloatArray(w * h) { ((1 - tone[it]).coerceIn(0f, 1f).pow(2.4f) + 0.8f * edge[it]).coerceAtMost(1f).let { d -> if (d < 0.05f) 0f else d } }
        val total = dark.sum()
        if (total < 1) return emptyList()
        // Random packing covers about 0.7 of the plane with discs half a gap in radius.
        val unit = max(sqrt(0.89f * total / count), pen * 0.95f)
        val near = Near(w, h)
        val random = Random(7)
        val result = ArrayList<Pair<Float, Float>>()
        for (i in (0 until w * h).filter { dark[it] > 0 }.shuffled(random)) {
            val x = i % w + random.nextFloat() * 0.98f; val y = i / w + random.nextFloat() * 0.98f
            if (near.free(x, y, unit / sqrt(dark[i]))) { near.add(x, y); result += x to y }
        }
        return result
    }

    /** One spiral from the centre outwards that swings wider where the picture is darker. */
    private fun oneLine(): List<Stroke> {
        val tone = blur(gray, 1.6f)
        val edge = blur(edges(detail * 0.6f).also { e -> for (i in e.indices) e[i] = if (e[i] > 1.5f) 1f else 0f }, 1.2f)
        if (tone.none { it < 0.9f }) return emptyList()
        val gap = pen * (3.9f - 1.2f * detail)
        val wave = pen * 2.3f
        val radius = min(w, h) / 2f - pen
        val sx = (w / 2f - pen) / radius; val sy = (h / 2f - pen) / radius
        val points = ArrayList<Float>()
        var angle = 0f; var phase = 0f; var swing = 0f
        while (gap * angle / TURN < radius) {
            val r = gap * angle / TURN
            val c = cos(angle); val s = sin(angle)
            val i = (h / 2f + r * s * sy).toInt().coerceIn(0, h - 1) * w + (w / 2f + r * c * sx).toInt().coerceIn(0, w - 1)
            val dark = min(1f, (1 - tone[i]).coerceIn(0f, 1f).pow(1.6f) + 0.35f * edge[i])
            swing += ((if (dark < 0.1f) 0f else dark * gap * 0.6f) - swing) * 0.5f
            val q = min(radius, max(0f, r + swing * sin(phase)))
            points += w / 2f + q * c * sx; points += h / 2f + q * s * sy
            // Plain stretches need few points; the waves need several each.
            val step = if (swing < 0.3f) min(4f, r * 0.2f + 0.5f) else wave / 8
            angle += step / max(r * max(sx, sy), 1f); phase += step / wave * TURN
        }
        return listOf(Stroke(points.toFloatArray()))
    }

    // ---- Colour ----

    private fun darkest(palette: IntArray) = palette.indices.minByOrNull { luma(palette[it]) } ?: -1

    private fun fills(palette: IntArray, paper: Int, bucket: Boolean): List<Stroke> {
        if (palette.isEmpty()) return emptyList()
        // The untouched canvas acts as one more colour that costs nothing to paint.
        val colors = palette + paper
        val labs = colors.map(::lab)
        val smooth = List(3) { c -> blur(FloatArray(w * h) { (image.rgb[it] shr (16 - 8 * c) and 255).toFloat() }, 1.1f - 0.5f * detail) }
        val source = HashMap<Int, FloatArray>()
        val nearest = HashMap<Int, Int>()
        val tint = IntArray(w * h) { i -> ((smooth[0][i].toInt() shl 16) or (smooth[1][i].toInt() shl 8) or smooth[2][i].toInt()) and 0xFCFCFC }
        fun closest(p: FloatArray) = labs.indices.minByOrNull { k -> distance(p, labs[k]) }!!
        var index = IntArray(w * h) { i -> nearest.getOrPut(tint[i]) { closest(source.getOrPut(tint[i]) { lab(tint[i]).also { it[1] *= vivid; it[2] *= vivid } }) } }
        repeat(2) { index = majority(index, colors.size, max(1, (pen / 2).toInt())) }
        if (merge > 0) blend(index, { source[tint[it]]!! }, ::closest)
        absorbSpecks(index, colors.size, (pen * pen * (20 - 14 * detail)).toInt())
        val sizes = IntArray(colors.size).also { a -> index.forEach { a[it]++ } }
        val order = palette.indices.filter { sizes[it] > 0 && distance(labs[it], labs.last()) > 5f }.sortedByDescending { sizes[it] }
        val rank = IntArray(colors.size) { order.indexOf(it) }
        areas = IntArray(w * h) { if (rank[index[it]] < 0) -1 else index[it] }
        val result = mutableListOf<Stroke>()
        for ((turn, c) in order.withIndex()) {
            checkpoint()
            // Paint reaches a little under the colours that come later, so no gap can open between neighbours.
            val away = depths { index[it] != c }
            val under = if (bucket) pen * 0.5f else pen
            result += paint(c, { away[it] == 0f || (rank[index[it]] > turn && away[it] <= under) }, { rank[index[it]] > turn }, bucket)
        }
        return result
    }

    /**
     * Joins neighbouring areas whose real colours are nearly alike, so that soft shading does not break into stripes and patches.
     * Two areas join when the picture loses little by it for the length of border that disappears (Mumford–Shah).
     */
    private fun blend(index: IntArray, colorAt: (Int) -> FloatArray, closest: (FloatArray) -> Int) {
        checkpoint()
        val label = IntArray(w * h) { -1 }
        val stack = IntArray(w * h)
        class Area(var n: Float, val sum: FloatArray, var care: Float) { val near = HashMap<Int, Int>(); var version = 0; var joined = false }
        val list = ArrayList<Area>()
        for (start in index.indices) {
            if (label[start] >= 0) continue
            val id = list.size
            val area = Area(0f, FloatArray(3), 0f)
            var n = 0; var at = 0
            stack[n++] = start; label[start] = id
            while (at < n) {
                val i = stack[at++]
                val p = colorAt(i)
                for (k in 0..2) area.sum[k] += p[k]
                area.care += image.focus?.get(i) ?: 0f
                val x = i % w
                fun visit(j: Int) { if (label[j] < 0 && index[j] == index[start]) { label[j] = id; stack[n++] = j } }
                if (x > 0) visit(i - 1); if (x < w - 1) visit(i + 1); if (i >= w) visit(i - w); if (i < w * (h - 1)) visit(i + w)
            }
            area.n = n.toFloat()
            list += area
        }
        fun touch(a: Int, b: Int) { if (a != b) { list[a].near.merge(b, 1, Int::plus); list[b].near.merge(a, 1, Int::plus) } }
        for (i in index.indices) { if (i % w < w - 1) touch(label[i], label[i + 1]); if (i < w * (h - 1)) touch(label[i], label[i + w]) }
        class Pair2(val cost: Float, val a: Int, val b: Int, val va: Int, val vb: Int)
        val queue = java.util.PriorityQueue<Pair2>(compareBy { it.cost })
        val most = merge * merge * 2600f
        fun offer(a: Int, b: Int) {
            val p = list[a]; val q = list[b]
            var d = 0f
            for (k in 0..2) { val e = p.sum[k] / p.n - q.sum[k] / q.n; d += e * e * if (k == 0) 1f else 2f }
            // Faces keep their finer shades.
            val care = 1 + 2 * (p.care + q.care) / (p.n + q.n)
            val cost = p.n * q.n / (p.n + q.n) * d / p.near[b]!! * care
            if (cost < most) queue += Pair2(cost, a, b, p.version, q.version)
        }
        for (a in list.indices) for (b in list[a].near.keys) if (a < b) offer(a, b)
        val into = IntArray(list.size) { it }
        var steps = 0
        while (true) {
            val next = queue.poll() ?: break
            val p = list[next.a]; val q = list[next.b]
            if (p.joined || q.joined || p.version != next.va || q.version != next.vb) continue
            if (++steps % 256 == 0) checkpoint()
            val (keep, gone) = if (p.near.size >= q.near.size) next.a to next.b else next.b to next.a
            val k = list[keep]; val g = list[gone]
            for (c in 0..2) k.sum[c] += g.sum[c]
            k.n += g.n; k.care += g.care; k.version++; g.joined = true; into[gone] = keep
            k.near.remove(gone)
            for ((o, border) in g.near) if (o != keep) {
                k.near.merge(o, border, Int::plus)
                list[o].near.remove(gone); list[o].near.merge(keep, border, Int::plus)
            }
            for (o in k.near.keys) offer(keep, o)
        }
        fun root(i: Int): Int { var r = i; while (into[r] != r) { into[r] = into[into[r]]; r = into[r] }; return r }
        // Untouched areas keep the colour chosen for them.
        val fresh = IntArray(list.size) { -1 }
        for (r in list.indices) if (!list[r].joined && list[r].version > 0) fresh[r] = closest(FloatArray(3) { list[r].sum[it] / list[r].n })
        for (i in index.indices) { val c = fresh[root(label[i])]; if (c >= 0) index[i] = c }
    }

    /** Horizontal or vertical strokes over [inside], whichever way is quicker to draw. */
    private fun straight(color: Int, inside: (Int) -> Boolean, over: (Int) -> Boolean, inset: Float): List<Stroke> {
        // Lifting the brush costs about as much as this many pixels of drawing.
        fun cost(s: List<Stroke>) = s.sumOf { it.length.toDouble() + 150 }
        return minOf(rows(color, inside, over, inset), rows(color, inside, over, inset, true), compareBy(::cost))
    }

    /** Parallel brush strokes over [inside], which may also cross short stretches of [over]. Horizontal unless [upright]. */
    private fun rows(color: Int, inside: (Int) -> Boolean, over: (Int) -> Boolean, inset: Float = pen / 2, upright: Boolean = false): List<Stroke> {
        val result = mutableListOf<Stroke>()
        val row = max(1f, pen * 0.8f - slack)
        val wide = if (upright) h else w; val tall = if (upright) w else h
        var y = row / 2
        while (y < tall) {
            val line = y.toInt()
            fun at(x: Int) = if (upright) x * w + line else line * w + x
            var x = 0
            while (x < wide) {
                if (!inside(at(x))) { x++; continue }
                val from = x
                var end = x
                while (x < wide && (inside(at(x)) || (over(at(x)) && x - end < pen * 12))) {
                    if (inside(at(x))) end = x
                    x++
                }
                x = end + 1
                // Inset so the round ends stay inside their area.
                val a = from + inset; val b = x - inset
                if (b > a) result += Stroke(if (upright) floatArrayOf(y, a, y, b) else floatArrayOf(a, y, b, y), color)
            }
            y += row
        }
        return result
    }

    /**
     * Covers [inside] with colour [c]: large parts by paint bucket, then smooth edges and straight strokes for the rest.
     * Straight strokes may run across short stretches of [over], which a later colour covers.
     */
    private fun paint(c: Int, inside: (Int) -> Boolean, over: (Int) -> Boolean, bucket: Boolean): List<Stroke> {
        val depth = depths(inside)
        val core = BooleanArray(w * h) { depth[it] > pen / 2 }
        val walls = mutableListOf<Stroke>(); val taps = mutableListOf<Stroke>()
        val done = BooleanArray(w * h)
        if (bucket) for (part in parts(core)) {
            val seed = part.maxByOrNull { depth[it] }!!
            // A bucket costs a couple of seconds, so it must save more brushing than that, and needs room for the tap.
            if (part.size < pen * pen * 60 || depth[seed] < pen * 2.5f) continue
            val mask = BooleanArray(w * h); for (i in part) { mask[i] = true; done[i] = true }
            walls += contours(mask).map { Stroke(it, c) }
            val x = seed % w + 0.5f; val y = seed / w + 0.5f
            taps += Stroke(floatArrayOf(x, y, x, y), c, Fill(part.size.toFloat(), rows(c, { mask[it] }, { false })))
        }
        // Buckets stop at the soft inner edge of the walls and leave a pale hairline, which one more pass covers.
        val inner = if (taps.isEmpty()) emptyList() else contours(BooleanArray(w * h) { done[it] && depth[it] > pen * 0.95f }).map { Stroke(it, c) }
        val rest = BooleanArray(w * h) { core[it] && !done[it] }
        val edges = contours(rest).map { Stroke(it, c) }
        // The edge stroke covers up to one brush width deep and rows are 0.8 apart, so starting any deeper could leave a hairline.
        val open = { i: Int -> rest[i] && depth[i] > pen * 0.65f }
        val centre = depths { !rest[it] }
        val slivers = rows(c, { inside(it) && !done[it] && depth[it] <= pen && centre[it] > pen / 2 + 0.5f }, { false })
        // The walls already cover half a brush on either side of the poured parts.
        val far = if (taps.isEmpty()) null else depths { !done[it] }
        return walls + edges + straight(c, open, over, 0f) + slivers.filter { s -> far == null || far[s.points[1].toInt() * w + s.points[0].toInt()] > pen / 2 } + taps + inner
    }

    /** The connected parts of [m], each as its list of pixels. */
    private fun parts(m: BooleanArray): List<IntArray> {
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val result = mutableListOf<IntArray>()
        for (start in m.indices) {
            if (!m[start] || seen[start]) continue
            var n = 0; var at = 0
            stack[n++] = start; seen[start] = true
            while (at < n) {
                val i = stack[at++]
                fun visit(j: Int) { if (m[j] && !seen[j]) { seen[j] = true; stack[n++] = j } }
                if (i % w > 0) visit(i - 1); if (i % w < w - 1) visit(i + 1); if (i >= w) visit(i - w); if (i < w * (h - 1)) visit(i + w)
            }
            result += stack.copyOf(n)
        }
        return result
    }

    /** Repaints connected areas smaller than [least] pixels with the colour most common around them. */
    private fun absorbSpecks(index: IntArray, colors: Int, least: Int) {
        val seen = BooleanArray(index.size)
        val area = IntArray(index.size)
        for (start in index.indices) {
            if (seen[start]) continue
            val c = index[start]
            val votes = IntArray(colors)
            var n = 0; var at = 0
            area[n++] = start; seen[start] = true
            while (at < n) neighbours(area[at++]) { j ->
                if (index[j] != c) votes[index[j]]++ else if (!seen[j]) { seen[j] = true; area[n++] = j }
            }
            if (n < least) votes.indices.maxByOrNull { votes[it] }?.let { best -> if (votes[best] > 0) for (k in 0 until n) index[area[k]] = best }
        }
    }

    private fun majority(src: IntArray, colors: Int, r: Int): IntArray {
        val out = IntArray(src.size)
        eachRow { y ->
            val votes = IntArray(colors)
            val y0 = max(0, y - r); val y1 = min(h - 1, y + r)
            for (x in 0..min(r, w - 1)) for (v in y0..y1) votes[src[v * w + x]]++
            for (x in 0 until w) {
                var best = src[y * w + x]
                for (k in votes.indices) if (votes[k] > votes[best]) best = k
                out[y * w + x] = best
                if (x - r >= 0) for (v in y0..y1) votes[src[v * w + x - r]]--
                if (x + r + 1 < w) for (v in y0..y1) votes[src[v * w + x + r + 1]]++
            }
        }
        return out
    }

    // ---- Shapes ----

    /** Distance from each pixel of [inside] to the nearest pixel outside it; the picture's border counts as outside. */
    private fun depths(inside: (Int) -> Boolean): FloatArray {
        val d = FloatArray(w * h) { if (inside(it)) 1e6f else 0f }
        fun at(x: Int, y: Int) = if (x < 0 || y < 0 || x >= w || y >= h) 0f else d[y * w + x]
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (d[i] > 0) d[i] = min(min(at(x - 1, y), at(x, y - 1)) + 1, min(at(x - 1, y - 1), at(x + 1, y - 1)) + DIAGONAL).coerceAtMost(d[i])
        }
        for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = y * w + x
            if (d[i] > 0) d[i] = min(min(at(x + 1, y), at(x, y + 1)) + 1, min(at(x + 1, y + 1), at(x - 1, y + 1)) + DIAGONAL).coerceAtMost(d[i])
        }
        return d
    }

    /** Closed loops around every part and hole of [m]. They follow pixel edges, so they never leave a gap. */
    private fun contours(m: BooleanArray): List<FloatArray> {
        fun on(x: Int, y: Int) = x in 0 until w && y in 0 until h && m[y * w + x]
        // Edges are walked with the inside on the right: 0 east along a top edge, 1 south, 2 west, 3 north.
        val seen = BooleanArray((w + 1) * (h + 1))
        val stepX = intArrayOf(1, 0, -1, 0); val stepY = intArrayOf(0, 1, 0, -1)
        fun edge(x: Int, y: Int, dir: Int) = when (dir) {
            0 -> on(x, y) && !on(x, y - 1)
            1 -> on(x - 1, y) && !on(x, y)
            2 -> on(x - 1, y - 1) && !on(x - 1, y)
            else -> on(x, y - 1) && !on(x - 1, y - 1)
        }
        val result = mutableListOf<FloatArray>()
        // Every loop, outer or hole, has at least one top edge, so scanning those finds them all.
        for (sy in 0 until h) for (sx in 0 until w) {
            if (!edge(sx, sy, 0) || seen[sy * (w + 1) + sx]) continue
            val px = ArrayList<Int>(); val py = ArrayList<Int>()
            var x = sx; var y = sy; var dir = 0
            do {
                if (dir == 0) seen[y * (w + 1) + x] = true
                px += x; py += y
                x += stepX[dir]; y += stepY[dir]
                // Turning right first keeps diagonal neighbours apart, matching the four-way flood of a bucket.
                dir = intArrayOf(dir + 1 and 3, dir, dir + 3 and 3).first { edge(x, y, it) }
            } while (x != sx || y != sy || dir != 0)
            val n = px.size
            // Averaging neighbours twice turns the staircase into a smooth curve that stays connected and quick to draw.
            var loop = FloatArray(2 * n) { if (it and 1 == 0) px[it / 2].toFloat() else py[it / 2].toFloat() }
            val reach = if (n > 40) 3 else 2
            repeat(2) {
                val from = loop
                loop = FloatArray(2 * n) { i -> var sum = 0f; for (k in -reach..reach) sum += from[Math.floorMod(i + 2 * k, 2 * n)]; sum / (2 * reach + 1) }
            }
            val out = loop + floatArrayOf(loop[0], loop[1])
            result += out
        }
        return result
    }

    // ---- Image maths ----

    /** Unit vectors along edges. [bias] pulls featureless areas towards one diagonal so hatching there stays even. */
    private fun tangents(src: FloatArray, sigma: Float, bias: Float): Pair<FloatArray, FloatArray> {
        var xx = FloatArray(w * h); var yy = FloatArray(w * h); var xy = FloatArray(w * h)
        fun at(x: Int, y: Int) = src[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
        for (y in 0 until h) for (x in 0 until w) {
            val gx = (at(x + 1, y - 1) + 2 * at(x + 1, y) + at(x + 1, y + 1) - at(x - 1, y - 1) - 2 * at(x - 1, y) - at(x - 1, y + 1)) / 4
            val gy = (at(x - 1, y + 1) + 2 * at(x, y + 1) + at(x + 1, y + 1) - at(x - 1, y - 1) - 2 * at(x, y - 1) - at(x + 1, y - 1)) / 4
            val i = y * w + x
            xx[i] = gx * gx; yy[i] = gy * gy; xy[i] = gx * gy
        }
        xx = blur(xx, sigma); yy = blur(yy, sigma); xy = blur(xy, sigma)
        val tx = FloatArray(w * h); val ty = FloatArray(w * h)
        val (a, b, c) = Triple(xx, yy, xy)
        eachRow { y -> for (i in y * w until (y + 1) * w) {
            val angle = 0.5f * atan2(2 * (c[i] + bias), a[i] - b[i]) + (PI / 2).toFloat()
            tx[i] = cos(angle); ty[i] = sin(angle)
        } }
        return tx to ty
    }

    private fun sample(a: FloatArray, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, w - 1.001f); val cy = y.coerceIn(0f, h - 1.001f)
        val x0 = cx.toInt(); val y0 = cy.toInt()
        val fx = cx - x0; val fy = cy - y0
        val i = y0 * w + x0
        return (a[i] * (1 - fx) + a[i + 1] * fx) * (1 - fy) + (a[i + w] * (1 - fx) + a[i + w + 1] * fx) * fy
    }

    private fun gauss(x: Float, s: Float) = exp(-x * x / (2 * s * s))

    private fun blur(src: FloatArray, sigma: Float): FloatArray {
        val r = ceil(sigma * 2.5f).toInt()
        val k = FloatArray(2 * r + 1) { gauss((it - r).toFloat(), sigma) }
        val total = k.sum()
        for (i in k.indices) k[i] /= total
        val mid = FloatArray(src.size); val out = FloatArray(src.size)
        eachRow { y -> for (x in 0 until w) {
            var s = 0f
            for (i in -r..r) s += k[i + r] * src[y * w + (x + i).coerceIn(0, w - 1)]
            mid[y * w + x] = s
        } }
        eachRow { y -> for (i in -r..r) {
            val from = (y + i).coerceIn(0, h - 1) * w
            val g = k[i + r]
            for (x in 0 until w) out[y * w + x] += g * mid[from + x]
        } }
        return out
    }

    /** Spreads the tones over the full range so faded pictures still draw strongly. */
    private fun stretch(a: FloatArray): FloatArray {
        val sorted = a.sortedArray()
        val low = sorted[(a.size * 0.01f).toInt()]; val high = sorted[(a.size * 0.99f).toInt()]
        if (high - low < 0.05f) return a
        return FloatArray(a.size) { ((a[it] - low) / (high - low)).coerceIn(0f, 1f) }
    }

    companion object {
        const val WHITE = 0xFFFFFF
        private const val TURN = 2 * PI.toFloat()
        private const val DIAGONAL = 1.4142f

        /** Used for previews until the real colours are picked from the drawing app. */
        val PREVIEW_PALETTE = intArrayOf(
            0x000000, 0x7F7F7F, 0xC3C3C3, 0x880015, 0xED1C24, 0xFF7F27, 0xFFF200, 0x22B14C, 0xB5E61D,
            0x00A2E8, 0x3F48CC, 0xA349A4, 0xFFAEC9, 0xB97A57, 0xEFE4B0, 0x99D9EA,
        )

        fun luma(rgb: Int) = (0.299f * (rgb shr 16 and 255) + 0.587f * (rgb shr 8 and 255) + 0.114f * (rgb and 255)) / 255f

        fun lab(rgb: Int): FloatArray {
            fun lin(v: Int) = (v / 255f).let { if (it <= 0.04045f) it / 12.92f else ((it + 0.055f) / 1.055f).pow(2.4f) }
            val r = lin(rgb shr 16 and 255); val g = lin(rgb shr 8 and 255); val b = lin(rgb and 255)
            val l = cbrt(0.4122f * r + 0.5363f * g + 0.0515f * b)
            val m = cbrt(0.2119f * r + 0.6807f * g + 0.1074f * b)
            val s = cbrt(0.0883f * r + 0.2817f * g + 0.6300f * b)
            return floatArrayOf(
                100 * (0.2105f * l + 0.7936f * m - 0.0041f * s),
                100 * (1.9780f * l - 2.4286f * m + 0.4506f * s),
                100 * (0.0259f * l + 0.7828f * m - 0.8087f * s),
            )
        }

        fun distance(a: FloatArray, b: FloatArray) = sqrt((a[0] - b[0]).pow(2) + 2 * ((a[1] - b[1]).pow(2) + (a[2] - b[2]).pow(2)))
    }
}

/** Points on a grid, for asking whether any lies within some distance. */
private class Near(w: Int, h: Int) {
    private val gw = w / CELL + 1
    private val gh = h / CELL + 1
    private val head = IntArray(gw * gh) { -1 }
    private var px = FloatArray(1 shl 14)
    private var py = FloatArray(1 shl 14)
    private var next = IntArray(1 shl 14)
    private var count = 0

    fun add(x: Float, y: Float) {
        if (count == px.size) { px = px.copyOf(count * 2); py = py.copyOf(count * 2); next = next.copyOf(count * 2) }
        val c = (y / CELL).toInt() * gw + (x / CELL).toInt()
        px[count] = x; py[count] = y; next[count] = head[c]; head[c] = count++
    }

    fun free(x: Float, y: Float, r: Float): Boolean {
        val r2 = r * r
        for (cy in max(0, ((y - r) / CELL).toInt())..min(gh - 1, ((y + r) / CELL).toInt()))
            for (cx in max(0, ((x - r) / CELL).toInt())..min(gw - 1, ((x + r) / CELL).toInt())) {
                var k = head[cy * gw + cx]
                while (k >= 0) {
                    val dx = px[k] - x; val dy = py[k] - y
                    if (dx * dx + dy * dy < r2) return false
                    k = next[k]
                }
            }
        return true
    }

    private companion object { const val CELL = 4 }
}

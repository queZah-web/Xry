package com.xry.assistant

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

/** An opaque RGB image, 0xRRGGBB per pixel. */
class Pixels(val w: Int, val h: Int, val rgb: IntArray)

enum class Style { LINES, SHADED, COLOR }

/** One finger drag. [points] holds x0, y0, x1, y1, … and [color] is an index into the palette, or -1 for the current pen. */
class Stroke(val points: FloatArray, val color: Int = -1) {
    val length: Float = (2 until points.size step 2).sumOf {
        hypot((points[it] - points[it - 2]).toDouble(), (points[it + 1] - points[it - 1]).toDouble())
    }.toFloat()
}

/**
 * Turns a picture into finger strokes.
 *
 * LINES: flow-guided difference of Gaussians, thinned to centre lines and traced.
 * SHADED: the same outlines plus lines that follow the shape of the subject and pack closer where it is darker.
 * COLOR: areas filled with the nearest palette colours, then outlined with the darkest one.
 *
 * Pure Kotlin, so it runs in unit tests. [detail] is 0..1; [pen] is the brush width in the pixels of [image].
 */
class Artist(private val image: Pixels, private val detail: Float, private val pen: Float) {
    private val w = image.w
    private val h = image.h
    private val gray = stretch(FloatArray(w * h) { luma(image.rgb[it]) })

    fun draw(style: Style, palette: IntArray = intArrayOf()): List<Stroke> = when (style) {
        Style.LINES -> lines(detail)
        Style.SHADED -> lines(detail * 0.6f) + shading()
        Style.COLOR -> fills(palette) + lines(detail * 0.7f).map { Stroke(it.points, darkest(palette)) }
    }

    // ---- Outlines ----

    private fun lines(detail: Float): List<Stroke> {
        val base = blur(gray, 1.6f - detail)
        val (tx, ty) = tangents(base, 2.5f, 0f)
        val sigma = 1.7f - 0.8f * detail
        val response = flowDog(base, tx, ty, sigma)
        val weak = -(0.014f - 0.009f * detail)
        val mask = hysteresis(response, weak, weak * 2.2f)
        thin(mask)
        // Lines closer than the brush would merge into a blob, so a thick brush keeps only the longer ones.
        val shortest = max(26f - 18f * detail, pen * 1.6f)
        return link(trace(mask)).map(::smooth).filter { it.length >= shortest }.sortedByDescending { it.length }
    }

    private fun flowDog(src: FloatArray, tx: FloatArray, ty: FloatArray, sigma: Float): FloatArray {
        val wide = sigma * 1.6f
        val reach = ceil(wide * 2.5f).toInt()
        val kernel = FloatArray(2 * reach + 1)
        var a = 0f; var b = 0f
        for (i in -reach..reach) { a += gauss(i.toFloat(), sigma); b += gauss(i.toFloat(), wide) }
        for (i in -reach..reach) kernel[i + reach] = gauss(i.toFloat(), sigma) / a - gauss(i.toFloat(), wide) / b
        val across = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            var sum = 0f
            for (t in -reach..reach) sum += kernel[t + reach] * sample(src, x - ty[i] * t, y + tx[i] * t)
            across[i] = sum
        }
        val steps = 8
        val weights = FloatArray(steps + 1) { gauss(it.toFloat(), 3.2f) }
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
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
        }
        return out
    }

    private fun hysteresis(r: FloatArray, weak: Float, strong: Float): BooleanArray {
        val mask = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var n = 0
        for (i in r.indices) if (r[i] < strong) { mask[i] = true; stack[n++] = i }
        while (n > 0) {
            val i = stack[--n]
            neighbours(i) { j -> if (!mask[j] && r[j] < weak) { mask[j] = true; stack[n++] = j } }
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
        val cell = 4
        val gw = w / cell + 1; val gh = h / cell + 1
        val head = IntArray(gw * gh) { -1 }
        var px = FloatArray(1 shl 14); var py = FloatArray(1 shl 14); var next = IntArray(1 shl 14)
        var count = 0
        fun add(x: Float, y: Float) {
            if (count == px.size) { px = px.copyOf(count * 2); py = py.copyOf(count * 2); next = next.copyOf(count * 2) }
            val c = (y / cell).toInt() * gw + (x / cell).toInt()
            px[count] = x; py[count] = y; next[count] = head[c]; head[c] = count++
        }
        fun free(x: Float, y: Float, r: Float): Boolean {
            val r2 = r * r
            for (cy in max(0, ((y - r) / cell).toInt())..min(gh - 1, ((y + r) / cell).toInt()))
                for (cx in max(0, ((x - r) / cell).toInt())..min(gw - 1, ((x + r) / cell).toInt())) {
                    var k = head[cy * gw + cx]
                    while (k >= 0) {
                        val dx = px[k] - x; val dy = py[k] - y
                        if (dx * dx + dy * dy < r2) return false
                        k = next[k]
                    }
                }
            return true
        }
        val random = Random(7)
        val seeds = (0 until w * h).filter { gap[it] < Float.MAX_VALUE && random.nextInt(3) == 0 }.shuffled(random).sortedBy { (gap[it] / pen).toInt() }
        val strokes = mutableListOf<Stroke>()
        val longest = max(w, h) * 0.45f
        val step = 1.5f
        for (seed in seeds) {
            val sx = (seed % w).toFloat(); val sy = (seed / w).toFloat()
            if (!free(sx, sy, gap[seed])) continue
            val halves = List(2) { side ->
                val half = ArrayList<Float>()
                var x = sx; var y = sy
                var dx = tx[seed] * (1 - 2 * side); var dy = ty[seed] * (1 - 2 * side)
                var walked = 0f
                while (walked < longest / 2) {
                    x += dx * step; y += dy * step; walked += step
                    if (x < 1 || y < 1 || x > w - 2 || y > h - 2) break
                    val j = (y + 0.5f).toInt() * w + (x + 0.5f).toInt()
                    if (gap[j] == Float.MAX_VALUE || !free(x, y, gap[j] * 0.72f)) break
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
            for (i in points.indices step 2) add(points[i], points[i + 1])
            strokes += Stroke(points.toFloatArray())
        }
        return strokes.sortedByDescending { it.length }
    }

    // ---- Colour ----

    private fun darkest(palette: IntArray) = palette.indices.minByOrNull { luma(palette[it]) } ?: -1

    private fun fills(palette: IntArray): List<Stroke> {
        if (palette.isEmpty()) return emptyList()
        // The untouched canvas acts as one more colour that costs nothing to paint.
        val colors = palette + WHITE
        val labs = colors.map(::lab)
        val smooth = List(3) { c -> blur(FloatArray(w * h) { (image.rgb[it] shr (16 - 8 * c) and 255).toFloat() }, 1.1f - 0.5f * detail) }
        var index = IntArray(w * h) { i ->
            val p = lab((smooth[0][i].toInt() shl 16) or (smooth[1][i].toInt() shl 8) or smooth[2][i].toInt())
            labs.indices.minByOrNull { k -> distance(p, labs[k]) }!!
        }
        repeat(2) { index = majority(index, colors.size, max(1, (pen / 2).toInt())) }
        absorbSpecks(index, colors.size, (pen * pen * (20 - 14 * detail)).toInt())
        val result = mutableListOf<Stroke>()
        val areas = IntArray(colors.size).also { a -> index.forEach { a[it]++ } }
        val order = palette.indices.filter { areas[it] > 0 && distance(labs[it], labs.last()) > 5f }.sortedByDescending { areas[it] }
        val rank = IntArray(colors.size) { order.indexOf(it) }
        val row = max(1f, pen * 0.8f)
        for ((turn, c) in order.withIndex()) {
            var y = row / 2
            while (y < h) {
                val base = y.toInt() * w
                var x = 0
                while (x < w) {
                    if (index[base + x] != c) { x++; continue }
                    val from = x
                    var end = x
                    // Run straight across details that a later colour will cover, instead of lifting the brush.
                    while (x < w && (index[base + x] == c || (rank[index[base + x]] > turn && x - end < pen * 12))) {
                        if (index[base + x] == c) end = x
                        x++
                    }
                    x = end + 1
                    // Inset by half a brush so paint stays inside its area.
                    val a = from + pen / 2; val b = x - pen / 2
                    if (b > a) result += Stroke(floatArrayOf(a, y, b, y), c)
                }
                y += row
            }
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
        val votes = IntArray(colors)
        for (y in 0 until h) {
            votes.fill(0)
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
        for (i in tx.indices) {
            val angle = 0.5f * atan2(2 * (xy[i] + bias), xx[i] - yy[i]) + (PI / 2).toFloat()
            tx[i] = cos(angle); ty[i] = sin(angle)
        }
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
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (i in -r..r) s += k[i + r] * src[y * w + (x + i).coerceIn(0, w - 1)]
            mid[y * w + x] = s
        }
        for (y in 0 until h) for (i in -r..r) {
            val from = (y + i).coerceIn(0, h - 1) * w
            val g = k[i + r]
            for (x in 0 until w) out[y * w + x] += g * mid[from + x]
        }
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

        /** Used for previews until the real colours are picked from the drawing app. */
        val PREVIEW_PALETTE = intArrayOf(
            0x000000, 0x7F7F7F, 0xC3C3C3, 0x880015, 0xED1C24, 0xFF7F27, 0xFFF200, 0x22B14C, 0xB5E61D,
            0x00A2E8, 0x3F48CC, 0xA349A4, 0xFFAEC9, 0xB97A57, 0xEFE4B0, 0x99D9EA,
        )

        fun luma(rgb: Int) = (0.299f * (rgb shr 16 and 255) + 0.587f * (rgb shr 8 and 255) + 0.114f * (rgb and 255)) / 255f

        private fun lab(rgb: Int): FloatArray {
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

        private fun distance(a: FloatArray, b: FloatArray) = sqrt((a[0] - b[0]).pow(2) + 2 * ((a[1] - b[1]).pow(2) + (a[2] - b[2]).pow(2)))
    }
}

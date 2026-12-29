package com.xry.assistant

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** What the studio hands over. [strokes] were planned for a brush [brush] wide, in the pixels of [image]. */
class Job(
    val image: Pixels, val preview: android.graphics.Bitmap, val strokes: List<Stroke>, val brush: Float,
    val look: Look,
    /** The brush width in screen pixels set by hand, or 0 to measure it. */
    val pen: Float,
    val speed: Speed,
) {
    val style get() = look.style
    val detail get() = look.detail
}

/** What a session needs from the phone. [play] and [shoot] are asynchronous and must be called on the main thread by the host. */
interface Stage {
    /** Milliseconds between two touch points. */
    val sampleMs: Long
    /** Whether the screen can be read at all. */
    val canSee: Boolean
    /** Performs the gesture and reports true when it ran to its end. */
    fun play(gesture: GestureDescription, done: (Boolean) -> Unit)
    /** The visible part of [area], without Xry's own windows, or null when the app forbids screenshots. */
    fun shoot(area: Rect, done: (Pixels?) -> Unit)
    fun progress(percent: Int, left: Long)
    /** Shows that drawing is on hold; [reason] is null when the user paused it. */
    fun paused(percent: Int, reason: String?)
    fun note(text: String)
    /** The drawing ended. With [more], [Session.resume] checks and tidies it once more. */
    fun finished(message: String?, more: Boolean)
}

/** Draws one job from start to end on its own thread: sets up the brush, draws, checks the result and repairs it. */
class Session(private val job: Job, private val rect: Rect, private val game: Game, private val prefs: Prefs, private val stage: Stage) : Runnable {
    private class Stopped : RuntimeException()
    private enum class Tool { UNKNOWN, BRUSH, BUCKET }

    /** Set to make the drawing hold after the current gesture. */
    @Volatile var pausing = false
    @Volatile var paused = false
        private set
    @Volatile private var stopped = false
    /** The drawing is done and only waits for the user to ask for more tidying. */
    @Volatile var resting = false
        private set
    private val wake = Semaphore(0)
    private var tool = Tool.UNKNOWN
    private var color = -1
    private var spent = 0L
    private var total = 1L
    private var pour = game.canPour && stage.canSee && job.style == Style.COLOR
    private val palette = IntArray(game.palette.size) { game.palette[it].rgb }
    private val scale = rect.width().toFloat() / job.image.w

    fun resume() { if (paused) { paused = false; pausing = false; wake.release() } }
    fun stop() { stopped = true; wake.release() }

    override fun run() {
        val message = try {
            val end = draw()
            while (canTidy) {
                resting = true; paused = true
                wake.drainPermits()
                stage.finished(end(), true)
                wake.acquire()
                if (stopped) return
                resting = false; pausing = false
                nap(300)
                tool = Tool.UNKNOWN; color = -1
                polish(true)
            }
            end()
        } catch (e: Stopped) {
            return
        } catch (e: InterruptedException) {
            return
        } catch (e: RuntimeException) {
            Log.e("Xry", "Drawing failed", e)
            "صار خطأ أثناء الرسم"
        }
        if (!stopped) stage.finished(message, false)
    }

    /** Draws everything and returns a function that words the result. */
    private fun draw(): () -> String {
        stage.note("أجهّز القلم والرسمة…")
        select(Tool.BRUSH)
        val measure = job.pen == 0f && stage.canSee
        var width = if (job.pen > 0) job.pen else prefs.pen
        if (measure) game.sizes.minByOrNull { abs(it.width - ideal()) }?.let { size -> tap(size.spot); width = size.width }
        var paper = Artist.WHITE
        if (stage.canSee && job.style == Style.COLOR) shot(rect)?.let { paper = common(it) }
        var strokes = plan(width, paper)
        if (strokes.isEmpty()) return { "ما لقيت خطوطًا بهذه الصورة. زد التفاصيل أو اختر صورة أوضح" }
        blank = if (stage.canSee) shot(rect) else null
        if (measure && blank != null) {
            var ink = probe(strokes)
            if (ink != null && game.sizes.isEmpty() && ink.width > ideal() * 2) {
                hold("القلم سميك (${"%.0f".format(ink.width)} بكسل) والتفاصيل راح تضيع. الأحسن: اضغط تراجع باللعبة، صغّر القلم إلى ${"%.0f".format(ideal())} تقريبًا، ثم إكمال")
                // Measured on another line, because this one may still be there under the thinner brush.
                ink = probe(strokes, 1) ?: ink
            }
            if (ink != null) {
                prefs.pen = ink.width
                Log.i("Xry", "Brush ${ink.width}, scale $scale")
                if (abs(ink.width / width - 1) > 0.12f) strokes = plan(ink.width, paper)
                width = ink.width; inkColor = ink.rgb
                stage.note("قلمك سماكته ${"%.0f".format(width)} بكسل، ضبطت الرسمة عليه ✓")
                nap(900)
            }
        }
        val whole = Plan(strokes, job.speed, stage.sampleMs)
        total = max(1, whole.millis)
        brush = width; drawn = strokes
        // Colours are checked and tidied before the outlines go on top.
        val lines = strokes.drop(filled)
        if (areas != null) {
            paint(Plan(strokes.take(filled), job.speed, stage.sampleMs))
            polish(false)
            if (lines.isNotEmpty()) paint(Plan(lines, job.speed, stage.sampleMs))
        } else paint(whole)
        if (blank != null) fixed += repair()
        return { "خلصت الرسمة ✓" + (if (tidied > 0) "\nدمجت $tidied مكان بين الألوان" else "") + if (fixed > 0) "\nوصلّحت $fixed خط ناقص" else "" }
    }

    // What is needed to check the drawing again later.
    private var drawn = emptyList<Stroke>()
    private var areas: IntArray? = null
    private var filled = 0
    private var brush = 1f
    private var blank: Pixels? = null
    private var inkColor: Int? = null
    private var fixed = 0
    private var tidied = 0
    private val canTidy get() = areas != null && blank != null

    /** Covers gaps and ridges between the colours. With [finished] the outlines are already there: they are left alone and mended after. */
    private fun polish(finished: Boolean) {
        val plan = areas ?: return
        val clear = blank ?: return
        val left = max(0, rect.left); val top = max(0, rect.top)
        val over = BooleanArray(clear.rgb.size)
        if (finished) {
            val r = brush.toInt() + 1
            // The outlines' pixels, found by walking along them.
            for (s in drawn.drop(filled)) for (i in 2 until s.points.size step 2) {
                val x0 = s.points[i - 2]; val y0 = s.points[i - 1]; val x1 = s.points[i]; val y1 = s.points[i + 1]
                val steps = max(1, (hypot(x1 - x0, y1 - y0) / 2).toInt())
                for (k in 0..steps) {
                    val cx = (x0 + (x1 - x0) * k / steps - left).toInt(); val cy = (y0 + (y1 - y0) * k / steps - top).toInt()
                    for (y in max(0, cy - r)..min(clear.h - 1, cy + r)) for (x in max(0, cx - r)..min(clear.w - 1, cx + r)) over[y * clear.w + x] = true
                }
            }
        }
        val target = IntArray(clear.rgb.size) {
            val x = ((it % clear.w + left - rect.left) / scale).toInt(); val y = ((it / clear.w + top - rect.top) / scale).toInt()
            if (x in 0 until job.image.w && y in 0 until job.image.h) plan[y * job.image.w + x] else -1
        }
        val before = spent; val whole = total
        repeat(2) {
            stage.note("أدمج الألوان وأسد الفراغات…")
            val now = settled(rect) ?: return
            if (now.w != clear.w || now.h != clear.h) return
            val strokes = Screen.tidy(target, palette, now, brush) { over[it] }
            Log.i("Xry", "Tidying ${strokes.size} places")
            if (strokes.isEmpty()) return@repeat
            val work = Plan(strokes.map { it.placed(1f, left.toFloat(), top.toFloat()) }, job.speed, stage.sampleMs)
            total = max(1, work.millis); spent = 0
            paint(work)
            tidied += strokes.size
        }
        spent = before; total = whole
        if (finished) fixed += repair()
    }

    /** A brush that suits this drawing: thinner for more detail, but never too thin to fill the frame. */
    private fun ideal() = (rect.width() * (0.011f - 0.006f * job.detail)).coerceIn(3f, 24f)

    /** The drawing in screen coordinates for a brush [width] wide. */
    private fun plan(width: Float, paper: Int): List<Stroke> {
        val brush = (width / scale).coerceAtLeast(0.8f)
        // The preview is reused unless the brush differs or the real colours are only known now.
        val planned = if (job.style != Style.COLOR && abs(brush / job.brush - 1) < 0.08f) job.strokes
        else Artist(job.image, job.detail, brush, job.look.merge, job.look.outline, job.look.vivid, STRAY / scale).run {
            draw(job.style, palette, paper, pour).also { filled = fills; this@Session.areas = areas }
        }
        return planned.map { it.placed(scale, rect.left.toFloat(), rect.top.toFloat()) }
    }

    // ---- Measuring the brush ----

    /** Draws a piece of the drawing itself, so the measurement leaves no stray mark. Null when the user chose to go on without it. */
    private fun probe(strokes: List<Stroke>, turn: Int = 0): Ink? {
        val lines = strokes.filter { it.fill == null }
        val dot = job.style == Style.DOTS || job.style == Style.ONE_LINE
        val stroke = if (dot) lines[min(turn, lines.lastIndex)] else lines.filter { it.color == lines.last().color }.sortedByDescending { it.length }.let { it[min(turn, it.lastIndex)] }
        val path = if (dot) stroke.points.let { p -> val i = if (lines.size > 1) 0 else min(p.size - 2, turn * p.size / 4 * 2); floatArrayOf(p[i], p[i + 1], p[i] + 0.5f, p[i + 1] + 0.5f) } else piece(stroke, 140f)
        val area = Rect(rect.right, rect.bottom, rect.left, rect.top)
        for (i in path.indices step 2) { area.left = min(area.left, path[i].toInt()); area.right = max(area.right, path[i].toInt()); area.top = min(area.top, path[i + 1].toInt()); area.bottom = max(area.bottom, path[i + 1].toInt()) }
        area.inset(-REACH, -REACH)
        while (true) {
            repeat(2) {
                if (stroke.color >= 0) pick(stroke.color)
                val before = shot(area) ?: return null
                if (perform(listOf(Stroke(path)), 0) >= 0) { hold(null); return@repeat }
                measure(before, area, path)?.let { return it }
            }
            // Drawing on would waste minutes when the pen is not selected or the frame is off the canvas.
            hold("القلم ما ترك أثر واضح. تأكد أن القلم مختار ولونه يبين على الورقة، ثم اضغط إكمال")
            if (skipProbe) return null
        }
    }

    /** The brush that drew [path] since [before], in screen coordinates. A slow app gets a few seconds to show it. */
    private fun measure(before: Pixels, area: Rect, path: FloatArray): Ink? {
        // Screenshots are cropped at the screen's edge, so the path is measured in the crop's coordinates.
        val local = FloatArray(path.size) { path[it] - if (it and 1 == 0) max(0, area.left) else max(0, area.top) }
        repeat(4) {
            val after = settled(area) ?: return null
            val ink = Screen.ink(before, after, local)
            if (ink != null && ink.width in 0.7f..160f) return ink
        }
        return null
    }

    /** A shot taken once the area has stopped changing. */
    private fun settled(area: Rect): Pixels? {
        nap(200)
        var last = shot(area) ?: return null
        repeat(6) {
            nap(150)
            val now = shot(area) ?: return null
            if (now.rgb.size == last.rgb.size && now.rgb.indices.count { Screen.gap(now.rgb[it], last.rgb[it]) > 12 } <= now.rgb.size / 2000) return now
            last = now
        }
        return last
    }

    @Volatile private var skipProbe = false
    /** Continues without measuring the brush. */
    fun resumeBlind() { skipProbe = true; resume() }

    /** Up to [most] pixels of [s], from near its middle. */
    private fun piece(s: Stroke, most: Float): FloatArray {
        val p = s.points
        if (s.length <= most) return p
        if (p.size == 4) return floatArrayOf(p[0], p[1], p[0] + (p[2] - p[0]) * most / s.length, p[1] + (p[3] - p[1]) * most / s.length)
        val from = p.size / 2 / 4 * 2
        var walked = 0f
        var to = from + 2
        while (to < p.size && walked < most) { walked += hypot(p[to] - p[to - 2], p[to + 1] - p[to - 1]); to += 2 }
        return p.copyOfRange(from, to)
    }

    private fun common(shot: Pixels): Int = shot.rgb.asSequence().filterIndexed { i, _ -> i % 37 == 0 }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: Artist.WHITE

    // ---- Drawing ----

    private fun paint(plan: Plan) {
        val queue = ArrayDeque(plan.batches)
        var skip = 0
        while (queue.isNotEmpty()) {
            checkpoint()
            val batch = queue.first()
            stage.progress((spent * 100 / total).toInt().coerceAtMost(100), max(0, total - spent))
            if (batch.fill != null) {
                val group = queue.takeWhile { it.fill != null && it.color == batch.color }
                if (pour && pourAll(group)) {
                    repeat(group.size) { spent += queue.removeFirst().millis + Plan.FILL_MS }
                } else {
                    pour = false
                    val instead = queue.flatMap { b -> b.fill?.instead ?: b.strokes }
                    queue.clear(); queue += Plan(instead, job.speed, stage.sampleMs).batches
                    total = spent + queue.sumOf { it.millis }
                }
                continue
            }
            if (batch.color >= 0) pick(batch.color)
            select(Tool.BRUSH)
            val stoppedAt = perform(batch.strokes, skip, batch)
            if (stoppedAt < 0) { spent += batch.millis; queue.removeFirst(); skip = 0 }
            else { skip = stoppedAt; hold(null) }
        }
    }

    /** Taps the bucket inside each prepared area. False, with the canvas restored, when the paint did not land as expected. */
    private fun pourAll(group: List<Batch>): Boolean {
        val margin = Rect(rect).apply { inset(-rect.width() / 12, -rect.width() / 12) }
        pick(group[0].color)
        select(Tool.BRUSH)
        val before = shot(margin) ?: return false
        select(Tool.BUCKET)
        for (b in group) tap(Spot(b.strokes[0].points[0], b.strokes[0].points[1]))
        fun changed(): Int { val now = settled(margin) ?: return -1; return now.rgb.indices.count { Screen.gap(now.rgb[it], before.rgb[it]) > 12 } }
        val expected = group.sumOf { it.fill!!.area.toDouble() }
        var count = 0
        // Too little paint may only mean that the app is still busy pouring.
        for (i in 1..5) {
            count = changed()
            if (count > expected * 0.5 && count < expected * 1.25 + 400) return true
            if (count > expected) break
        }
        Log.i("Xry", "Bucket changed $count pixels instead of $expected")
        val undo = game.undo
        val clean = before.rgb.size / 400
        if (count > clean && undo != null) for (k in group) {
            tap(undo)
            if (changed() in 0..clean) break
        }
        if (changed() !in 0..clean) hold("السطل انسكب خارج مكانه. اضغط تراجع باللعبة، ثم إكمال وأكمّل بالقلم")
        return false
    }

    private fun repair(): Int {
        val blank = blank ?: return 0
        val strokes = drawn; val ink = inkColor
        // Single dots are too small to judge, and without a palette or a measured ink there is nothing to compare with.
        if (job.style == Style.DOTS || (ink == null && job.style != Style.COLOR)) return 0
        val local = strokes.map { it.placed(1f, -max(0, rect.left).toFloat(), -max(0, rect.top).toFloat()) }
        val length = local.sumOf { it.length.toDouble() }
        var fixed = 0
        repeat(2) {
            stage.note("أفحص الرسمة وأصلّح الناقص…")
            val now = settled(rect) ?: return fixed
            if (now.w != blank.w || now.h != blank.h) return fixed
            val missing = Screen.missing(local, brush, now.w, now.h, { if (it.color >= 0) palette[it.color] else ink!! }, { x, y -> now.rgb[y * now.w + x] }, { x, y -> blank.rgb[y * now.w + x] })
            // So much missing means the page moved or the brush is see-through; drawing again would only add mess.
            if (missing.isEmpty() || missing.sumOf { it.length.toDouble() } > length * 0.4) return fixed
            Log.i("Xry", "Repairing ${missing.size} strokes")
            val plan = Plan(missing.map { it.placed(1f, max(0, rect.left).toFloat(), max(0, rect.top).toFloat()) }, job.speed, stage.sampleMs)
            total = plan.millis; spent = 0
            paint(plan)
            fixed += missing.size
        }
        return fixed
    }

    // ---- Learning the brush sizes ----

    /** Tries each of [spots] on the empty page and returns the widths they draw, or null when stopped. */
    fun learn(spots: List<Spot>): List<Size>? = try { learnSizes(spots) } catch (e: Stopped) { null } catch (e: InterruptedException) { null }

    private fun learnSizes(spots: List<Spot>): List<Size> {
        val result = mutableListOf<Size>()
        select(Tool.BRUSH)
        spots.forEachIndexed { i, spot ->
            stage.note("أجرّب حجم ${i + 1} من ${spots.size}…")
            tap(spot)
            val y = rect.top + rect.height() * (i + 1f) / (spots.size + 1)
            val path = floatArrayOf(rect.left + rect.width() * 0.4f, y, rect.left + rect.width() * 0.6f, y)
            val before = shot(rect) ?: return result
            perform(listOf(Stroke(path)), 0)
            val ink = measure(before, rect, path)
            if (ink != null) result += Size(spot, ink.width)
            game.undo?.let { if (ink != null) { tap(it); nap(200) } }
        }
        return result.distinctBy { (it.width * 2).toInt() }
    }

    // ---- Talking to the phone ----

    private fun pick(index: Int) {
        if (index == color) return
        val s = game.palette.getOrNull(index) ?: return
        tap(Spot(s.x, s.y))
        color = index
    }

    private fun select(wanted: Tool) {
        if (tool == wanted) return
        val spot = if (wanted == Tool.BRUSH) game.brush else game.bucket
        if (spot != null) tap(spot)
        tool = wanted
    }

    private fun tap(spot: Spot) {
        while (!play(listOf(GestureDescription.StrokeDescription(Path().apply { moveTo(spot.x, spot.y) }, 0, 60)))) hold(null)
        nap(280)
    }

    /** Draws from stroke [from] on. Returns -1 when done, or the index of the stroke that was interrupted. */
    private fun perform(strokes: List<Stroke>, from: Int, timing: Batch? = null): Int {
        val batch = timing ?: Plan(strokes, Speed.PRECISE, stage.sampleMs).batches[0]
        val shift = batch.starts[from]
        val parts = (from until batch.strokes.size).map { i ->
            val p = batch.strokes[i].points
            val path = Path().apply { moveTo(max(0f, p[0]), max(0f, p[1])); for (k in 2 until p.size step 2) lineTo(max(0f, p[k]), max(0f, p[k + 1])) }
            GestureDescription.StrokeDescription(path, batch.starts[i] - shift, batch.durations[i])
        }
        val began = SystemClock.uptimeMillis()
        if (play(parts)) return -1
        val elapsed = SystemClock.uptimeMillis() - began
        return batch.starts.indexOfLast { it - shift <= elapsed }.coerceAtLeast(from)
    }

    private fun play(parts: List<GestureDescription.StrokeDescription>): Boolean {
        checkpoint()
        val gesture = GestureDescription.Builder().apply { parts.forEach(::addStroke) }.build()
        return wait(60_000) { stage.play(gesture, it) } ?: false
    }

    private fun shot(area: Rect): Pixels? {
        checkpoint()
        return wait<Pixels?>(8_000) { stage.shoot(area, it) }
    }

    private fun <T> wait(most: Long, start: ((T) -> Unit) -> Unit): T? {
        val done = Semaphore(0)
        var result: T? = null
        start { result = it; done.release() }
        done.tryAcquire(most, TimeUnit.MILLISECONDS)
        if (stopped) throw Stopped()
        return result
    }

    private fun nap(ms: Long) { Thread.sleep(ms); if (stopped) throw Stopped() }

    private fun checkpoint() {
        if (stopped) throw Stopped()
        if (pausing) hold(null)
    }

    /** Waits until the user resumes. The user may have changed the pen meanwhile, so it is chosen again. */
    private fun hold(reason: String?) {
        pausing = false
        wake.drainPermits()
        paused = true
        stage.paused((spent * 100 / total).toInt().coerceAtMost(100), reason)
        wake.acquire()
        if (stopped) throw Stopped()
        nap(300)
        tool = Tool.UNKNOWN; color = -1
    }

    private companion object {
        /** How far around the test line the screen is compared, so brushes of up to this radius are measured. */
        /** How far, in screen pixels, touch sampling and measuring may put a line off its place. */
        const val STRAY = 0.8f
        const val REACH = 90
    }
}

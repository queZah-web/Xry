package com.xry.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** Shows a drawing, and on [play] draws it again stroke by stroke. */
class PreviewView(context: Context) : View(context) {
    private var strokes = emptyList<Stroke>()
    private var brush = 1f
    private var palette = Artist.PREVIEW_PALETTE
    private var still: Bitmap? = null
    private var moving: Bitmap? = null
    private var stroke = 0
    private var point = 0
    private var perFrame = 1f
    private val filter = Paint(Paint.FILTER_BITMAP_FLAG)
    private val background = Paint().apply { color = Color.WHITE }

    /** Shows a plain picture, or nothing. */
    fun show(picture: Bitmap?) { strokes = emptyList(); still = picture; moving = null; invalidate() }

    fun show(drawing: Bitmap, strokes: List<Stroke>, brush: Float, palette: IntArray) { this.strokes = strokes; this.palette = palette; this.brush = brush; still = drawing; moving = null; invalidate() }

    fun play() {
        val s = still ?: return
        if (strokes.isEmpty()) return
        moving = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        stroke = 0; point = 0
        perFrame = strokes.sumOf { it.length.toDouble() + 2 }.toFloat() / FRAMES
        invalidate()
    }

    private fun advance(target: Bitmap) {
        val c = Canvas(target).apply { scale(SCALE, SCALE) }
        var left = perFrame
        while (left > 0 && stroke < strokes.size) {
            val p = strokes[stroke].points
            val from = point
            while (left > 0 && point + 3 < p.size) { left -= hypot(p[point + 2] - p[point], p[point + 3] - p[point + 1]); point += 2 }
            draw(c, strokes[stroke], brush, palette, from, point)
            if (point + 3 >= p.size) { stroke++; point = 0; left -= 2 }
        }
        if (stroke == strokes.size) moving = null
    }

    override fun onDraw(c: Canvas) {
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), background)
        moving?.let { advance(it); postInvalidateOnAnimation() }
        val b = moving ?: still ?: return
        val k = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * k; val h = b.height * k
        c.drawBitmap(b, null, RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2), filter)
    }

    companion object {
        /** Drawings are rendered this much larger than the picture they were made from. */
        const val SCALE = 1.5f
        private const val FRAMES = 300

        fun render(w: Int, h: Int, strokes: List<Stroke>, brush: Float, palette: IntArray): Bitmap {
            val out = Bitmap.createBitmap((w * SCALE).toInt(), (h * SCALE).toInt(), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out).apply { drawColor(Color.WHITE); scale(SCALE, SCALE) }
            for (s in strokes) draw(canvas, s, brush, palette, 0, s.points.size - 2)
            return out
        }

        private val paint = ThreadLocal.withInitial {
            Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        }

        private fun draw(c: Canvas, s: Stroke, brush: Float, palette: IntArray, from: Int, to: Int) {
            val p = paint.get()!!
            p.strokeWidth = brush
            p.color = if (s.color < 0) Color.BLACK else palette[s.color] or (0xFF shl 24)
            val path = Path().apply { moveTo(s.points[from], s.points[from + 1]); for (i in from + 2..to step 2) lineTo(s.points[i], s.points[i + 1]) }
            c.drawPath(path, p)
        }
    }
}

/** Lets the user drag a crop rectangle over [picture]. */
@SuppressLint("ViewConstructor")
class CropView(context: Context, private val picture: Bitmap) : View(context) {
    private val area = RectF()
    private val crop = RectF()
    private val unit = resources.displayMetrics.density
    private val filter = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint().apply { color = 0xAA10131C.toInt() }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2 * unit }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5468FF") }
    /** Which sides follow the finger. */
    private var left = false; private var top = false; private var right = false; private var bottom = false
    private var lastX = 0f; private var lastY = 0f

    fun result(): Bitmap {
        val k = picture.width / area.width()
        val r = Rect(((crop.left - area.left) * k).toInt(), ((crop.top - area.top) * k).toInt(), ((crop.right - area.left) * k).toInt(), ((crop.bottom - area.top) * k).toInt())
        if (!r.intersect(0, 0, picture.width, picture.height) || r.width() < 16 || r.height() < 16) return picture
        return Bitmap.createBitmap(picture, r.left, r.top, r.width(), r.height())
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val pad = 24 * unit
        val k = min((w - 2 * pad) / picture.width, (h - 2 * pad) / picture.height)
        val pw = picture.width * k; val ph = picture.height * k
        area.set((w - pw) / 2, (h - ph) / 2, (w + pw) / 2, (h + ph) / 2)
        crop.set(area)
    }

    override fun onDraw(c: Canvas) {
        c.drawBitmap(picture, null, area, filter)
        c.drawRect(0f, 0f, width.toFloat(), crop.top, shade); c.drawRect(0f, crop.bottom, width.toFloat(), height.toFloat(), shade)
        c.drawRect(0f, crop.top, crop.left, crop.bottom, shade); c.drawRect(crop.right, crop.top, width.toFloat(), crop.bottom, shade)
        c.drawRect(crop, edge)
        for (x in floatArrayOf(crop.left, crop.right)) for (y in floatArrayOf(crop.top, crop.bottom)) c.drawCircle(x, y, 10 * unit, knob)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) {
            val near = 32 * unit
            left = abs(e.x - crop.left) < near; right = !left && abs(e.x - crop.right) < near
            top = abs(e.y - crop.top) < near; bottom = !top && abs(e.y - crop.bottom) < near
        } else if (e.action == MotionEvent.ACTION_MOVE) {
            val dx = e.x - lastX; val dy = e.y - lastY
            val least = 48 * unit
            if (left || right || top || bottom) {
                if (left) crop.left = (crop.left + dx).coerceIn(area.left, maxOf(area.left, crop.right - least))
                if (right) crop.right = (crop.right + dx).coerceIn(min(area.right, crop.left + least), area.right)
                if (top) crop.top = (crop.top + dy).coerceIn(area.top, maxOf(area.top, crop.bottom - least))
                if (bottom) crop.bottom = (crop.bottom + dy).coerceIn(min(area.bottom, crop.top + least), area.bottom)
            } else crop.offset(dx.coerceIn(area.left - crop.left, area.right - crop.right), dy.coerceIn(area.top - crop.top, area.bottom - crop.bottom))
            invalidate()
        }
        lastX = e.x; lastY = e.y
        return true
    }
}

package com.xry.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.text.TextPaint
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Writes a name in a decorative Arabic typeface, optionally inside an ornament. */
object Lettering {
    val FONTS = listOf("رقعة" to R.font.ruqaa, "رقّاص" to R.font.rakkas, "ليمونادة" to R.font.lemonada, "كوفي" to R.font.kufi)
    val ORNAMENTS = listOf("بدون", "نجمة إسلامية", "ورود", "قلب")

    fun write(context: Context, text: String, font: Int, ornament: Int): Bitmap {
        val size = 1200
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out).apply { drawColor(Color.WHITE) }
        val mid = size / 2f
        when (ornament) {
            1 -> star(c, mid)
            2 -> flowers(c, mid)
            3 -> heart(c, mid)
        }
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = context.resources.getFont(FONTS[font].second); textSize = 300f; color = Color.parseColor("#101828"); textAlign = Paint.Align.CENTER }
        val lines = wrap(text.trim())
        val widest = lines.maxOf { l -> Rect().also { paint.getTextBounds(l, 0, l.length, it) }.width() }.coerceAtLeast(1)
        val room = if (ornament == 0) 1120f else 700f
        val tall = lines.size * 1.35f
        paint.textSize = min(300f * room / widest, room * (if (ornament == 0) 1f else 0.85f) / tall)
        val step = paint.textSize * 1.35f
        // Centred on the visible shapes, because Arabic typefaces leave uneven space above and below.
        val top = Rect().also { paint.getTextBounds(lines.first(), 0, lines.first().length, it) }.top.toFloat()
        val bottom = Rect().also { paint.getTextBounds(lines.last(), 0, lines.last().length, it) }.bottom + step * (lines.size - 1)
        val shift = mid - (top + bottom) / 2 - if (ornament == 3) 40f else 0f
        lines.forEachIndexed { i, l -> c.drawText(l, mid, shift + step * i, paint) }
        return out
    }

    /** Splits long text into up to three lines of similar length. */
    private fun wrap(text: String): List<String> {
        val words = text.split(Regex("\\s+"))
        val count = min(words.size, 1 + text.length / 14).coerceAtMost(3)
        val target = text.length.toFloat() / count
        val lines = mutableListOf("")
        for (w in words) {
            if (lines.last().isNotEmpty() && lines.size < count && lines.last().length + w.length / 2f > target) lines += ""
            lines[lines.size - 1] = (lines.last() + " " + w).trim()
        }
        return lines
    }

    private fun pen(color: String, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.parseColor(color); style = Paint.Style.STROKE; strokeWidth = width; strokeJoin = Paint.Join.ROUND }
    private fun fill(color: String) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.parseColor(color) }

    private fun ring(mid: Float, radius: Float, count: Int, turn: Float = 0f, draw: (Float, Float, Float) -> Unit) {
        for (i in 0 until count) { val a = (2 * PI * i / count).toFloat() + turn; draw(mid + radius * cos(a), mid + radius * sin(a), a) }
    }

    /** Overlapping squares and an interlaced band, as in classical tile work. */
    private fun star(c: Canvas, mid: Float) {
        val gold = pen("#C8901E", 9f); val blue = pen("#1F5FA8", 9f)
        fun polygon(radius: Float, corners: Int, skip: Int, turn: Float, paint: Paint) {
            for (start in 0 until if (corners % skip == 0) skip else 1) {
                val p = Path()
                val n = if (corners % skip == 0) corners / skip else corners
                for (k in 0 until n) {
                    val a = (2 * PI * (start + k * skip) / corners).toFloat() + turn
                    val x = mid + radius * cos(a); val y = mid + radius * sin(a)
                    if (k == 0) p.moveTo(x, y) else p.lineTo(x, y)
                }
                p.close(); c.drawPath(p, paint)
            }
        }
        polygon(580f, 16, 4, 0f, gold)
        polygon(545f, 16, 4, 0f, blue)
        c.drawCircle(mid, mid, 432f, gold)
        c.drawCircle(mid, mid, 408f, blue)
        ring(mid, 505f, 16, (PI / 16).toFloat()) { x, y, _ -> c.drawCircle(x, y, 13f, fill("#1F5FA8")) }
    }

    private fun flowers(c: Canvas, mid: Float) {
        c.drawCircle(mid, mid, 500f, pen("#2E8B57", 9f))
        fun leaf(x: Float, y: Float, a: Float, paint: Paint) {
            c.save(); c.translate(x, y); c.rotate(a * 180 / PI.toFloat())
            c.drawPath(Path().apply { moveTo(0f, 0f); quadTo(40f, -34f, 92f, 0f); quadTo(40f, 34f, 0f, 0f) }, paint)
            c.drawPath(Path().apply { moveTo(0f, 0f); quadTo(40f, -34f, 92f, 0f); quadTo(40f, 34f, 0f, 0f) }, pen("#1B5E3A", 6f))
            c.restore()
        }
        ring(mid, 500f, 24, 0.13f) { x, y, a -> leaf(x, y, a + if ((a * 100).toInt() % 2 == 0) 0.9f else 2.3f, fill("#3FAE6A")) }
        ring(mid, 500f, 8) { x, y, a ->
            ring(0f, 40f, 6, a) { px, py, _ -> c.drawCircle(x + px, y + py, 30f, fill("#E23B5A")); c.drawCircle(x + px, y + py, 30f, pen("#8C1730", 6f)) }
            c.drawCircle(x, y, 26f, fill("#F7C531")); c.drawCircle(x, y, 26f, pen("#8C5A00", 6f))
        }
    }

    private fun heart(c: Canvas, mid: Float) {
        fun shape(k: Float) = Path().apply {
            moveTo(mid, mid + 520 * k)
            cubicTo(mid - 760 * k, mid + 20 * k, mid - 560 * k, mid - 620 * k, mid, mid - 300 * k)
            cubicTo(mid + 560 * k, mid - 620 * k, mid + 760 * k, mid + 20 * k, mid, mid + 520 * k)
            close()
        }
        c.drawPath(shape(1.02f), fill("#E23B5A")); c.drawPath(shape(1.02f), pen("#8C1730", 8f))
        c.drawPath(shape(0.92f), fill("#FFFFFF")); c.drawPath(shape(0.92f), pen("#8C1730", 8f))
    }
}

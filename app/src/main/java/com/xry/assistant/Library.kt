package com.xry.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import com.caverock.androidsvg.SVG
import com.caverock.androidsvg.SVGParseException

/** One of the drawings that ship with the app (OpenMoji, CC BY-SA 4.0). */
class Drawing(val group: Int, val name: String, private val words: List<String>, private val english: String, private val svg: String) {
    private val title = Library.words(name)

    /** How well this matches the searched words; 0 when it does not. */
    fun score(query: List<String>): Int {
        val inName = query.all { it in title }
        return when {
            inName && title.size == query.size -> 100
            inName -> 80 - title.size
            query.size == 1 && words.any { Library.words(it) == query } -> 50 - title.size
            query.all { q -> q in title || words.any { q in Library.words(it) } } -> 30 - title.size
            english.split(' ', '-').containsAll(query) -> 25
            else -> 0
        }
    }

    fun render(size: Int): Bitmap = Library.render(svg, size)
}

object Library {
    val GROUPS = listOf("🦁 حيوانات", "🍎 أكل", "🚗 أماكن ومركبات", "⚽ ألعاب", "💡 أشياء", "😀 وجوه", "🧑 ناس")
    @Volatile private var cache: List<Drawing>? = null

    /** Reads the drawings on first use; call from a background thread. */
    @Synchronized fun all(context: Context): List<Drawing> = cache ?: context.assets.open("drawings.tsv").bufferedReader().useLines { lines ->
        lines.map { line -> line.split('\t').let { Drawing(it[0].toInt(), it[1], it[2].split('|'), it[3], it[4]) } }.toList()
    }.also { cache = it }

    fun search(context: Context, name: String): List<Drawing> {
        val query = words(name)
        if (query.isEmpty()) return emptyList()
        return all(context).map { it to it.score(query) }.filter { it.second > 0 }.sortedByDescending { it.second }.take(40).map { it.first }
    }

    fun words(s: String): List<String> = Request.normalize(s).split(' ', '-', '،').filter { it.isNotEmpty() }
        .map { if (it.startsWith("ال") && it.length > 4) it.substring(2) else it }

    fun render(source: String, size: Int): Bitmap = try {
        val svg = SVG.getFromString(source)
        svg.setDocumentWidth("100%"); svg.setDocumentHeight("100%")
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply { drawColor(Color.WHITE); svg.renderToCanvas(this, RectF(0f, 0f, size.toFloat(), size.toFloat())) }
        }
    } catch (e: SVGParseException) {
        throw UserError("الرسمة وصلت ناقصة. حاول مرة ثانية")
    }
}

package com.xry.assistant

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class Found(val thumb: String, val full: String)

/** Finds pictures of a named thing on Wikimedia Commons. Free, no account. Call from a background thread. */
object ImageSearch {
    fun find(name: String): List<Found> {
        var failure: UserError? = null
        // One failed request must not hide what the others found.
        fun <T> attempt(work: () -> T): T? = try { work() } catch (e: UserError) { failure = e; null }
        val english = (if (name.any { it in '\u0600'..'\u06FF' }) attempt { translate(name) } else null) ?: name
        // Vector drawings trace cleanest, so they come first.
        val found = listOf("$english filetype:drawing", "$english filetype:bitmap").flatMap { q -> attempt { commons(q, 12) }.orEmpty() }
        if (found.isEmpty()) failure?.let { throw it }
        return found.distinctBy { it.full }
    }

    fun load(url: String): Bitmap {
        val bytes = get(url)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw UserError("ما قدرت أفتح هذه الصورة")
    }

    /** The English title of the matching Arabic Wikipedia article: precise for the names of things. */
    private fun translate(name: String): String? {
        val base = "https://ar.wikipedia.org/w/api.php?action=query&format=json&prop=langlinks&lllang=en&redirects=1"
        for (query in listOf("&titles=" + Uri.encode(name), "&generator=search&gsrlimit=1&gsrsearch=" + Uri.encode(name))) {
            for (page in pages(base + query)) {
                val title = page.optJSONArray("langlinks")?.optJSONObject(0)?.optString("*")
                if (!title.isNullOrEmpty()) return title.substringBefore(" (")
            }
        }
        return null
    }

    private fun commons(query: String, limit: Int): List<Found> = pages(
        "https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search&gsrnamespace=6&gsrlimit=$limit" +
            "&prop=imageinfo&iiprop=url%7Cmime&iiurlwidth=960&gsrsearch=" + Uri.encode(query)
    ).sortedBy { it.optInt("index") }.mapNotNull { page ->
        val info = page.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@mapNotNull null
        val full = info.optString("thumburl")
        if (full.isEmpty() || !info.optString("mime").startsWith("image/")) null else Found(full.replace("/960px-", "/250px-"), full)
    }

    private fun pages(url: String): List<JSONObject> {
        val pages = JSONObject(String(get(url))).optJSONObject("query")?.optJSONObject("pages") ?: return emptyList()
        return pages.keys().asSequence().map(pages::getJSONObject).toList()
    }

    private fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "XryDrawing/2.0 (Android)")
        try {
            if (c.responseCode != 200) throw UserError("خدمة الصور ما ردت (${c.responseCode}). حاول بعد شوي")
            return c.inputStream.use { it.readBytes() }
        } catch (e: java.io.IOException) {
            throw UserError("تأكد من الإنترنت وحاول مرة ثانية")
        } finally {
            c.disconnect()
        }
    }
}

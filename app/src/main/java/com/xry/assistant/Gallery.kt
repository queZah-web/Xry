package com.xry.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File

/** How a picture is turned into a drawing. [merge], [vivid] and [outline] are those of [Artist]; [light] (-1..1) brightens or darkens it. */
data class Look(
    val style: Style = Style.SHADED, val detail: Float = 0.6f, val cut: Boolean = false, val face: Boolean = true,
    val merge: Float = 0.5f, val vivid: Float = 1.25f, val outline: Boolean = true, val light: Float = 0f,
)

class Saved(val id: String, val title: String, val look: Look, private val dir: File) {
    fun thumb(): Bitmap? = BitmapFactory.decodeFile(File(dir, "$id.jpg").path)
    fun picture(): Bitmap = BitmapFactory.decodeFile(File(dir, "$id.png").path) ?: throw UserError("هذه الرسمة انحذفت")
}

/** The drawings the user has made, kept privately inside the app. */
class Gallery(context: Context) {
    private val dir = File(context.filesDir, "gallery").apply { mkdirs() }

    fun list(): List<Saved> = dir.listFiles { f -> f.extension == "json" }.orEmpty().sortedByDescending { it.name }.mapNotNull { f ->
        runCatching {
            val o = JSONObject(f.readText())
            Saved(f.nameWithoutExtension, o.getString("title"), Look(Style.valueOf(o.getString("style")), o.getDouble("detail").toFloat(), o.getBoolean("cut"), o.getBoolean("face"),
                o.optDouble("merge", 0.5).toFloat(), o.optDouble("vivid", 1.25).toFloat(), o.optBoolean("outline", true), o.optDouble("light", 0.0).toFloat()), dir)
        }.getOrNull()
    }

    fun save(title: String, look: Look, picture: Bitmap, preview: Bitmap) {
        val id = "%015d".format(System.currentTimeMillis())
        File(dir, "$id.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val k = 320f / maxOf(preview.width, preview.height)
        val small = Bitmap.createScaledBitmap(preview, (preview.width * k).toInt().coerceAtLeast(1), (preview.height * k).toInt().coerceAtLeast(1), true)
        File(dir, "$id.jpg").outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        // Written last, so a half-saved drawing is never listed.
        File(dir, "$id.json").writeText(
            JSONObject().put("title", title).put("style", look.style.name).put("detail", look.detail.toDouble()).put("cut", look.cut).put("face", look.face)
                .put("merge", look.merge.toDouble()).put("vivid", look.vivid.toDouble()).put("outline", look.outline).put("light", look.light.toDouble()).toString()
        )
        // Drawing the same picture again replaces its earlier entry.
        val new = File(dir, "$id.png")
        val same = list().filter { it.id != id && it.title == title }.filter { val f = File(dir, "${it.id}.png"); f.length() == new.length() && f.readBytes().contentEquals(new.readBytes()) }
        (same + list().drop(MOST)).forEach { delete(it.id) }
    }

    fun delete(id: String) = listOf("json", "png", "jpg").forEach { File(dir, "$id.$it").delete() }

    private companion object { const val MOST = 60 }
}

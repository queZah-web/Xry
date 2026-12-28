package com.xry.assistant

import org.json.JSONArray
import org.json.JSONObject

/** A place on the screen to touch. */
class Spot(val x: Float, val y: Float)

/** A brush size button, or a point on a size slider, and the [width] it draws. */
class Size(val spot: Spot, val width: Float)

/** What Xry has learned about one drawing app at one screen size. */
data class Game(
    val palette: List<Swatch> = emptyList(),
    val sizes: List<Size> = emptyList(),
    val brush: Spot? = null,
    val bucket: Spot? = null,
    val undo: Spot? = null,
    /** Where the drawing was last placed: left, top, width. */
    val frame: List<Int>? = null,
) {
    /** The bucket needs the way back to the brush, and undo in case the paint leaks. */
    val canPour get() = bucket != null && brush != null && undo != null

    fun json(): String {
        fun spot(s: Spot?) = s?.let { JSONArray(listOf(it.x.toDouble(), it.y.toDouble())) }
        return JSONObject()
            .put("palette", JSONArray(palette.map { JSONArray(listOf(it.x.toDouble(), it.y.toDouble(), it.rgb)) }))
            .put("sizes", JSONArray(sizes.map { JSONArray(listOf(it.spot.x.toDouble(), it.spot.y.toDouble(), it.width.toDouble())) }))
            .put("brush", spot(brush)).put("bucket", spot(bucket)).put("undo", spot(undo))
            .put("frame", frame?.let(::JSONArray)).toString()
    }

    companion object {
        fun parse(text: String): Game {
            val o = JSONObject(text)
            fun rows(key: String) = o.getJSONArray(key).let { a -> List(a.length()) { a.getJSONArray(it) } }
            fun x(a: JSONArray, i: Int) = a.getDouble(i).toFloat()
            fun spot(key: String) = o.optJSONArray(key)?.let { Spot(x(it, 0), x(it, 1)) }
            return Game(
                rows("palette").map { Swatch(x(it, 0), x(it, 1), it.getInt(2)) },
                rows("sizes").map { Size(Spot(x(it, 0), x(it, 1)), x(it, 2)) },
                spot("brush"), spot("bucket"), spot("undo"),
                o.optJSONArray("frame")?.let { a -> List(a.length()) { a.getInt(it) } },
            )
        }
    }
}

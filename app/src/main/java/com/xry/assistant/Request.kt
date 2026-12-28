package com.xry.assistant

/** Extracts what to draw from speech such as "ارسم لي قطة". */
object Request {
    private val drop = Regex("[\\u064B-\\u0652\\u0670\\u0640]")
    private val edges = Regex("^[\\p{P}\\p{S}]+|[\\p{P}\\p{S}]+$")
    private val filler = "ارسم ارسملي ارسمي ارسمها ارسمه رسم رسمه لي الي صوره شكل اريد اريدك ممكن من فضلك draw a an".split(' ').toSet()
    private val dialect = mapOf("بزونه" to "قطة", "البزونه" to "قطة", "چلب" to "كلب", "جلب" to "كلب", "طياره" to "طائرة", "ورده" to "وردة")

    fun normalize(s: String): String = s.lowercase().replace(drop, "").replace(Regex("[أإآٱ]"), "ا")
        .replace('ى', 'ي').replace('ة', 'ه').replace(edges, "")

    fun subject(speech: String): String {
        val words = speech.trim().split(Regex("\\s+")).map { it.replace(edges, "") }.filter { it.isNotEmpty() }
        return words.dropWhile { normalize(it) in filler }.joinToString(" ") { dialect[normalize(it)] ?: it }
    }
}

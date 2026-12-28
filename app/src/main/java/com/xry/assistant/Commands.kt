package com.xry.assistant

enum class Action {
    OPEN, TYPE, CLEAR, CLICK, SEND, SEARCH,
    SCROLL_DOWN, SCROLL_UP, AUTO_SCROLL, FASTER, SLOWER, STOP,
    BACK, HOME, RECENTS, NOTIFICATIONS, VOLUME_UP, VOLUME_DOWN, SCREENSHOT,
    SUMMARIZE, TRANSLATE, TRANSLATE_IMAGE, READ, ASK, UNKNOWN
}

/** [lang] is an ISO 639-1 target language, or empty to choose automatically. */
data class Step(val action: Action, val arg: String = "", val lang: String = "")

/** Offline command parser. Matching runs on normalized words; arguments keep the original spelling. */
object Commands {
    private val drop = Regex("[\\u064B-\\u0652\\u0670\\u0640]")
    private val edges = Regex("^[\\p{P}\\p{S}]+|[\\p{P}\\p{S}]+$")

    fun normalize(s: String): String = s.lowercase().replace(drop, "")
        .replace(Regex("[أإآٱ]"), "ا").replace('ى', 'ي').replace('ئ', 'ي').replace('ؤ', 'و')
        .replace("ء", "").replace('ة', 'ه').replace('گ', 'ك').replace('ک', 'ك').replace('ی', 'ي').trim()

    private fun words(vararg s: String) = s.flatMap { it.split(' ') }.toSet()

    private val polite = words("ممكن رجاء رجاءا لطفا اريد اريدك يلا هسه الان من فضلك لو سمحت please")
    private val open = words("افتح افتحلي افتحي فتح شغل شغللي open launch")
    private val type = words("اكتب اكتبلي اكتبي كتابه type write")
    private val click = words("اضغط اضغطلي دوس كبس انقر اختار اختر click tap press")
    private val search = words("ابحث ابحثلي دور دورلي search")
    private val summarize = words("لخص لخصلي لخصي تلخيص summarize")
    private val translate = words("ترجم ترجملي ترجمه ترجمي translate")
    private val read = words("اقرا اقرالي اقري read")
    private val scroll = words("سكرول سكرل سكرتل سكروول مرر scroll")
    private val down = words("انزل نزل نزللي")
    private val up = words("اصعد صعد صعدلي ارفع")
    private val stop = words("وقف توقف اوقف قف كافي بس stop")
    private val deictic = words(
        "هذا هذه هاي هذي هاذا هاذي الكلام الكتابه النص الشاشه المكتوب المقال الصفحه الرساله الي لي ما على علي في شاشه this screen text"
    )
    private val image = words("الصوره صوره بالصوره للصوره image picture photo")
    private val languages = mapOf(
        "عربي" to "ar", "انجليزي" to "en", "انكليزي" to "en", "كردي" to "ku", "تركي" to "tr", "فارسي" to "fa",
        "فرنسي" to "fr", "الماني" to "de", "اسباني" to "es", "روسي" to "ru", "ايطالي" to "it",
        "صيني" to "zh", "ياباني" to "ja", "كوري" to "ko", "هندي" to "hi", "arabic" to "ar", "english" to "en",
    )

    /** Accepts forms such as "للانجليزية", "بالعربي" and "الإنكليزي". */
    private fun language(word: String): String? {
        for (prefix in listOf("", "لل", "بال", "ال", "ل", "ب")) {
            if (!word.startsWith(prefix)) continue
            val stem = word.removePrefix(prefix)
            languages[stem]?.let { return it }
            languages[stem.removeSuffix("ه")]?.let { return it }
        }
        return null
    }

    fun parse(input: String): List<Step> {
        val raw = input.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (raw.isEmpty()) return emptyList()
        // "open X then write Y": split only at an explicit "then" that is followed by a known command.
        for (i in 1 until raw.size - 1) {
            if (normalize(raw[i]) in setOf("ثم", "وبعدين", "بعدين", "وبعدها", "then")) {
                val first = one(raw.take(i))
                val rest = parse(raw.drop(i + 1).joinToString(" "))
                if (first.action != Action.UNKNOWN && rest.none { it.action == Action.UNKNOWN }) return listOf(first) + rest
            }
        }
        return listOf(one(raw))
    }

    private fun one(all: List<String>): Step {
        val raw = all.dropWhile { norm(it) in polite }
        if (raw.isEmpty()) return Step(Action.UNKNOWN, all.joinToString(" "))
        val n = raw.map(::norm)
        val verb = n[0]
        val rest = n.drop(1)
        val arg = raw.drop(1).joinToString(" ")
        val set = n.toSet()
        fun has(vararg w: String) = w.any { it in set }
        val slow = n.any { it.startsWith("بطي") || it == "slow" || it == "slowly" || it == "تلقايي" }

        // Free-text verbs come first so their argument is never read as another command.
        when (verb) {
            in type -> return if (arg.isEmpty()) unknown(raw) else Step(Action.TYPE, arg)
            in search -> return Step(Action.SEARCH, dropLeading(raw.drop(1), words("عن علي في لي for")))
            in translate -> return translate(raw.drop(1))
            in summarize -> return Step(Action.SUMMARIZE, dropLeading(raw.drop(1), deictic))
            in click -> return Step(Action.CLICK, dropLeading(raw.drop(1), words("علي زر الزر on")))
            in read -> return Step(Action.READ, dropLeading(raw.drop(1), deictic))
        }
        if (verb in open) {
            if (rest.any { it == "الاشعارات" || it == "اشعارات" }) return Step(Action.NOTIFICATIONS)
            val app = dropLeading(raw.drop(1), words("تطبيق برنامج لي app"))
            return if (app.isEmpty()) unknown(raw) else Step(Action.OPEN, app)
        }
        if (n.size <= 6) {
            if (has("الصوت", "صوت", "volume")) {
                if (has("ارفع", "علي", "زيد", "صعد", "up")) return Step(Action.VOLUME_UP)
                if (has("نزل", "نصي", "اخفض", "خفض", "قلل", "down")) return Step(Action.VOLUME_DOWN)
            }
            if (verb in stop) return Step(Action.STOP)
            if (n.any { it in scroll } || verb in down || verb in up) return when {
                slow -> Step(Action.AUTO_SCROLL)
                verb in up || has("فوق", "لفوق", "للاعلي", "اعلي", "up") -> Step(Action.SCROLL_UP)
                else -> Step(Action.SCROLL_DOWN)
            }
            if (has("اسرع", "سرع", "faster")) return Step(Action.FASTER)
            if (has("ابطا", "بطي", "slower")) return Step(Action.SLOWER)
            if (verb in words("ارسل ارسلها ارسله دز دزها دزه ارسال send") && n.size <= 2) return Step(Action.SEND)
            if (verb in words("ارجع رجوع رجع back")) return Step(Action.BACK)
            if (has("الرييسيه", "home")) return Step(Action.HOME)
            if (has("الاشعارات", "notifications")) return Step(Action.NOTIFICATIONS)
            if (has("الاخيره", "المفتوحه", "recents")) return Step(Action.RECENTS)
            if (has("سكرين", "سكرينشوت", "لقطه", "screenshot")) return Step(Action.SCREENSHOT)
            if (verb in words("امسح احذف مسح clear") && (n.size == 1 || rest.any { it in deictic })) return Step(Action.CLEAR)
        }
        return unknown(raw)
    }

    private fun translate(raw: List<String>): Step {
        var lang = ""
        var words = raw
        fun strip(word: String): Boolean {
            val n = norm(word)
            language(n)?.let { lang = it; return true }
            return n in deictic
        }
        var isImage = false
        words = words.dropWhile { w -> (norm(w) in image).also { if (it) isImage = true } || strip(w) }
        // Trailing target: "... إلى الإنجليزية" / "... للعربي". A bare trailing word is kept: it may be content.
        if (words.size >= 2) {
            val last = norm(words.last())
            val code = language(last)
            val linked = norm(words[words.size - 2]) == "الي"
            if (code != null && (linked || last.startsWith("ل") || last.startsWith("بال"))) {
                lang = code
                words = words.dropLast(if (linked) 2 else 1)
            }
        }
        return if (isImage) Step(Action.TRANSLATE_IMAGE, "", lang) else Step(Action.TRANSLATE, words.joinToString(" "), lang)
    }

    private fun norm(w: String) = normalize(w).replace(edges, "")
    private fun unknown(raw: List<String>) = Step(Action.UNKNOWN, raw.joinToString(" "))
    private fun dropLeading(raw: List<String>, set: Set<String>) = raw.dropWhile { norm(it) in set }.joinToString(" ")
}

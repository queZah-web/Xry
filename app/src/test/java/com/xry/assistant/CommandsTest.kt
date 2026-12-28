package com.xry.assistant

import com.xry.assistant.Action.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandsTest {
    private fun check(text: String, vararg steps: Step) = assertEquals(text, steps.toList(), Commands.parse(text))

    @Test fun opensApps() {
        check("افتح واتساب", Step(OPEN, "واتساب"))
        check("ممكن افتح تطبيق يوتيوب", Step(OPEN, "يوتيوب"))
        check("افتح الإشعارات", Step(NOTIFICATIONS))
    }

    @Test fun typingKeepsOriginalText() {
        check("اكتب مرحباً، كيف الحال؟", Step(TYPE, "مرحباً، كيف الحال؟"))
        check("اكتب ترجم هذا الكلام", Step(TYPE, "ترجم هذا الكلام"))
        check("اكتب انتظرني ثم نروح", Step(TYPE, "انتظرني ثم نروح"))
    }

    @Test fun chainsCommands() =
        check("افتح واتساب وبعدين اكتب مرحبا ثم ارسل", Step(OPEN, "واتساب"), Step(TYPE, "مرحبا"), Step(SEND))

    @Test fun scrolls() {
        check("سوي سكرتل بطيئ.", Step(AUTO_SCROLL))
        check("سوي سكرول بطيء", Step(AUTO_SCROLL))
        check("انزل", Step(SCROLL_DOWN))
        check("سكرول لفوق", Step(SCROLL_UP))
        check("اسرع", Step(FASTER))
        check("أبطأ", Step(SLOWER))
        check("وقف", Step(STOP))
    }

    @Test fun summarizes() {
        check("لخص هذه الكتابة", Step(SUMMARIZE))
        check("لخص", Step(SUMMARIZE))
    }

    @Test fun translates() {
        check("ترجم هذا الكلام..", Step(TRANSLATE))
        check("ترجم هذه الصورة...", Step(TRANSLATE_IMAGE))
        check("ترجم الصورة للعربي", Step(TRANSLATE_IMAGE, "", "ar"))
        check("ترجم هذا الكلام إلى الإنجليزية", Step(TRANSLATE, "", "en"))
        check("ترجم صباح الخير للتركي", Step(TRANSLATE, "صباح الخير", "tr"))
        check("ترجم للإنكليزي أنا جائع", Step(TRANSLATE, "أنا جائع", "en"))
    }

    @Test fun systemCommands() {
        check("ارفع الصوت", Step(VOLUME_UP))
        check("نزل الصوت", Step(VOLUME_DOWN))
        check("ارجع", Step(BACK))
        check("الشاشة الرئيسية", Step(HOME))
        check("اضغط على زر موافق", Step(CLICK, "موافق"))
        check("ارسل", Step(SEND))
        check("ابحث عن اخبار العراق", Step(SEARCH, "اخبار العراق"))
    }

    @Test fun unknownIsReported() = check("شنو عاصمة فرنسا", Step(UNKNOWN, "شنو عاصمة فرنسا"))

    @Test fun summaryIsShorter() {
        val text = (1..12).joinToString(" ") { "الجملة رقم $it تتحدث عن موضوع القراءة وفوائد القراءة اليومية." }
        val out = Summarizer.summarize(text)
        assertEquals(4, out.lines().size)
        assertTrue(out.length < text.length)
    }
}

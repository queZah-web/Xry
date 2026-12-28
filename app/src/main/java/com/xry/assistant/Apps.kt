package com.xry.assistant

import android.content.Context
import android.content.Intent

/** Finds an installed app from its spoken name. */
object Apps {
    private val aliases = mapOf(
        "واتساب" to "com.whatsapp", "واتس اب" to "com.whatsapp", "واتس" to "com.whatsapp",
        "يوتيوب" to "com.google.android.youtube", "انستغرام" to "com.instagram.android",
        "انستقرام" to "com.instagram.android", "انستكرام" to "com.instagram.android", "انستا" to "com.instagram.android",
        "فيسبوك" to "com.facebook.katana", "فيس بوك" to "com.facebook.katana", "فيس" to "com.facebook.katana",
        "ماسنجر" to "com.facebook.orca", "مسنجر" to "com.facebook.orca",
        "تيليجرام" to "org.telegram.messenger", "تلغرام" to "org.telegram.messenger", "تليكرام" to "org.telegram.messenger",
        "تيليكرام" to "org.telegram.messenger", "تيك توك" to "com.zhiliaoapp.musically", "تيكتوك" to "com.zhiliaoapp.musically",
        "سناب" to "com.snapchat.android", "سناب شات" to "com.snapchat.android", "تويتر" to "com.twitter.android",
        "كروم" to "com.android.chrome", "جوجل" to "com.google.android.googlequicksearchbox",
        "كوكل" to "com.google.android.googlequicksearchbox", "خرائط" to "com.google.android.apps.maps",
        "جيميل" to "com.google.android.gm", "متجر" to "com.android.vending", "بلاي ستور" to "com.android.vending",
        "اعدادات" to "com.android.settings",
    )
    private val byAction = mapOf(
        "كاميرا" to "android.media.action.STILL_IMAGE_CAMERA",
        "هاتف" to Intent.ACTION_DIAL, "اتصال" to Intent.ACTION_DIAL,
    )

    private fun key(s: String) = Commands.normalize(s).split(' ').joinToString(" ") { it.removePrefix("ال") }

    fun find(context: Context, spoken: String): Intent? {
        val name = key(spoken)
        if (name.isEmpty()) return null
        val pm = context.packageManager
        aliases.entries.firstOrNull { key(it.key) == name }?.let { e -> pm.getLaunchIntentForPackage(e.value)?.let { return it } }
        byAction[name]?.let { return Intent(it) }
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { key(it.loadLabel(pm).toString()) to it.activityInfo.packageName }
        val hit = apps.firstOrNull { it.first == name }
            ?: apps.filter { it.first.startsWith(name) }.minByOrNull { it.first.length }
            ?: apps.filter { name.length >= 3 && it.first.contains(name) }.minByOrNull { it.first.length }
        return hit?.let { pm.getLaunchIntentForPackage(it.second) }
    }
}

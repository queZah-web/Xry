package com.xry.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/** Setup, settings, and a place to try commands. */
class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var listener: Listener
    private lateinit var status: TextView
    private lateinit var micRow: TextView
    private lateinit var serviceRow: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        listener = Listener(this, { text, final -> status.text = text; if (final) run(text) }, { status.text = it })
        setContentView(build())
        if (state == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }

    override fun onResume() {
        super.onResume()
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        micRow.text = if (mic) "✅ المايكروفون مفعّل" else "١. اضغط هنا للسماح بالمايكروفون"
        serviceRow.text = if (XryService.instance != null) "✅ التحكم بالهاتف مفعّل" else "٢. اضغط هنا وفعّل Xry من «إمكانية الوصول»"
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) = onResume()
    override fun onPause() { listener.cancel(); super.onPause() }
    override fun onDestroy() { listener.destroy(); worker.shutdownNow(); super.onDestroy() }

    private fun run(command: String) {
        val service = XryService.instance
        if (service == null) status.text = "فعّل التحكم بالهاتف أول (الخطوة ٢)" else service.run(command)
    }

    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION")
        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(::translateImage)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (result == RESULT_OK) data?.data?.let(::translateImage)
    }

    private fun translateImage(uri: Uri) {
        status.text = "أترجم الصورة…"
        worker.execute {
            val (title, text) = try {
                "ترجمة الصورة" to Brain(this).translateImage(load(uri), "")
            } catch (e: UserError) {
                "تنبيه" to e.message!!
            } catch (e: InterruptedException) {
                return@execute
            } catch (e: Exception) {
                "تنبيه" to "ما قدرت أترجم الصورة: ${e.message}"
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                status.text = READY
                AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("إغلاق", null)
                    .setNeutralButton("نسخ") { _, _ ->
                        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Xry", text))
                    }.show()
            }
        }
    }

    private fun load(uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT < 28) {
            @Suppress("DEPRECATION")
            return MediaStore.Images.Media.getBitmap(contentResolver, uri)
        }
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / 2000))
        }
    }

    private fun settings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        fun input(label: String, value: String, secret: Boolean) = EditText(this).apply {
            setText(value); textDirection = View.TEXT_DIRECTION_LTR; isSingleLine = true; hint = label
            inputType = InputType.TYPE_CLASS_TEXT or
                if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            box.addView(TextView(context).apply { text = label })
            box.addView(this)
        }
        val key = input("مفتاح Claude API (اتركه فارغًا للوضع المجاني)", prefs.apiKey, true)
        val model = input("الموديل", prefs.model, false)
        box.addView(TextView(this).apply { text = "المفتاح يُحفظ مشفّرًا داخل هاتفك. استخدامه يُحسب على حسابك في platform.claude.com" })
        AlertDialog.Builder(this).setTitle("الإعدادات").setView(box).setNegativeButton("إلغاء", null)
            .setPositiveButton("حفظ") { _, _ ->
                prefs.apiKey = key.text.toString()
                prefs.model = model.text.toString()
                status.text = if (prefs.apiKey.isEmpty()) "الوضع المجاني" else "تم حفظ المفتاح ✓"
            }.show()
    }

    // ---- Layout ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun build(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        fun space(view: View, height: Int = -2) =
            box.addView(view, LinearLayout.LayoutParams(-1, height).apply { topMargin = dp(12) })
        fun card(label: String, action: () -> Unit) = TextView(this).apply {
            text = label; textSize = 16f; setTextColor(Color.WHITE); setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply { setColor(Color.parseColor("#1C2233")); cornerRadius = dp(16).toFloat() }
            setOnClickListener { action() }
            space(this)
        }

        box.addView(TextView(this).apply { text = "Xry"; textSize = 32f; gravity = Gravity.CENTER; setTextColor(Color.WHITE) })
        box.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_mic); contentDescription = "تكلم"
                setOnClickListener { if (listener.active) { listener.cancel(); status.text = READY } else { status.text = "أسمعك…"; listener.start() } }
            }, LinearLayout.LayoutParams(dp(120), dp(120)).apply { topMargin = dp(20) }
        )
        status = TextView(this).apply { text = READY; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE) }
        space(status)
        space(EditText(this).apply {
            hint = "أو اكتب الأمر هنا"; isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { v, _, event ->
                // A hardware Enter key reports both press and release; act once.
                if (event == null || event.action == KeyEvent.ACTION_DOWN) {
                    val command = v.text.toString().trim()
                    v.text = ""
                    if (command.isNotEmpty()) run(command)
                }
                true
            }
        })
        micRow = card("") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) }
        serviceRow = card("") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        card("🖼 ترجم صورة من المعرض") {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 2)
        }
        card("⚙️ الإعدادات ومفتاح API") { settings() }
        space(TextView(this).apply { text = EXAMPLES; textSize = 15f; setTextColor(Color.parseColor("#A9B1C6")); setLineSpacing(0f, 1.3f) })

        return ScrollView(this).apply {
            isFillViewport = true
            addView(box)
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    v.setPadding(i.left, i.top, i.right, i.bottom)
                }
                insets
            }
        }
    }

    private companion object {
        const val READY = "المس المايك وتكلم"
        const val EXAMPLES = """أمثلة:
• افتح يوتيوب
• افتح واتساب
• اكتب مرحبا شلونك
• ارسل
• لخص هذه الكتابة
• ترجم هذا الكلام
• ترجم هذه الصورة
• ترجم صباح الخير للتركي
• سوي سكرول بطيء ← أسرع ← أبطأ ← وقف
• اضغط على موافق
• ابحث عن أخبار اليوم
• ارفع الصوت، ارجع، الشاشة الرئيسية
• افتح واتساب وبعدين اكتب مرحبا"""
    }
}

package com.xry.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.concurrent.Executors

/** The studio: choose a picture, tune how it is drawn, and see the result before drawing it. */
class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val loader = Executors.newFixedThreadPool(4)
    private lateinit var prefs: Prefs
    private lateinit var listener: Listener
    private lateinit var status: TextView
    private lateinit var preview: ImageView
    private lateinit var results: LinearLayout
    private lateinit var input: EditText
    private lateinit var serviceRow: TextView
    private lateinit var styleChips: List<TextView>
    private lateinit var speedChips: List<TextView>

    private var image: Pixels? = null
    private var job: Job? = null
    private var style = Style.SHADED
    private var speed = Speed.BALANCED
    private var detail = 0.6f
    private var pen = 6f
    private var previewId = 0
    private var searchId = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        listener = Listener(this, { text, final -> status.text = text; if (final) search(Request.subject(text)) }, { status.text = it })
        setContentView(build())
        if (state == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }

    override fun onResume() {
        super.onResume()
        serviceRow.text = if (XryService.instance != null) "✅ الرسم مفعّل" else "⚠️ اضغط هنا وفعّل Xry من «إمكانية الوصول» حتى يقدر يرسم"
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, granted: IntArray) {
        if (granted.firstOrNull() == PackageManager.PERMISSION_GRANTED) listen()
    }

    override fun onPause() { listener.cancel(); super.onPause() }
    override fun onDestroy() { listener.destroy(); worker.shutdownNow(); loader.shutdownNow(); super.onDestroy() }

    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION")
        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uri -> open { load(uri) } }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (result == RESULT_OK) data?.data?.let { uri -> open { load(uri) } }
    }

    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        if (listener.active) { listener.cancel(); status.text = READY } else { status.text = "🎤 قل شنو أرسم…"; listener.start() }
    }

    // ---- Getting a picture ----

    private fun background(work: () -> Unit) = worker.execute {
        try {
            work()
        } catch (e: InterruptedException) {
            // The screen was closed.
        } catch (e: Exception) {
            if (e !is UserError) Log.e("Xry", "Studio task failed", e)
            runOnUiThread { status.text = if (e is UserError) e.message else "صار خطأ: ${e.message}" }
        }
    }

    private fun open(get: () -> Bitmap) {
        status.text = "أفتح الصورة…"
        background { get().let(::pixels).let { p -> runOnUiThread { image = p; refresh() } } }
    }

    private fun search(name: String) {
        if (name.isEmpty()) { status.text = "قل أو اكتب اسم شيء، مثل: أسد"; return }
        input.setText(name)
        status.text = "أدور صور «$name»…"
        results.removeAllViews()
        // Works even when the built-in search fails: pictures shared from the browser open here.
        results.addView(TextView(this).apply {
            text = "🌐 صور Google\nشارك الصورة إلى Xry"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); background = card("#1C2233")
            setOnClickListener {
                val url = "https://www.google.com/search?udm=2&q=" + Uri.encode("$name رسم")
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: android.content.ActivityNotFoundException) { status.text = "ما لقيت متصفح" }
            }
        }, LinearLayout.LayoutParams(dp(120), dp(96)).apply { marginEnd = dp(8) })
        val id = ++searchId
        background {
            val found = ImageSearch.find(name)
            runOnUiThread {
                if (id != searchId) return@runOnUiThread
                status.text = if (found.isEmpty()) "ما لقيت صور لـ «$name». جرّب اسمًا ثانيًا" else "اختر صورة"
                found.forEach(::addResult)
            }
        }
    }

    private fun addResult(found: Found) {
        val view = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = card("#FFFFFF"); clipToOutline = true
            setOnClickListener { open { ImageSearch.load(found.full) } }
        }
        results.addView(view, LinearLayout.LayoutParams(dp(96), dp(96)).apply { marginEnd = dp(8) })
        loader.execute {
            val thumb = try { ImageSearch.load(found.thumb) } catch (e: UserError) { null }
            runOnUiThread { if (thumb != null) view.setImageBitmap(thumb) else results.removeView(view) }
        }
    }

    private fun design() {
        val name = Request.subject(input.text.toString())
        if (name.isEmpty()) { status.text = "اكتب أول شنو تريد أرسم"; return }
        if (prefs.apiKey.isEmpty()) { status.text = "التصميم بالذكاء يحتاج مفتاح API"; return settings() }
        status.text = "✨ الذكاء يصمم «$name»… ممكن ياخذ دقيقة"
        background { Designer(this).design(name).let(::pixels).let { p -> runOnUiThread { image = p; refresh() } } }
    }

    private fun load(uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT < 28) {
            @Suppress("DEPRECATION")
            return MediaStore.Images.Media.getBitmap(contentResolver, uri)
        }
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / WORK_SIZE))
        }
    }

    /** Scales to the working size over white, so transparent pictures keep a clean background. */
    private fun pixels(source: Bitmap): Pixels {
        val k = WORK_SIZE.toFloat() / maxOf(source.width, source.height)
        val w = (source.width * k).toInt().coerceAtLeast(16); val h = (source.height * k).toInt().coerceAtLeast(16)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(source, null, android.graphics.Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG)) }
        val data = IntArray(w * h).also { out.getPixels(it, 0, w, 0, 0, w, h) }
        for (i in data.indices) data[i] = data[i] and 0xFFFFFF
        return Pixels(w, h, data)
    }

    // ---- Preview ----

    private fun refresh() {
        val source = image ?: return
        val id = ++previewId
        val st = style; val sp = speed; val d = detail; val size = pen
        job = null
        val scale = resources.displayMetrics.widthPixels * 0.8f / source.w
        val brush = (size / scale).coerceAtLeast(0.8f)
        status.text = "أحضّر المعاينة…"
        background {
            if (id != previewId) return@background
            val strokes = Artist(source, d, brush).draw(st, Artist.PREVIEW_PALETTE)
            if (id != previewId) return@background
            val bitmap = render(source.w, source.h, strokes, brush)
            val time = Plan(strokes.map { s -> Stroke(FloatArray(s.points.size) { s.points[it] * scale }, s.color) }, sp, 16).millis
            runOnUiThread {
                if (id != previewId) return@runOnUiThread
                job = Job(source, bitmap, strokes, brush, st, d, size, sp)
                preview.setImageBitmap(bitmap)
                status.text = "${strokes.size} خط  •  الوقت تقريبًا ${XryService.clock(time)}" +
                    if (st == Style.COLOR) "\nالألوان هنا تقريبية، والنهائية حسب ألوان لعبتك" else ""
            }
        }
    }

    private fun render(w: Int, h: Int, strokes: List<Stroke>, brush: Float): Bitmap {
        val k = 1.5f
        val out = Bitmap.createBitmap((w * k).toInt(), (h * k).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out).apply { drawColor(Color.WHITE); scale(k, k) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = brush; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        val path = Path()
        for (s in strokes) {
            path.rewind()
            path.moveTo(s.points[0], s.points[1])
            for (i in 2 until s.points.size step 2) path.lineTo(s.points[i], s.points[i + 1])
            paint.color = if (s.color < 0) Color.BLACK else Artist.PREVIEW_PALETTE[s.color] or (0xFF shl 24)
            canvas.drawPath(path, paint)
        }
        return out
    }

    private fun begin() {
        val ready = job; val service = XryService.instance
        when {
            image == null -> status.text = "اختر صورة أول"
            ready == null -> status.text = "انتظر المعاينة تخلص"
            service == null -> status.text = "فعّل Xry من «إمكانية الوصول» أول"
            else -> {
                moveTaskToBack(true)
                // Lets the drawing app come back to the front first.
                preview.postDelayed({ service.place(ready) }, 600)
            }
        }
    }

    private fun settings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        fun field(label: String, value: String, secret: Boolean) = EditText(this).apply {
            setText(value); textDirection = View.TEXT_DIRECTION_LTR; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or
                if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            box.addView(TextView(context).apply { text = label })
            box.addView(this)
        }
        val key = field("مفتاح Claude API (اختياري، لزر «صمّم بالذكاء» فقط)", prefs.apiKey, true)
        val model = field("الموديل", prefs.model, false)
        box.addView(TextView(this).apply { text = "المفتاح يُحفظ مشفّرًا داخل هاتفك. استخدامه يُحسب على حسابك في platform.claude.com" })
        AlertDialog.Builder(this).setTitle("الإعدادات").setView(box).setNegativeButton("إلغاء", null)
            .setPositiveButton("حفظ") { _, _ ->
                prefs.apiKey = key.text.toString()
                prefs.model = model.text.toString()
                status.text = if (prefs.apiKey.isEmpty()) "بدون مفتاح: كل شيء مجاني ما عدا التصميم بالذكاء" else "تم حفظ المفتاح ✓"
            }.show()
    }

    // ---- Layout ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun card(color: String) = GradientDrawable().apply { setColor(Color.parseColor(color)); cornerRadius = dp(16).toFloat() }

    private fun build(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        fun add(view: View, height: Int = -2, top: Int = 12) =
            box.addView(view, LinearLayout.LayoutParams(-1, height).apply { topMargin = dp(top) })
        fun button(label: String, color: String = "#1C2233", action: () -> Unit) = TextView(this).apply {
            text = label; textSize = 15f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(6), dp(14), dp(6), dp(14))
            background = card(color); setOnClickListener { action() }
        }
        fun row(vararg views: View) = add(LinearLayout(this).apply {
            views.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(8) }) }
        })
        fun title(text: String) = add(TextView(this).apply { this.text = text; textSize = 14f; setTextColor(Color.parseColor("#A9B1C6")) }, top = 16)
        fun slider(label: String, max: Int, start: Int, show: (Int) -> String, change: (Int) -> Unit) {
            val head = TextView(this).apply { text = "$label: ${show(start)}"; textSize = 14f; setTextColor(Color.parseColor("#A9B1C6")) }
            add(head, top = 16)
            add(SeekBar(this).apply {
                this.max = max; progress = start
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, value: Int, user: Boolean) { head.text = "$label: ${show(value)}"; change(value) }
                    override fun onStartTrackingTouch(s: SeekBar) {}
                    override fun onStopTrackingTouch(s: SeekBar) = refresh()
                })
            }, top = 4)
        }

        preview = ImageView(this).apply { background = card("#FFFFFF"); clipToOutline = true; contentDescription = "معاينة الرسمة" }
        add(preview, dp(300), 0)
        status = TextView(this).apply { text = READY; textSize = 15f; gravity = Gravity.CENTER; setTextColor(Color.WHITE) }
        add(status, top = 8)
        results = LinearLayout(this)
        add(HorizontalScrollView(this).apply { addView(results); isHorizontalScrollBarEnabled = false }, top = 8)
        input = EditText(this).apply {
            hint = "اكتب شنو أرسم: أسد، وردة، سيارة…"; isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { v, _, event ->
                // A hardware Enter key reports both press and release; act once.
                if (event == null || event.action == KeyEvent.ACTION_DOWN) search(Request.subject(v.text.toString()))
                true
            }
        }
        add(input, top = 4)
        row(
            button("🔍 ابحث") { search(Request.subject(input.text.toString())) },
            button("🎤 تكلم") { listen() },
            button("🖼 صورة") {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 2)
            },
            button("✨ صمّم") { design() },
        )
        title("أسلوب الرسم")
        styleChips = listOf("✏️ خطوط", "🖋 تظليل واقعي", "🎨 ألوان").mapIndexed { i, t -> button(t) { style = Style.entries[i]; mark(); refresh() } }
        row(*styleChips.toTypedArray())
        slider("التفاصيل", 100, 60, { "$it%" }) { detail = it / 100f }
        slider("سماكة القلم (خلّها مثل قلم اللعبة)", 28, 4, { "${it + 2}" }) { pen = it + 2f }
        title("السرعة")
        speedChips = Speed.entries.map { s -> button(s.label) { speed = s; mark(); refresh() } }
        row(*speedChips.toTypedArray())
        mark()
        add(button("ابدأ الرسم", "#5468FF") { begin() }.apply { textSize = 18f }, top = 20)
        serviceRow = button("") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        add(serviceRow)
        add(button("⚙️ الإعدادات ومفتاح API") { settings() })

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

    private fun mark() {
        fun set(chips: List<TextView>, chosen: Int) = chips.forEachIndexed { i, c -> c.background = card(if (i == chosen) "#5468FF" else "#1C2233") }
        set(styleChips, style.ordinal); set(speedChips, speed.ordinal)
    }

    private companion object {
        const val READY = "اختر صورة، أو قل شنو أرسم"
        const val WORK_SIZE = 720
    }
}

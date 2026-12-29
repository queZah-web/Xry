package com.xry.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.math.pow
import kotlin.math.roundToInt

/** The studio, in three steps: choose a picture, tune the drawing, then draw it in another app. */
class MainActivity : Activity() {
    /** A tile in the grid. [thumb] runs in the background; [key] identifies it in the cache. */
    private class Tile(val key: String, val label: String, val thumb: () -> Bitmap?, val hold: (() -> Unit)? = null, val open: () -> Unit)

    private val worker = Executors.newSingleThreadExecutor()
    private val loader = Executors.newFixedThreadPool(4)
    private val searcher = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var gallery: Gallery
    private lateinit var listener: Listener
    private lateinit var steps: List<TextView>
    private lateinit var pages: List<View>
    private var page = 0

    // Step 1
    private lateinit var input: EditText
    private lateinit var hint: TextView
    private val tiles = Tiles()
    /** Whether the grid shows the user's own drawings rather than search results. */
    private var own = true
    private var searchId = 0

    // Step 2
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var styleChips: List<TextView>
    private lateinit var showDetail: (Int) -> Unit
    private lateinit var showMerge: (Int) -> Unit
    private lateinit var showVivid: (Int) -> Unit
    private lateinit var showLight: (Int) -> Unit
    private lateinit var colorBox: View
    private lateinit var outlineChip: TextView
    private lateinit var cutChip: TextView
    private lateinit var faceChip: TextView
    private var title = ""
    /** The chosen picture before and after cropping and turning. */
    private var original: Bitmap? = null
    private var picture: Bitmap? = null
    private var look = Look()
    private var speed = Speed.BALANCED
    /** The brush width in screen pixels, or 0 to measure it while drawing. */
    private var pen = 0f
    private var previewId = 0
    private var job: Job? = null
    /** What the phone found in [picture]; null until asked for. */
    private var faces: FloatArray? = null
    private var facesOf: Bitmap? = null
    private var subject: FloatArray? = null
    private var subjectOf: Bitmap? = null

    // Step 3
    private lateinit var summary: TextView
    private lateinit var serviceRow: TextView
    private lateinit var speedChips: List<TextView>
    private lateinit var penChips: List<TextView>
    private lateinit var penBar: View

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        gallery = Gallery(this)
        listener = Listener(this, { text, final -> hint.text = text; if (final) search(Request.subject(text)) }, { hint.text = it })
        setContentView(build())
        step(0)
        browse()
        if (state == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }
    override fun onResume() { super.onResume(); visible = true; markDrawing(); XryService.instance?.inStudio(true) }
    override fun onPause() { visible = false; listener.cancel(); XryService.instance?.inStudio(false); super.onPause() }
    override fun onDestroy() { listener.destroy(); worker.shutdownNow(); loader.shutdownNow(); searcher.shutdownNow(); super.onDestroy() }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, granted: IntArray) {
        if (granted.firstOrNull() == PackageManager.PERMISSION_GRANTED) listen()
    }

    /** Back returns to the previous step. Android 13 and later use [backCallback] instead. */
    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (page > 0) step(page - 1) else super.onBackPressed()
    }

    private val backCallback by lazy { if (Build.VERSION.SDK_INT >= 33) android.window.OnBackInvokedCallback { step(page - 1) } else null }

    /** Only registered past the first step, so that back leaves the app from there. */
    private fun watchBack(on: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback!!)
        if (on) onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback!!)
    }

    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION")
        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uri -> open("صورة") { load(uri) } }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (result == RESULT_OK) data?.data?.let { uri -> open("صورة") { load(uri) } }
    }

    private fun background(say: TextView, work: () -> Unit) = worker.execute {
        try {
            work()
        } catch (e: InterruptedException) {
            // The screen was closed.
        } catch (e: Exception) {
            if (e !is UserError) Log.e("Xry", "Studio task failed", e)
            runOnUiThread { say.text = if (e is UserError) e.message else "صار خطأ: ${e.message}" }
        }
    }

    // ---- Step 1: choosing ----

    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        if (listener.active) { listener.cancel(); hint.text = "" } else { hint.text = "🎤 قل شنو أرسم…"; listener.start() }
    }

    /** Lists the user's own drawings. */
    private fun browse() {
        own = true
        searchId++
        val saved = gallery.list()
        hint.text = if (saved.isEmpty()) "اختر صورة من هاتفك، أو ابحث بالاسم. رسماتك تنحفظ هنا" else "⭐ رسماتي"
        tiles.set(saved.map { s ->
            Tile("g${s.id}", s.title, s::thumb, hold = {
                AlertDialog.Builder(this).setMessage("تحذف هذه الرسمة؟").setNegativeButton("لا", null)
                    .setPositiveButton("احذف") { _, _ -> gallery.delete(s.id); if (own) browse() }.show()
            }) { open(s.title, s.look, s::picture) }
        })
    }

    private fun search(name: String) {
        if (name.isEmpty()) { hint.text = "قل أو اكتب اسم شيء، مثل: أسد"; return }
        input.setText(name)
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        val id = ++searchId
        own = false
        hint.text = "أدور «$name»…"
        val google = Tile("google", "صور Google", { null }) {
            val url = "https://www.google.com/search?udm=2&q=" + Uri.encode("$name رسم")
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: ActivityNotFoundException) { hint.text = "ما لقيت متصفح" }
        }
        tiles.set(listOf(google))
        searcher.execute {
            var failure: String? = null
            val online = try { ImageSearch.find(name) } catch (e: UserError) { failure = e.message; emptyList() }
                .map { f -> Tile(f.thumb, "", { ImageSearch.load(f.thumb) }) { open(name) { ImageSearch.load(f.full) } } }
            runOnUiThread {
                if (id != searchId) return@runOnUiThread
                tiles.set(online + google)
                hint.text = when {
                    online.isEmpty() -> (failure ?: "ما لقيت «$name»") + ". جرّب صور Google: شارك الصورة إلى Xry"
                    else -> "اختر وحدة. وإذا تفتح صور Google، شارك الصورة إلى Xry"
                }
            }
        }
    }

    private fun design() {
        val name = Request.subject(input.text.toString())
        if (name.isEmpty()) { hint.text = "اكتب أول شنو تريد أصمم، مثل: قطة تركب دراجة"; return }
        if (prefs.apiKey.isEmpty()) { hint.text = "التصميم بالذكاء يحتاج مفتاح API"; return settings() }
        hint.text = "✨ الذكاء يصمم «$name»… ممكن ياخذ دقيقة"
        background(hint) { val b = trim(Designer(this).design(name)); runOnUiThread { hint.text = ""; accept(name, Look(Style.COLOR, 0.7f), b) } }
    }

    private fun lettering() {
        val box = column()
        val text = EditText(this).apply { hint = "اكتب اسمك أو أي كلمة"; setText(input.text) }
        box.addView(text)
        val shown = ImageView(this).apply { adjustViewBounds = true; contentDescription = "معاينة الخط" }
        var font = 0; var ornament = 0
        fun draw() { val t = text.text.toString().trim(); shown.setImageBitmap(Lettering.write(this, t.ifEmpty { "إكس راي" }, font, ornament)) }
        lateinit var fonts: List<TextView>; lateinit var ornaments: List<TextView>
        fonts = Lettering.FONTS.mapIndexed { i, f -> chip(f.first) { font = i; mark(fonts, i); draw() } }
        ornaments = Lettering.ORNAMENTS.mapIndexed { i, n -> chip(n) { ornament = i; mark(ornaments, i); draw() } }
        mark(fonts, font); mark(ornaments, ornament)
        box.addView(strip(fonts)); box.addView(strip(ornaments))
        box.addView(shown, LinearLayout.LayoutParams(-1, dp(280)).apply { topMargin = dp(12) })
        text.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = draw()
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        draw()
        AlertDialog.Builder(this).setTitle("خط وزخرفة").setView(ScrollView(this).apply { addView(box) }).setNegativeButton("إلغاء", null)
            .setPositiveButton("استخدمها") { _, _ ->
                val t = text.text.toString().trim()
                if (t.isEmpty()) hint.text = "ما كتبت شي" else accept(t, Look(Style.MANGA, 0.8f), trim(Lettering.write(this, t, font, ornament)))
            }.show()
    }

    private fun open(name: String, wanted: Look = look, get: () -> Bitmap) {
        hint.text = "أفتح الصورة…"
        background(hint) { val b = get(); runOnUiThread { hint.text = ""; accept(name, wanted, b) } }
    }

    private fun accept(name: String, wanted: Look, b: Bitmap) {
        title = name; original = b; look = wanted
        showDetail((look.detail * 100).roundToInt()); showMerge((look.merge * 100).roundToInt())
        showVivid(((look.vivid - 1) * 200).roundToInt()); showLight((look.light * 50).roundToInt() + 50)
        change(b)
        step(1)
    }

    private fun load(uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT < 28) {
            @Suppress("DEPRECATION")
            return MediaStore.Images.Media.getBitmap(contentResolver, uri)
        }
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / 1200))
        }
    }

    /** Cuts away empty white margins, so the drawing fills its frame. */
    private fun trim(b: Bitmap): Bitmap {
        val data = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        val r = Rect(b.width, b.height, 0, 0)
        for (i in data.indices) if (Screen.gap(data[i], Color.WHITE) > 12) {
            val x = i % b.width; val y = i / b.width
            if (x < r.left) r.left = x; if (x > r.right) r.right = x; if (y < r.top) r.top = y; if (y > r.bottom) r.bottom = y
        }
        if (r.width() < 16 || r.height() < 16) return b
        r.inset(-b.width / 50, -b.width / 50); r.intersect(0, 0, b.width, b.height)
        return Bitmap.createBitmap(b, r.left, r.top, r.width(), r.height())
    }

    // ---- Step 2: tuning ----

    private fun change(b: Bitmap) { picture = b; preview.show(b); refresh() }

    private fun crop() {
        val source = picture ?: return
        val dialog = Dialog(this, android.R.style.Theme_Material_NoActionBar)
        val view = CropView(this, source)
        val box = column().apply {
            setBackgroundColor(Color.parseColor("#10131C"))
            addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(line(button("قص", BLUE) { change(view.result()); dialog.dismiss() }, button("إلغاء") { dialog.dismiss() }))
            fit(this)
        }
        dialog.setContentView(box)
        dialog.show()
    }

    private fun turn(matrix: Matrix) { picture?.let { change(Bitmap.createBitmap(it, 0, 0, it.width, it.height, matrix, true)) } }

    /** Scales to the working size over white, then applies the cut-out and face focus the user asked for. */
    private fun prepare(source: Bitmap, look: Look): Pixels {
        val k = WORK_SIZE.toFloat() / maxOf(source.width, source.height)
        val w = (source.width * k).toInt().coerceAtLeast(32); val h = (source.height * k).toInt().coerceAtLeast(32)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(source, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG)) }
        val data = IntArray(w * h).also { out.getPixels(it, 0, w, 0, 0, w, h) }
        if (look.face && facesOf !== source) { faces = Vision(this).faces(out); facesOf = source }
        if (look.cut && subjectOf !== source) { subject = Vision(this).subject(out); subjectOf = source }
        val shape = if (look.cut) subject!!.let { m -> FloatArray(m.size) { ((m[it] - 0.35f) / 0.3f).coerceIn(0f, 1f) } } else null
        // A gentle curve that keeps pure black and white.
        val curve = IntArray(256) { (255 * (it / 255f).pow(2f.pow(-1.2f * look.light))).roundToInt() }
        for (i in data.indices) {
            var rgb = data[i] and 0xFFFFFF
            if (look.light != 0f) rgb = (curve[rgb shr 16] shl 16) or (curve[rgb shr 8 and 255] shl 8) or curve[rgb and 255]
            if (shape != null) {
                fun mix(shift: Int) = (255 + ((rgb shr shift and 255) - 255) * shape[i]).toInt() shl shift
                rgb = mix(16) or mix(8) or mix(0)
            }
            data[i] = rgb
        }
        return Pixels(w, h, data, if (look.face) faces else null, shape)
    }

    private fun refresh() {
        val source = picture ?: return
        val id = ++previewId
        val want = look; val sp = speed; val hand = pen
        job = null
        markLook()
        status.text = if (want.cut && subjectOf !== source) "أقص الخلفية…" else "أحضّر المعاينة…"
        background(status) {
            if (id != previewId) return@background
            val pixels = try { prepare(source, want) } catch (e: UserError) {
                runOnUiThread { if (id == previewId) { look = look.copy(cut = false); refresh(); android.widget.Toast.makeText(this, e.message, android.widget.Toast.LENGTH_LONG).show() } }
                return@background
            }
            val scale = resources.displayMetrics.widthPixels * 0.8f / pixels.w
            // The colours of the game used last show best what will come out.
            val palette = prefs.game(prefs.lastGame).palette.map { it.rgb }.toIntArray().takeIf { it.size > 1 } ?: Artist.PREVIEW_PALETTE
            val brush = ((if (hand > 0) hand else prefs.pen) / scale).coerceAtLeast(0.8f)
            // A newer choice makes this preview pointless, so it stops midway.
            val strokes = try {
                Artist(pixels, want.detail, brush, want.merge, want.outline, want.vivid) { if (id != previewId) throw CancellationException() }.draw(want.style, palette)
            } catch (e: CancellationException) { return@background }
            val bitmap = PreviewView.render(pixels.w, pixels.h, strokes, brush, palette)
            val time = Plan(strokes.map { it.placed(scale, 0f, 0f) }, sp, 16).millis
            runOnUiThread {
                if (id != previewId) return@runOnUiThread
                job = Job(pixels, bitmap, strokes, brush, want, hand, sp)
                preview.show(bitmap, strokes, brush, palette)
                val face = if (pixels.focus != null) "  •  🙂 وجه" else ""
                status.text = "${strokes.size} خط  •  الوقت تقريبًا ${XryService.clock(time)}$face"
                summary.text = "«$title»  •  ${STYLES[want.style.ordinal]}\nالوقت تقريبًا ${XryService.clock(time)}" +
                    if (want.style == Style.COLOR) "\nسطل التعبئة يخليها أسرع: علّمني أدوات اللعبة أول مرة" else ""
            }
        }
    }

    // ---- Step 3: drawing ----

    private fun begin() {
        val ready = job; val service = XryService.instance; val source = picture
        fun say(text: String) = android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
        when {
            source == null -> say("اختر صورة أول")
            ready == null -> say("انتظر المعاينة تخلص")
            service == null -> say("فعّل Xry من «إمكانية الوصول» أول")
            else -> {
                val name = title; val saved = look
                worker.execute { try { gallery.save(name, saved, source, ready.preview) } catch (e: java.io.IOException) { Log.w("Xry", "Could not save the drawing", e) } }
                moveTaskToBack(true)
                // Lets the drawing app come back to the front first.
                preview.postDelayed({ service.place(ready) }, 700)
            }
        }
    }

    private fun settings() {
        val box = column()
        fun field(label: String, value: String, secret: Boolean) = EditText(this).apply {
            setText(value); textDirection = View.TEXT_DIRECTION_LTR; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or
                if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            box.addView(TextView(context).apply { text = label })
            box.addView(this)
        }
        val key = field("مفتاح Claude API (اختياري، لزر «صمّم» فقط)", prefs.apiKey, true)
        val model = field("الموديل", prefs.model, false)
        box.addView(TextView(this).apply { text = "المفتاح يُحفظ مشفّرًا داخل هاتفك. استخدامه يُحسب على حسابك في platform.claude.com" })
        box.addView(button("🎮 انسَ كل الألعاب اللي تعلّمتها") { prefs.forgetGames(); android.widget.Toast.makeText(this, "تم", android.widget.Toast.LENGTH_SHORT).show() }, spaced(16))
        box.addView(TextView(this).apply {
            text = "الخطوط: Aref Ruqaa، Rakkas، Lemonada، Reem Kufi، رخصة OFL"
            textSize = 12f
        }, spaced(16))
        AlertDialog.Builder(this).setTitle("الإعدادات").setView(ScrollView(this).apply { addView(box) }).setNegativeButton("إلغاء", null)
            .setPositiveButton("حفظ") { _, _ -> prefs.apiKey = key.text.toString(); prefs.model = model.text.toString() }.show()
    }

    // ---- Layout ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun card(color: String, radius: Int = 16) = GradientDrawable().apply { setColor(Color.parseColor(color)); cornerRadius = dp(radius).toFloat() }
    private fun spaced(top: Int, height: Int = -2, weight: Float = 0f) = LinearLayout.LayoutParams(-1, height, weight).apply { topMargin = dp(top) }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL; setPadding(dp(16), dp(8), dp(16), dp(12)) }

    private fun button(label: String, color: String = DARK, action: () -> Unit) = TextView(this).apply {
        text = label; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(6), dp(13), dp(6), dp(13))
        background = card(color); setOnClickListener { action() }
    }

    private fun chip(label: String, action: () -> Unit) = button(label, DARK, action).apply { setPadding(dp(14), dp(10), dp(14), dp(10)) }

    private fun line(vararg views: View) = LinearLayout(this).apply {
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        layoutParams = spaced(10)
        views.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(8) }) }
    }

    private fun strip(chips: List<View>) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        layoutParams = spaced(10)
        addView(LinearLayout(context).apply { chips.forEach { addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }) } })
    }

    private fun heading(text: String) = TextView(this).apply { this.text = text; textSize = 13f; setTextColor(Color.parseColor(GREY)); layoutParams = spaced(16) }

    private fun fit(v: View) {
        val l = v.paddingLeft; val t = v.paddingTop; val r = v.paddingRight; val b = v.paddingBottom
        v.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                view.setPadding(l + i.left, t + i.top, r + i.right, b + i.bottom)
            }
            insets
        }
    }

    private fun mark(chips: List<TextView>, chosen: Int) = chips.forEachIndexed { i, c -> c.background = card(if (i == chosen) BLUE else DARK) }

    private fun step(index: Int) {
        if (index > 0 && picture == null) { hint.text = "اختر صورة أول"; return }
        page = index
        watchBack(index > 0)
        pages.forEachIndexed { i, p -> p.visibility = if (i == index) View.VISIBLE else View.GONE }
        steps.forEachIndexed { i, s ->
            s.background = card(if (i == index) BLUE else DARK, 24)
            s.setTextColor(if (i == index) Color.WHITE else Color.parseColor(GREY))
        }
        if (index == 0 && own) browse()
        markDrawing()
    }

    private fun markLook() {
        mark(styleChips, look.style.ordinal)
        cutChip.background = card(if (look.cut) BLUE else DARK); faceChip.background = card(if (look.face) BLUE else DARK)
        outlineChip.background = card(if (look.outline) BLUE else DARK)
        colorBox.visibility = if (look.style == Style.COLOR) View.VISIBLE else View.GONE
    }

    private fun markDrawing() {
        val ready = XryService.instance != null
        serviceRow.text = if (ready) "✅ الرسم مفعّل" else "⚠️ اضغط هنا وفعّل Xry من «إمكانية الوصول» حتى يقدر يرسم"
        serviceRow.background = card(if (ready) DARK else "#7A3B12")
        mark(speedChips, speed.ordinal); mark(penChips, if (pen == 0f) 0 else 1)
        penBar.visibility = if (pen == 0f) View.GONE else View.VISIBLE
    }

    private fun slider(max: Int, start: Int, change: (Int) -> Unit) = SeekBar(this).apply {
        this.max = max; progress = start
        layoutParams = spaced(4)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, value: Int, user: Boolean) { if (user) change(value) }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) = refresh()
        })
    }

    /** Adds a labelled slider from 0 to 100 and returns a function that moves it. */
    private fun LinearLayout.percentBar(name: String, words: (Int) -> String, change: (Int) -> Unit): (Int) -> Unit {
        val label = heading("")
        val bar = slider(100, 0) { label.text = "$name: ${words(it)}"; change(it) }.apply { contentDescription = name }
        addView(label); addView(bar)
        return { bar.progress = it; label.text = "$name: ${words(it)}" }
    }

    private fun build(): View {
        val root = column()
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { text = "Xry"; textSize = 22f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(context).apply { text = "⚙️"; textSize = 20f; setPadding(dp(10), dp(6), dp(10), dp(6)); contentDescription = "الإعدادات"; setOnClickListener { settings() } })
        }
        root.addView(head)
        steps = listOf("١ اختر", "٢ عدّل", "٣ ارسم").mapIndexed { i, t -> button(t) { step(i) }.apply { setPadding(0, dp(9), 0, dp(9)) } }
        root.addView(line(*steps.toTypedArray()))
        pages = listOf(choosing(), tuning(), drawing())
        val holder = FrameLayout(this)
        pages.forEach { holder.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        root.addView(holder, spaced(6, 0, 1f))
        fit(root)
        return root
    }

    private fun choosing(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        input = EditText(context).apply {
            hint = "شنو أرسم؟ أسد، وردة، سيارة…"; isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { v, _, event ->
                // A hardware Enter key reports both press and release; act once.
                if (event == null || event.action == KeyEvent.ACTION_DOWN) search(Request.subject(v.text.toString()))
                true
            }
        }
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(chip("🔍") { search(Request.subject(input.text.toString())) }.apply { contentDescription = "ابحث" })
            addView(chip("🎤") { listen() }.apply { contentDescription = "تكلم" }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        })
        addView(line(
            button("🖼 صورة") {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 2)
            },
            button("✍️ خط وزخرفة") { lettering() },
            button("✨ صمّم") { design() },
        ))
        this@MainActivity.hint = TextView(context).apply { textSize = 13f; setTextColor(Color.parseColor("#C9D0E4")); layoutParams = spaced(8) }
        addView(this@MainActivity.hint)
        addView(GridView(context).apply {
            numColumns = GridView.AUTO_FIT; columnWidth = dp(96); verticalSpacing = dp(8); horizontalSpacing = dp(8)
            adapter = tiles; isVerticalScrollBarEnabled = false; selector = android.graphics.drawable.ColorDrawable(0)
            setOnItemClickListener { _, _, i, _ -> tiles.getItem(i).open() }
            setOnItemLongClickListener { _, _, i, _ -> tiles.getItem(i).hold?.invoke(); tiles.getItem(i).hold != null }
        }, spaced(8, 0, 1f))
    }

    private fun tuning(): View = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            preview = PreviewView(context).apply { background = card("#FFFFFF"); clipToOutline = true; contentDescription = "معاينة الرسمة"; setOnClickListener { play() } }
            addView(preview, spaced(4, dp(320)))
            status = TextView(context).apply { textSize = 14f; gravity = Gravity.CENTER; setTextColor(Color.WHITE) }
            addView(status, spaced(8))
            addView(line(
                button("▶ شغّل") { preview.play() },
                button("✂️ قص") { crop() },
                button("↻ تدوير") { turn(Matrix().apply { postRotate(90f) }) },
                button("⇄ عكس") { turn(Matrix().apply { postScale(-1f, 1f) }) },
            ))
            cutChip = button("🧍 شيل الخلفية") { look = look.copy(cut = !look.cut); refresh() }
            faceChip = button("🙂 ركّز على الوجه") { look = look.copy(face = !look.face); refresh() }
            addView(line(cutChip, faceChip, button("↺ الأصل") { original?.let { look = look.copy(cut = false); change(it) } }))
            addView(heading("أسلوب الرسم"))
            styleChips = STYLES.mapIndexed { i, t -> chip(t) { look = look.copy(style = Style.entries[i]); refresh() } }
            addView(strip(styleChips))
            showDetail = percentBar("التفاصيل", { "$it%" }) { look = look.copy(detail = it / 100f) }
            colorBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                showMerge = percentBar("دمج الألوان المتقاربة", { if (it == 0) "بدون" else "$it%" }) { look = look.copy(merge = it / 100f) }
                showVivid = percentBar("قوة الألوان", { "$it%" }) { look = look.copy(vivid = 1 + it / 200f) }
                outlineChip = button("✏️ حدود سوداء فوق الألوان") { look = look.copy(outline = !look.outline); refresh() }
                addView(outlineChip, spaced(12))
            }
            addView(colorBox)
            showLight = percentBar("إضاءة الصورة", { if (it == 50) "عادية" else if (it > 50) "أفتح ${(it - 50) * 2}%" else "أغمق ${(50 - it) * 2}%" }) { look = look.copy(light = (it - 50) / 50f) }
            addView(button("التالي ←", BLUE) { step(2) }.apply { textSize = 17f }, spaced(16))
        })
    }

    private fun drawing(): View = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            summary = TextView(context).apply { textSize = 15f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(12), dp(16), dp(12), dp(16)); background = card(DARK) }
            addView(summary, spaced(6))
            serviceRow = button("") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            addView(serviceRow, spaced(10))
            addView(heading("السرعة"))
            speedChips = Speed.entries.map { s -> button(s.label) { speed = s; markDrawing(); refresh() } }
            addView(line(*speedChips.toTypedArray()))
            addView(heading("قلم اللعبة"))
            val width = heading("السماكة: 6 بكسل")
            penChips = listOf(
                button("🎯 يقيسه Xry وحده") { pen = 0f; markDrawing(); refresh() },
                button("أحدده بيدي") { if (pen == 0f) pen = 6f; markDrawing(); refresh() },
            )
            addView(line(*penChips.toTypedArray()))
            penBar = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(width)
                addView(slider(38, 4) { pen = it + 2f; width.text = "السماكة: ${it + 2} بكسل" })
            }
            addView(penBar)
            addView(button("🖌 ابدأ الرسم", BLUE) { begin() }.apply { textSize = 18f }, spaced(20))
            addView(TextView(context).apply {
                text = "افتح لعبة الرسم أول، ثم ارجع هنا واضغط «ابدأ الرسم»: أرجّعك للعبة وتحط المربع فوق الورقة.\n\nأول مرة بكل لعبة، اضغط «علّمني اللعبة»: تدلني على القلم والأحجام والسطل والتراجع، وأحفظهم."
                textSize = 13f; setTextColor(Color.parseColor(GREY))
            }, spaced(16))
        })
    }

    /** Feeds the grid. Thumbnails are made in the background and kept while memory allows. */
    private inner class Tiles : BaseAdapter() {
        private var items = emptyList<Tile>()
        private val cache = LruCache<String, Bitmap>(150)

        fun set(list: List<Tile>) { items = list; notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(i: Int) = items[i]
        override fun getItemId(i: Int) = i.toLong()

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val cell = old as? LinearLayout ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = card("#FFFFFF"); clipToOutline = true
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(4), dp(4), dp(4), 0) }, LinearLayout.LayoutParams(-1, dp(84)))
                addView(TextView(context).apply { textSize = 11f; gravity = Gravity.CENTER; isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(Color.parseColor("#1C2233")); setPadding(dp(4), 0, dp(4), dp(5)) }, LinearLayout.LayoutParams(-1, -2))
            }
            val item = items[i]
            val image = cell.getChildAt(0) as ImageView
            (cell.getChildAt(1) as TextView).text = item.label
            cell.contentDescription = item.label
            image.tag = item.key
            image.setImageBitmap(null)
            val ready = cache[item.key]
            if (ready != null) image.setImageBitmap(ready)
            else if (item.key == "google") image.setImageResource(android.R.drawable.ic_menu_search)
            else loader.execute {
                // Skipped when the cell was scrolled away meanwhile.
                if (image.tag != item.key) return@execute
                val b = try { item.thumb() } catch (e: UserError) { null } ?: return@execute
                cache.put(item.key, b)
                runOnUiThread { if (image.tag == item.key) image.setImageBitmap(b) }
            }
            return cell
        }
    }

    companion object {
        /** Whether the studio is on screen, where the floating button would be in the way. */
        var visible = false
            private set

        private const val WORK_SIZE = 720
        private const val BLUE = "#5468FF"
        private const val DARK = "#1C2233"
        private const val GREY = "#A9B1C6"
        private val STYLES = listOf("✏️ خطوط", "🖋 تظليل واقعي", "🎨 ألوان", "🗯 مانغا", "✍️ رصاص", "⚫ تنقيط", "🌀 خط واحد")
    }
}

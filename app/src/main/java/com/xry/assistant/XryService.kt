package com.xry.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** What the studio hands over. [strokes] were planned for a brush [brush] wide, in the pixels of [image]. */
class Job(
    val image: Pixels, val preview: Bitmap, val strokes: List<Stroke>, val brush: Float,
    val style: Style, val detail: Float, val pen: Float, val speed: Speed,
)

/** Places the drawing over another app, then moves the finger to draw it. All state lives on the main thread. */
class XryService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var overlay: WindowManager
    private lateinit var prefs: Prefs
    private var bubble: View? = null
    private var frame: FrameView? = null
    private var picker: PickerView? = null
    private var bar: View? = null
    private var barText: TextView? = null
    private var run: Run? = null

    private class Run(val batches: List<Batch>, val total: Long, val swatches: List<Swatch>, val pkg: String?) {
        var next = 0
        var skip = 0
        var color = -1
        var pausing = false
        var paused = false
        var spent = 0L
    }

    override fun onServiceConnected() {
        overlay = getSystemService(WindowManager::class.java)
        prefs = Prefs(this)
        addBubble()
        instance = this
    }

    override fun onInterrupt() = finish(null)

    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        clear()
        bubble?.let(overlay::removeView)
        bubble = null
        super.onDestroy()
    }

    /** A pop-up or another app taking over must not be drawn on. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val r = run ?: return
        val pkg = event?.packageName?.toString() ?: return
        if (r.pkg != null && pkg != r.pkg && pkg != packageName) r.pausing = true
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val r = run ?: return false
        if (r.paused || event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        r.pausing = true
        return true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (run != null || frame != null || picker != null) finish("تغيّر اتجاه الشاشة، ابدأ من جديد")
    }

    // ---- Placing the drawing ----

    fun place(job: Job) {
        finish(null)
        bubble?.visibility = View.GONE
        val screen = screen()
        val ratio = job.image.h.toFloat() / job.image.w
        val width = min(screen.first * 0.8f, screen.second * 0.5f / ratio)
        val p = params(width.toInt(), (width * ratio).toInt()).apply { x = ((screen.first - width) / 2).toInt(); y = (screen.second * 0.2f).toInt() }
        frame = FrameView(job, p).also { overlay.addView(it, p) }
        placingBar(job)
    }

    private fun placingBar(job: Job) {
        val pkg = rootInActiveWindow?.packageName?.toString()
        val saved = pkg?.let(prefs::palette).orEmpty()
        val buttons = mutableListOf<Pair<String, () -> Unit>>()
        if (job.style == Style.COLOR) {
            if (saved.isNotEmpty()) buttons += "ابدأ" to { start(job, saved) }
            buttons += (if (saved.isEmpty()) "حدد الألوان" else "غيّر الألوان") to { pickColors(job) }
        } else buttons += "ابدأ" to { start(job, emptyList()) }
        buttons += "إلغاء" to { finish(null) }
        showBar(
            if (job.style == Style.COLOR && saved.isNotEmpty()) "حرّك المربع فوق ورقة الرسم. عندي ${saved.size} لون محفوظ لهذا التطبيق"
            else "حرّك المربع فوق ورقة الرسم، وكبّره من الزاوية", buttons
        )
    }

    private fun pickColors(job: Job) {
        if (Build.VERSION.SDK_INT < 30) return finish("التلوين يحتاج أندرويد 11 أو أحدث")
        frame?.visibility = View.INVISIBLE
        removeBar()
        main.postDelayed({
            capture({ shot ->
                val view = PickerView(shot)
                picker = view
                overlay.addView(view, params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT))
                showBar("المس كل لون بلوحة ألوان اللعبة، واحد واحد", listOf(
                    "تم" to {
                        if (view.swatches.isEmpty()) barText?.text = "المس لونًا واحدًا على الأقل" else {
                            rootInActiveWindow?.packageName?.let { prefs.savePalette(it.toString(), view.swatches) }
                            closePicker()
                            placingBar(job)
                        }
                    },
                    "تراجع" to { view.undo() },
                    "إلغاء" to { closePicker(); placingBar(job) },
                ))
            }, { finish("هذا التطبيق يمنع قراءة الشاشة، فالتلوين ما يشتغل فيه. جرّب الخطوط أو التظليل") })
        }, 300)
    }

    private fun closePicker() {
        picker?.let(overlay::removeView)
        picker = null
        frame?.visibility = View.VISIBLE
    }

    @android.annotation.TargetApi(30)
    private fun capture(done: (Bitmap) -> Unit, failed: () -> Unit) =
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(s: ScreenshotResult) {
                val copy = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                s.hardwareBuffer.close()
                if (copy != null) done(copy) else failed()
            }
            override fun onFailure(code: Int) = failed()
        })

    // ---- Drawing ----

    private fun start(job: Job, swatches: List<Swatch>) {
        val view = frame ?: return
        val at = IntArray(2).also(view::getLocationOnScreen)
        val scale = view.width.toFloat() / job.image.w
        overlay.removeView(view)
        frame = null
        showBar("أجهّز الرسمة…", emptyList())
        val sample = if (Build.VERSION.SDK_INT >= 30) (1000 / refreshRate()).toLong().coerceIn(4, 34) else 100L
        worker.execute {
            try {
                val brush = (job.pen / scale).coerceAtLeast(0.8f)
                // The preview is reused unless the frame was resized or the real colours are now known.
                val planned = if (job.style != Style.COLOR && abs(brush / job.brush - 1) < 0.08f) job.strokes
                else Artist(job.image, job.detail, brush).draw(job.style, IntArray(swatches.size) { swatches[it].rgb })
                val strokes = planned.map { s -> Stroke(FloatArray(s.points.size) { i -> at[i and 1] + (s.points[i] * scale) }, s.color) }
                val plan = Plan(strokes, job.speed, sample)
                main.post {
                    if (bar == null) return@post // Cancelled meanwhile.
                    if (plan.batches.isEmpty()) return@post finish("ما لقيت خطوطًا بهذه الصورة. زد التفاصيل أو اختر صورة أوضح")
                    run = Run(plan.batches, plan.millis, swatches, rootInActiveWindow?.packageName?.toString())
                    resume()
                }
            } catch (e: RuntimeException) {
                Log.e("Xry", "Planning failed", e)
                main.post { finish("صار خطأ أثناء تجهيز الرسمة") }
            }
        }
    }

    private fun resume() {
        val r = run ?: return
        r.paused = false; r.pausing = false; r.color = -1
        showBar("", emptyList())
        main.postDelayed({ step(r) }, 200)
    }

    private fun step(r: Run) {
        if (run !== r || r.paused) return
        if (r.pausing) return pause(r)
        if (r.next == r.batches.size) return finish("خلصت الرسمة ✓")
        val batch = r.batches[r.next]
        barText?.text = "${r.spent * 100 / r.total}%  •  باقي ${clock(r.total - r.spent)}\nللإيقاف: زر خفض الصوت، أو المس الشاشة"
        if (batch.color >= 0 && batch.color != r.color) {
            val s = r.swatches[batch.color]
            val tap = GestureDescription.StrokeDescription(Path().apply { moveTo(s.x, s.y) }, 0, 60)
            return play(r, listOf(tap), { r.color = batch.color; r.spent += Plan.COLOR_MS; main.postDelayed({ step(r) }, 300) }, {})
        }
        val shift = batch.starts[r.skip]
        val limitX = screen().first - 1f; val limitY = screen().second - 1f
        val strokes = (r.skip until batch.strokes.size).map { i ->
            val p = batch.strokes[i].points
            val path = Path().apply {
                moveTo(p[0].coerceIn(0f, limitX), p[1].coerceIn(0f, limitY))
                for (k in 2 until p.size step 2) lineTo(p[k].coerceIn(0f, limitX), p[k + 1].coerceIn(0f, limitY))
            }
            GestureDescription.StrokeDescription(path, batch.starts[i] - shift, batch.durations[i])
        }
        play(r, strokes, {
            r.spent += batch.millis; r.next++; r.skip = 0
            step(r)
        }, { elapsed ->
            // Redraw from the stroke that was interrupted.
            r.skip = batch.starts.indexOfLast { it - shift <= elapsed }.coerceAtLeast(r.skip)
        })
    }

    private fun play(r: Run, strokes: List<GestureDescription.StrokeDescription>, done: () -> Unit, cancelled: (Long) -> Unit) {
        val gesture = GestureDescription.Builder().apply { strokes.forEach(::addStroke) }.build()
        val began = SystemClock.uptimeMillis()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { if (run === r) done() }
            override fun onCancelled(g: GestureDescription?) {
                if (run !== r) return
                cancelled(SystemClock.uptimeMillis() - began)
                pause(r)
            }
        }
        if (!dispatchGesture(gesture, callback, main)) pause(r)
    }

    private fun pause(r: Run) {
        r.paused = true
        showBar("موقوف مؤقتًا عند ${r.spent * 100 / r.total}%", listOf("إكمال" to { resume() }, "إنهاء" to { finish(null) }))
    }

    private fun finish(message: String?) {
        clear()
        bubble?.visibility = View.VISIBLE
        if (message != null) {
            showBar(message, emptyList())
            val shown = bar
            main.postDelayed({ if (bar === shown) removeBar() }, 3500)
        }
    }

    private fun clear() {
        run = null
        picker?.let(overlay::removeView); picker = null
        frame?.let(overlay::removeView); frame = null
        removeBar()
    }

    // ---- Overlay views ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** A service has no display of its own, so this asks the window manager. */
    @Suppress("DEPRECATION")
    private fun refreshRate() = overlay.defaultDisplay.refreshRate

    @Suppress("DEPRECATION")
    private fun screen(): Pair<Int, Int> {
        val size = android.graphics.Point().also(overlay.defaultDisplay::getRealSize)
        return size.x to size.y
    }

    /** Positions are true screen coordinates, matching those of gestures. */
    private fun params(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun removeBar() { bar?.let(overlay::removeView); bar = null; barText = null }

    /** Without [buttons] touches pass through the bar, so it can never block a stroke or a colour button. */
    @SuppressLint("ClickableViewAccessibility")
    private fun showBar(text: String, buttons: List<Pair<String, () -> Unit>>) {
        removeBar()
        val label = TextView(this).apply { this.text = text; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(14), dp(10), dp(14), dp(if (buttons.isEmpty()) 10 else 4))
            background = GradientDrawable().apply { setColor(Color.parseColor("#E61A1F2E")); cornerRadius = dp(18).toFloat() }
            addView(label)
        }
        if (buttons.isNotEmpty()) {
            val row = LinearLayout(this)
            for ((name, action) in buttons) row.addView(
                Button(this).apply { this.text = name; setTextColor(Color.parseColor("#9AA7FF")); background = null; setOnClickListener { action() } },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            box.addView(row)
        }
        val (sw, sh) = screen()
        val p = params(sw - dp(48), -2).apply {
            x = dp(24)
            gravity = Gravity.BOTTOM or Gravity.LEFT
            y = dp(40)
            flags = flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            if (buttons.isEmpty()) { flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE; alpha = 0.85f }
        }
        // The bar can be dragged by its text when it covers something needed.
        var dy = 0f
        label.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) dy = p.y + e.rawY
            if (e.action == MotionEvent.ACTION_MOVE) { p.y = (dy - e.rawY).toInt().coerceIn(0, sh - box.height); overlay.updateViewLayout(box, p) }
            true
        }
        overlay.addView(box, p)
        bar = box; barText = label
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val view = ImageView(this).apply { setImageResource(R.drawable.ic_brush); alpha = 0.9f; contentDescription = "Xry" }
        val (sw, sh) = screen()
        val p = params(dp(52), dp(52)).apply { x = sw - dp(60); y = sh / 2 }
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var dx = 0f; var dy = 0f; var sx = 0f; var sy = 0f; var moved = false
        view.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dx = p.x - e.rawX; dy = p.y - e.rawY; sx = e.rawX; sy = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - sx) > slop || abs(e.rawY - sy) > slop) moved = true
                    if (moved) { p.x = (e.rawX + dx).toInt(); p.y = (e.rawY + dy).toInt(); overlay.updateViewLayout(v, p) }
                }
                MotionEvent.ACTION_UP -> if (!moved) v.performClick()
            }
            true
        }
        view.setOnClickListener { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        overlay.addView(view, p)
        bubble = view
    }

    /** The movable, resizable preview of the drawing. */
    @SuppressLint("ViewConstructor")
    private inner class FrameView(private val job: Job, private val p: WindowManager.LayoutParams) : View(this@XryService) {
        private val ratio = job.image.h.toFloat() / job.image.w
        private val picture = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 150 }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5468FF"); style = Paint.Style.STROKE; strokeWidth = dp(4).toFloat() }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5468FF") }
        private var resizing = false
        private var dx = 0f
        private var dy = 0f

        override fun onDraw(c: Canvas) {
            c.drawBitmap(job.preview, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), picture)
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), edge)
            c.drawCircle(width.toFloat(), height.toFloat(), dp(30).toFloat(), knob)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    resizing = e.x > width - dp(44) && e.y > height - dp(44)
                    if (resizing) dx = p.width - e.rawX else { dx = p.x - e.rawX; dy = p.y - e.rawY }
                }
                MotionEvent.ACTION_MOVE -> {
                    val (sw, sh) = screen()
                    if (resizing) {
                        p.width = (e.rawX + dx).coerceIn(dp(90).toFloat(), min((sw - p.x).toFloat(), (sh - p.y) / ratio).coerceAtLeast(dp(90).toFloat())).toInt()
                        p.height = (p.width * ratio).toInt()
                    } else {
                        p.x = (e.rawX + dx).toInt().coerceIn(0, (sw - p.width).coerceAtLeast(0))
                        p.y = (e.rawY + dy).toInt().coerceIn(0, (sh - p.height).coerceAtLeast(0))
                    }
                    this@XryService.overlay.updateViewLayout(this, p)
                }
            }
            return true
        }
    }

    /** Records the colour buttons the user touches, reading each colour from [shot]. */
    @SuppressLint("ViewConstructor")
    private inner class PickerView(private val shot: Bitmap) : View(this@XryService) {
        val swatches = mutableListOf<Swatch>()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat(); setShadowLayer(6f, 0f, 0f, Color.BLACK) }

        fun undo() { swatches.removeLastOrNull(); invalidate() }

        override fun onDraw(c: Canvas) {
            c.drawColor(0x22000000)
            val at = IntArray(2).also(::getLocationOnScreen)
            for (s in swatches) {
                fill.color = s.rgb or (0xFF shl 24)
                c.drawCircle(s.x - at[0], s.y - at[1], dp(14).toFloat(), fill)
                c.drawCircle(s.x - at[0], s.y - at[1], dp(14).toFloat(), ring)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action != MotionEvent.ACTION_DOWN) return true
            val x = e.rawX.toInt().coerceIn(2, shot.width - 3); val y = e.rawY.toInt().coerceIn(2, shot.height - 3)
            if (swatches.any { hypot(it.x - x, it.y - y) < dp(10) }) return true
            val near = IntArray(25).also { shot.getPixels(it, 0, 5, x - 2, y - 2, 5, 5) }
            fun median(shift: Int) = near.map { it shr shift and 255 }.sorted()[12]
            swatches += Swatch(x.toFloat(), y.toFloat(), (median(16) shl 16) or (median(8) shl 8) or median(0))
            invalidate()
            return true
        }
    }

    companion object {
        /** The running service, or null while the user has it turned off. */
        @Volatile var instance: XryService? = null
            private set

        fun clock(ms: Long): String = (ms / 1000).let { if (it < 60) "$it ثانية" else "${it / 60}:${"%02d".format(it % 60)} دقيقة" }
    }
}

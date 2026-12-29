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
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Hosts the floating button and the windows over the drawing app, and plays the gestures a [Session] asks for. */
class XryService : AccessibilityService(), Stage {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var overlay: WindowManager
    private lateinit var prefs: Prefs
    private var bubble: View? = null
    private var frame: FrameView? = null
    private var picker: PickerView? = null
    private var bar: View? = null
    private var barText: TextView? = null
    private var session: Session? = null
    /** The drawing app's name and the screen size, which together identify what was learned about it. */
    private var gameId = ""
    private var app: String? = null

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
        clear()
        bubble?.let(overlay::removeView)
        bubble = null
        super.onDestroy()
    }

    /** A pop-up or another app taking over must not be drawn on. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (app == null || pkg == app || pkg == packageName) return
        val s = session ?: return
        if (s.resting) finish(null) else s.pausing = true
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val s = session ?: return false
        if (s.paused || event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        s.pausing = true
        return true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (session != null || frame != null || picker != null) finish("تغيّر اتجاه الشاشة، ابدأ من جديد")
    }

    /** The button is in the way inside the studio itself. */
    fun inStudio(yes: Boolean) { if (session == null && frame == null) bubble?.visibility = if (yes) View.GONE else View.VISIBLE }

    // ---- Placing the drawing ----

    /** Shows the drawing over the app in front. That app may still be opening, so it is given a moment to appear. */
    fun place(job: Job, tries: Int = 12) {
        val front = rootInActiveWindow?.packageName?.toString()
        if ((front == null || front == packageName) && tries > 0) { main.postDelayed({ place(job, tries - 1) }, 250); return }
        finish(null)
        bubble?.visibility = View.GONE
        val (sw, sh) = screen()
        app = front?.takeIf { it != packageName }
        gameId = "$app@${sw}x$sh"
        val ratio = job.image.h.toFloat() / job.image.w
        val saved = prefs.game(gameId).frame
        // The last frame marks where the page is, so a new drawing is fitted inside the same width.
        var width = min(saved?.get(2)?.toFloat() ?: (sw * 0.8f), sh * 0.55f / ratio)
        width = min(width, sw.toFloat())
        val p = params(width.toInt(), (width * ratio).toInt()).apply {
            x = (saved?.let { it[0] + (it[2] - width) / 2 } ?: ((sw - width) / 2)).toInt().coerceIn(0, sw - this.width)
            y = (saved?.get(1) ?: (sh * 0.2f).toInt()).coerceIn(0, max(0, sh - height))
        }
        frame = FrameView(job, p).also { overlay.addView(it, p) }
        placingBar(job)
    }

    private fun placingBar(job: Job) {
        val game = prefs.game(gameId)
        val inColor = job.style == Style.COLOR
        val known = listOfNotNull(
            "${game.palette.size} لون".takeIf { game.palette.isNotEmpty() },
            "${game.sizes.size} أحجام قلم".takeIf { game.sizes.isNotEmpty() },
            "سطل التعبئة".takeIf { game.canPour },
        )
        val buttons = mutableListOf("ابدأ" to {
            if (inColor && game.palette.isEmpty()) pickColors(job) else start(job)
        })
        if (canSee) {
            if (inColor && game.palette.isNotEmpty()) buttons += "الألوان" to { pickColors(job) }
            buttons += (if (game.brush == null && game.sizes.isEmpty()) "علّمني اللعبة" else "عدّل الأدوات") to { teach(job) }
        }
        buttons += "إلغاء" to { finish(null) }
        showBar("حرّك المربع فوق ورقة الرسم، وكبّره من الزاوية" + if (known.isEmpty()) "" else "\nأعرف بهذه اللعبة: " + known.joinToString("، "), buttons)
    }

    /** Finds the palette by itself; the user only corrects it. */
    private fun pickColors(job: Job) {
        if (!canSee) return finish("التلوين يحتاج أندرويد 11 أو أحدث")
        frame?.visibility = View.INVISIBLE
        showBar("أدور ألوان اللعبة…", emptyList())
        val (sw, sh) = screen()
        shoot(Rect(0, 0, sw, sh)) { shot ->
            if (frame == null) return@shoot
            if (shot == null) return@shoot finish("هذا التطبيق يمنع قراءة الشاشة، فالتلوين ما يشتغل فيه. جرّب أسلوبًا ثانيًا")
            Thread {
                val found = Screen.palette(shot, resources.displayMetrics.density)
                main.post {
                    if (frame == null) return@post
                    val view = PickerView(shot, 64).apply { swatches += found }
                    openPicker(view, if (found.isEmpty()) "المس كل لون بلوحة ألوان اللعبة، واحد واحد" else "لقيت ${found.size} لون. المس لونًا ناقصًا لإضافته، أو دائرة غلط لحذفها", listOf(
                        "تم" to {
                            if (view.swatches.isEmpty()) barText?.text = "المس لونًا واحدًا على الأقل" else {
                                prefs.saveGame(gameId, prefs.game(gameId).copy(palette = view.swatches.toList()))
                                closePicker(); placingBar(job)
                            }
                        },
                        "إلغاء" to { closePicker(); placingBar(job) },
                    ))
                }
            }.start()
        }
    }

    /** Asks for the game's tools one by one, then measures each brush size on the empty page. */
    private fun teach(job: Job) {
        val touched = arrayOfNulls<List<Spot>>(4)
        fun ask(step: Int) {
            if (step == 4) {
                closePicker()
                val one = { i: Int -> touched[i]?.firstOrNull() }
                val game = prefs.game(gameId).copy(brush = one(0), bucket = one(1), undo = one(2), sizes = emptyList())
                prefs.saveGame(gameId, game)
                val sizes = touched[3].orEmpty()
                if (sizes.isEmpty()) return placingBar(job)
                val rect = frame?.area() ?: return
                frame?.visibility = View.INVISIBLE
                showBar("أجرّب أحجام القلم…", emptyList())
                val s = Session(job, rect, game, prefs, this)
                session = s
                Thread {
                    val learned = s.learn(sizes)
                    main.post {
                        if (session !== s || learned == null) return@post
                        session = null
                        prefs.saveGame(gameId, prefs.game(gameId).copy(sizes = learned))
                        frame?.visibility = View.VISIBLE
                        placingBar(job)
                        if (game.undo == null || learned.isEmpty()) barText?.append(if (learned.isEmpty()) "\nما قدرت أقيس الأحجام" else "\nامسح خطوط التجربة من الورقة قبل ما تبدأ")
                    }
                }.start()
                return
            }
            val view = PickerView(null, if (step == 3) 6 else 1)
            openPicker(view, listOf(
                "١ من ٤: المس زر القلم أو الفرشاة",
                "٢ من ٤: المس زر سطل التعبئة",
                "٣ من ٤: المس زر التراجع",
                "٤ من ٤: خلّي الورقة فاضية، والمس أحجام القلم واحد واحد (أو 4 نقاط على شريط الحجم)",
            )[step], listOf(
                "التالي" to {
                    if (view.swatches.isEmpty()) barText?.text = "المس الزر أول، أو اضغط «ما موجود»"
                    else { touched[step] = view.swatches.map { Spot(it.x, it.y) }; ask(step + 1) }
                },
                "ما موجود" to { ask(step + 1) },
                "إلغاء" to { closePicker(); placingBar(job) },
            ))
        }
        frame?.visibility = View.INVISIBLE
        ask(0)
    }

    private fun openPicker(view: PickerView, text: String, buttons: List<Pair<String, () -> Unit>>) {
        picker?.let(overlay::removeView)
        picker = view
        overlay.addView(view, params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT))
        showBar(text, buttons)
    }

    private fun closePicker() {
        picker?.let(overlay::removeView)
        picker = null
        frame?.visibility = View.VISIBLE
    }

    // ---- Drawing ----

    private fun start(job: Job) {
        val rect = frame?.area() ?: return
        frame?.let(overlay::removeView)
        frame = null
        val game = prefs.game(gameId).copy(frame = listOf(rect.left, rect.top, rect.width()))
        prefs.saveGame(gameId, game)
        if (game.palette.isNotEmpty()) prefs.lastGame = gameId
        val s = Session(job, rect, game, prefs, this)
        session = s
        Thread(s, "xry-session").start()
    }

    override val sampleMs get() = if (Build.VERSION.SDK_INT >= 30) (1000 / refreshRate()).toLong().coerceIn(4, 34) else 100L
    override val canSee get() = Build.VERSION.SDK_INT >= 30

    override fun play(gesture: GestureDescription, done: (Boolean) -> Unit) {
        main.post {
            val sent = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = done(true)
                override fun onCancelled(g: GestureDescription?) = done(false)
            }, main)
            if (!sent) done(false)
        }
    }

    override fun shoot(area: Rect, done: (Pixels?) -> Unit) {
        main.post {
            bar?.visibility = View.INVISIBLE
            // Two frames are enough for the bar to leave the screen; the rest is a margin for slow phones.
            main.postDelayed({ capture(area, 5, done) }, 90)
        }
    }

    @android.annotation.TargetApi(30)
    private fun capture(area: Rect, tries: Int, done: (Pixels?) -> Unit) {
        fun finished(p: Pixels?) { bar?.visibility = View.VISIBLE; done(p) }
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(s: ScreenshotResult) {
                val copy = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                s.hardwareBuffer.close()
                val r = Rect(area)
                if (copy == null || !r.intersect(0, 0, copy.width, copy.height)) return finished(null)
                val data = IntArray(r.width() * r.height()).also { copy.getPixels(it, 0, r.width(), r.left, r.top, r.width(), r.height()) }
                for (i in data.indices) data[i] = data[i] and 0xFFFFFF
                finished(Pixels(r.width(), r.height(), data))
            }

            override fun onFailure(code: Int) {
                // Android allows only about three screenshots per second.
                if (code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && tries > 0) main.postDelayed({ capture(area, tries - 1, done) }, 350)
                else finished(null)
            }
        })
    }

    /** Runs [update] on the main thread while [session] is still the current one. */
    private fun live(update: () -> Unit) { val s = session; main.post { if (s != null && session === s) update() } }

    override fun progress(percent: Int, left: Long) = note("$percent%  •  باقي ${clock(left)}\nللإيقاف: زر خفض الصوت، أو المس الشاشة")

    override fun note(text: String) = live {
        // Rebuilt only after a pause, when the bar had buttons.
        if (bar?.tag == true) barText?.text = text else showBar(text, emptyList())
    }

    override fun paused(percent: Int, reason: String?) = live {
        val s = session
        val buttons = mutableListOf("إكمال" to { showBar("", emptyList()); s?.resume(); Unit })
        if (reason != null && percent == 0) buttons += "كمّل بدون قياس" to { showBar("", emptyList()); s?.resumeBlind(); Unit }
        buttons += "إنهاء" to { finish(null) }
        showBar(reason ?: "موقوف مؤقتًا عند $percent%", buttons)
    }

    override fun finished(message: String?, more: Boolean) = live {
        val s = session
        if (more) showBar(message.orEmpty(), listOf("🧹 رتّبها أكثر" to { showBar("", emptyList()); s?.resume(); Unit }, "تمام" to { finish(null) }))
        else finish(message)
    }

    private fun finish(message: String?) {
        clear()
        bubble?.visibility = View.VISIBLE
        if (message != null) {
            showBar(message, emptyList())
            val shown = bar
            main.postDelayed({ if (bar === shown) removeBar() }, 4000)
        }
    }

    private fun clear() {
        session?.stop(); session = null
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
                Button(this).apply { this.text = name; textSize = 13f; setPadding(0, 0, 0, 0); setTextColor(Color.parseColor("#9AA7FF")); background = null; setOnClickListener { action() } },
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
        box.tag = buttons.isEmpty()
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
        if (MainActivity.visible) view.visibility = View.GONE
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

        /** Where the drawing goes, in screen coordinates. */
        fun area(): Rect { val at = IntArray(2).also(::getLocationOnScreen); return Rect(at[0], at[1], at[0] + width, at[1] + height) }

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

    /** Records up to [most] places the user touches, with their colours when [shot] is given. Touching a mark removes it. */
    @SuppressLint("ViewConstructor")
    private inner class PickerView(private val shot: Pixels?, private val most: Int) : View(this@XryService) {
        val swatches = mutableListOf<Swatch>()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat(); setShadowLayer(6f, 0f, 0f, Color.BLACK) }

        override fun onDraw(c: Canvas) {
            c.drawColor(0x22000000)
            val at = IntArray(2).also(::getLocationOnScreen)
            for (s in swatches) {
                fill.color = if (shot != null) s.rgb or (0xFF shl 24) else 0xAA5468FF.toInt()
                c.drawCircle(s.x - at[0], s.y - at[1], dp(12).toFloat(), fill)
                c.drawCircle(s.x - at[0], s.y - at[1], dp(12).toFloat(), ring)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action != MotionEvent.ACTION_DOWN) return true
            invalidate()
            if (swatches.removeAll { hypot(it.x - e.rawX, it.y - e.rawY) < dp(13) }) return true
            if (swatches.size == most) swatches.removeAt(swatches.size - 1)
            var rgb = 0
            if (shot != null) {
                val x = e.rawX.toInt().coerceIn(2, shot.w - 3); val y = e.rawY.toInt().coerceIn(2, shot.h - 3)
                val near = List(25) { shot.rgb[(y - 2 + it / 5) * shot.w + x - 2 + it % 5] }
                fun median(shift: Int) = near.map { it shr shift and 255 }.sorted()[12]
                rgb = (median(16) shl 16) or (median(8) shl 8) or median(0)
            }
            swatches += Swatch(e.rawX, e.rawY, rgb)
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

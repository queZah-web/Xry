package com.xry.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** The control is missing now but may appear once the app finishes loading. */
private class NotOnScreen(message: String) : UserError(message)

/** Draws the floating microphone and carries out commands in whichever app is open. */
class XryService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var overlay: WindowManager
    private lateinit var brain: Brain
    private lateinit var listener: Listener
    private var bubble: View? = null
    private var panel: View? = null
    private var tts: TextToSpeech? = null
    private var current: Future<*>? = null
    @Volatile private var commandId = 0
    @Volatile private var scrolling = false
    private var scrollMillis = 3000L
    private val hidePanel = Runnable { closePanel() }

    override fun onServiceConnected() {
        overlay = getSystemService(WindowManager::class.java)
        brain = Brain(this)
        listener = Listener(this, { text, final -> if (final) run(text) else show("🎤 $text") }, { toast(it) })
        addBubble()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { scrolling = false }

    override fun onDestroy() {
        instance = null
        scrolling = false
        main.removeCallbacksAndMessages(null)
        if (::listener.isInitialized) listener.destroy()
        tts?.shutdown()
        worker.shutdownNow()
        closePanel()
        bubble?.let { overlay.removeView(it) }
        bubble = null
        super.onDestroy()
    }

    // ---- Commands ----

    /** A new command replaces the running one, so a slow translation never blocks the next request. Main thread only. */
    fun run(command: String) {
        current?.cancel(true)
        val id = ++commandId
        show("… $command")
        current = worker.submit {
            try {
                var steps = Commands.parse(command)
                if (steps.any { it.action == Action.UNKNOWN } && brain.hasKey) steps = brain.plan(command)
                if (steps.isEmpty()) throw UserError("ما فهمت الأمر")
                steps.forEachIndexed { i, step ->
                    if (i > 0) Thread.sleep(700)
                    // An app opened by the previous step may still be loading, so keep looking for its controls.
                    val deadline = SystemClock.uptimeMillis() + if (i > 0) 8000 else 0
                    while (true) {
                        try { execute(step); break } catch (e: NotOnScreen) {
                            if (SystemClock.uptimeMillis() >= deadline) throw e
                            Thread.sleep(400)
                        }
                    }
                }
            } catch (e: InterruptedException) {
                // Replaced by a newer command, or the service is shutting down.
            } catch (e: Exception) {
                if (id != commandId) return@submit // The network client reports a cancellation as an I/O error.
                if (e is UserError) { toast(e.message!!); return@submit }
                Log.e("Xry", "Command failed", e)
                toast("صار خطأ: ${e.message}")
            }
        }
    }

    private fun execute(step: Step) {
        if (step.action !in setOf(Action.FASTER, Action.SLOWER)) scrolling = false
        when (step.action) {
            Action.OPEN -> {
                val intent = Apps.find(this, step.arg) ?: throw UserError("ما لقيت تطبيق «${step.arg}»")
                launch(intent)
                toast("فتحت ${step.arg}")
            }
            Action.SEARCH -> {
                val web = Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, step.arg)
                try { launch(web) } catch (e: android.content.ActivityNotFoundException) {
                    launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(step.arg))))
                }
                dismiss()
            }
            Action.TYPE -> { type(step.arg); toast("كتبت ✓") }
            Action.CLEAR -> { setText(field(), ""); toast("مسحت ✓") }
            Action.CLICK -> { click(step.arg); toast("ضغطت «${step.arg}»") }
            Action.SEND -> { send(); toast("ضغطت إرسال ✓") }
            Action.SCROLL_DOWN -> { swipe(true, 300); dismiss() }
            Action.SCROLL_UP -> { swipe(false, 300); dismiss() }
            Action.AUTO_SCROLL -> { scrollMillis = 3000; startAutoScroll(); toast("سكرول بطيء. المس زر المايك للإيقاف") }
            Action.FASTER -> { scrollMillis = (scrollMillis * 0.6).toLong().coerceAtLeast(700); toast("أسرع") }
            Action.SLOWER -> { scrollMillis = (scrollMillis * 1.6).toLong().coerceAtMost(9000); toast("أبطأ") }
            Action.STOP -> toast("وقفت")
            Action.BACK -> global(GLOBAL_ACTION_BACK)
            Action.HOME -> global(GLOBAL_ACTION_HOME)
            Action.RECENTS -> global(GLOBAL_ACTION_RECENTS)
            Action.NOTIFICATIONS -> global(GLOBAL_ACTION_NOTIFICATIONS)
            Action.SCREENSHOT -> {
                if (Build.VERSION.SDK_INT < 28) throw UserError("لقطة الشاشة تحتاج أندرويد 9 أو أحدث")
                dismiss(); Thread.sleep(300); global(GLOBAL_ACTION_TAKE_SCREENSHOT)
            }
            Action.VOLUME_UP -> { volume(AudioManager.ADJUST_RAISE); dismiss() }
            Action.VOLUME_DOWN -> { volume(AudioManager.ADJUST_LOWER); dismiss() }
            Action.SUMMARIZE -> {
                val text = step.arg.ifEmpty { screenText() }
                show("ألخّص…"); result("الملخص", brain.summarize(text))
            }
            Action.TRANSLATE -> {
                val text = step.arg.ifEmpty { screenText() }
                show("أترجم…$firstTime"); result("الترجمة", brain.translate(text, step.lang))
            }
            Action.TRANSLATE_IMAGE -> {
                val image = captureScreen()
                show("أترجم الصورة…$firstTime"); result("ترجمة الصورة", brain.translateImage(image, step.lang))
            }
            Action.READ -> { speak(step.arg.ifEmpty { screenText() }); toast("أقرأ… قل «وقف» أو المس المايك للإيقاف") }
            Action.ASK -> { show("أفكر…"); result(step.arg, brain.answer(step.arg)) }
            Action.UNKNOWN -> throw UserError(
                "ما فهمت: «${step.arg}»" + if (brain.hasKey) "" else "\nأضف مفتاح API من إعدادات Xry حتى أفهم الكلام الحر"
            )
        }
    }

    private val firstTime get() = if (brain.hasKey) "" else "\nأول مرة تأخذ وقتًا لتنزيل ملف اللغة"
    private fun launch(intent: Intent) = startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    private fun global(action: Int) { dismiss(); if (!performGlobalAction(action)) throw UserError("الهاتف ما سمح بهذا الأمر") }
    private fun volume(direction: Int) = getSystemService(AudioManager::class.java)
        .adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)

    // ---- Reading and controlling the screen ----

    private fun root() = rootInActiveWindow ?: throw NotOnScreen("ما أقدر أقرأ هذه الشاشة")

    private fun walk(node: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Unit) {
        if (!node.isVisibleToUser) return
        visit(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, visit) }
    }

    private fun screenText(): String {
        val lines = LinkedHashSet<String>()
        walk(root()) { n -> if (!n.isPassword) n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(lines::add) }
        if (lines.isEmpty()) throw UserError("ما لقيت كتابة بالشاشة. إذا كانت صورة قل «ترجم هذه الصورة»")
        return lines.joinToString("\n")
    }

    private fun field(): AccessibilityNodeInfo {
        val root = root()
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isEditable) return it }
        var found: AccessibilityNodeInfo? = null
        walk(root) { if (found == null && it.isEditable) found = it }
        return found?.also { it.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            ?: throw NotOnScreen("ما لقيت مكان للكتابة. افتح خانة الكتابة أول")
    }

    private fun type(text: String) {
        val field = field()
        val old = if (field.isShowingHintText || field.isPassword) "" else field.text?.toString().orEmpty()
        setText(field, if (old.isBlank()) text else "$old $text")
    }

    private fun setText(field: AccessibilityNodeInfo, text: String) {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) throw UserError("هذا التطبيق ما سمح بالكتابة")
    }

    private fun labels(n: AccessibilityNodeInfo) = listOfNotNull(n.text, n.contentDescription).map { Commands.normalize(it.toString()) }

    private fun click(label: String) {
        val wanted = Commands.normalize(label)
        if (wanted.isEmpty()) throw UserError("شنو أضغط؟")
        var exact: AccessibilityNodeInfo? = null
        var partial: AccessibilityNodeInfo? = null
        walk(root()) { n ->
            val l = labels(n)
            if (exact == null && wanted in l) exact = n
            if (partial == null && l.any { wanted in it }) partial = n
        }
        tap(exact ?: partial ?: throw NotOnScreen("ما لقيت «$label» بالشاشة"))
    }

    private fun send() {
        var found: AccessibilityNodeInfo? = null
        walk(root()) { n -> if (found == null && !n.isEditable && labels(n).any { it in SEND_LABELS }) found = n }
        tap(found ?: throw NotOnScreen("ما لقيت زر الإرسال"))
    }

    private fun tap(node: AccessibilityNodeInfo) {
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            n = n.parent
        }
        val r = Rect().also(node::getBoundsInScreen)
        val path = Path().apply { moveTo(r.exactCenterX().coerceAtLeast(0f), r.exactCenterY().coerceAtLeast(0f)) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(), null, null)
    }

    private fun swipe(down: Boolean, millis: Long, done: ((Boolean) -> Unit)? = null) {
        val m = resources.displayMetrics
        // Drag beside the floating button, never across it.
        val button = (bubble?.layoutParams as? WindowManager.LayoutParams)?.let { it.x + it.width / 2 } ?: 0
        val x = m.widthPixels * if (abs(button - m.widthPixels / 2) < dp(60)) 0.2f else 0.5f
        // Keep the drag above the keyboard when it is open.
        val keyboard = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            ?.let { w -> Rect().also(w::getBoundsInScreen).top } ?: m.heightPixels
        val low = minOf(m.heightPixels * 0.70f, keyboard - dp(24).toFloat())
        val high = low / 2
        val path = Path().apply { moveTo(x, if (down) low else high); lineTo(x, if (down) high else low) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, millis)).build()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { done?.invoke(true) }
            override fun onCancelled(g: GestureDescription?) { done?.invoke(false) }
        }
        if (!dispatchGesture(gesture, callback, main)) done?.invoke(false)
    }

    private fun startAutoScroll() = main.post { scrolling = true; scrollStep() }

    /** Repeats slow drags. Touching the screen cancels the gesture, which also stops the scroll. */
    private fun scrollStep() {
        if (!scrolling) return
        swipe(true, scrollMillis) { ok -> if (ok) scrollStep() else scrolling = false }
    }

    private fun captureScreen(): Bitmap {
        if (Build.VERSION.SDK_INT < 30) throw UserError("ترجمة صورة الشاشة تحتاج أندرويد 11. استخدم «ترجم صورة من المعرض» من تطبيق Xry")
        dismiss()
        main.post { bubble?.visibility = View.INVISIBLE }
        Thread.sleep(350) // Lets the overlay disappear before the capture.
        val future = CompletableFuture<Bitmap>()
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(s: ScreenshotResult) {
                    val hardware = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)
                    val copy = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                    s.hardwareBuffer.close()
                    if (copy != null) future.complete(copy) else future.completeExceptionally(UserError("تعذر تصوير الشاشة"))
                }
                override fun onFailure(code: Int) { future.completeExceptionally(UserError("هذا التطبيق يمنع تصوير الشاشة (رمز $code)")) }
            })
            return future.get(5, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause as? UserError ?: e
        } catch (e: java.util.concurrent.TimeoutException) {
            throw UserError("تعذر تصوير الشاشة")
        } finally {
            main.post { bubble?.visibility = View.VISIBLE }
        }
    }

    private fun speak(text: String) = main.post {
        fun say(t: TextToSpeech) {
            val arabic = text.any { it in '\u0600'..'\u06FF' }
            t.language = if (arabic) Locale("ar") else Locale.ENGLISH
            text.chunked(TextToSpeech.getMaxSpeechInputLength() - 1).forEachIndexed { i, part ->
                t.speak(part, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "xry$i")
            }
        }
        tts?.let { say(it); return@post }
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) tts?.let(::say) else { tts = null; toast("خدمة نطق النص غير متوفرة") }
        }
    }

    // ---- Overlay ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun params(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT
    )

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val view = ImageView(this).apply { setImageResource(R.drawable.ic_mic); alpha = 0.9f; contentDescription = "Xry" }
        val p = params(dp(56), dp(56)).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = resources.displayMetrics.widthPixels - dp(64)
            y = resources.displayMetrics.heightPixels / 2
        }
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
        view.setOnClickListener { onBubble() }
        overlay.addView(view, p)
        bubble = view
    }

    private fun onBubble() {
        val busy = scrolling || tts?.isSpeaking == true
        scrolling = false
        tts?.stop()
        when {
            busy -> toast("وقفت")
            listener.active -> { listener.cancel(); closePanel() }
            else -> { show("🎤 أسمعك…"); listener.start() }
        }
    }

    private fun closePanel() {
        main.removeCallbacks(hidePanel)
        panel?.let { overlay.removeView(it) }
        panel = null
    }

    private fun dismiss() { main.post { closePanel() } }
    private fun show(text: String) { main.post { openPanel(null, text) } }
    private fun toast(text: String) { main.post { openPanel(null, text); main.postDelayed(hidePanel, 3000) } }
    private fun result(title: String, text: String) { main.post { openPanel(title, text) } }

    /** With a [title] the panel stays open and offers copy and read-aloud buttons. */
    private fun openPanel(title: String?, text: String) {
        closePanel()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = GradientDrawable().apply { setColor(Color.parseColor("#F21A1F2E")); cornerRadius = dp(20).toFloat() }
        }
        val body = TextView(this).apply {
            this.text = text; textSize = 17f; setTextColor(Color.WHITE); textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }
        if (title == null) box.addView(body) else {
            box.addView(TextView(this).apply { this.text = title; textSize = 14f; setTextColor(Color.parseColor("#9AA7FF")) })
            val scroll = ScrollView(this).apply { addView(body) }
            box.addView(scroll, LinearLayout.LayoutParams(-1, if (text.length > 400) resources.displayMetrics.heightPixels / 3 else -2))
            val row = LinearLayout(this)
            fun button(label: String, action: () -> Unit) = row.addView(
                Button(this).apply { this.text = label; setTextColor(Color.WHITE); background = null; setOnClickListener { action() } },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            button("نسخ") { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Xry", text)); closePanel() }
            button("اقرأ") { speak(text) }
            button("إغلاق") { tts?.stop(); closePanel() }
            box.addView(row)
        }
        val p = params(resources.displayMetrics.widthPixels - dp(24), -2).apply { gravity = Gravity.TOP; y = dp(48) }
        overlay.addView(box, p)
        panel = box
    }

    companion object {
        /** The running service, or null while the user has it turned off. */
        @Volatile var instance: XryService? = null
            private set
        private val SEND_LABELS = setOf("ارسال", "ارسل", "send", "send message", "ارسال رساله", "نشر", "post")
    }
}

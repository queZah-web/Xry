package com.xry.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** One spoken command at a time. Use from the main thread. */
class Listener(
    private val context: Context,
    private val onText: (text: String, final: Boolean) -> Unit,
    private val onError: (String) -> Unit,
) : RecognitionListener {
    private var recognizer: SpeechRecognizer? = null
    var active = false
        private set

    fun start() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return onError("اسمح باستخدام المايكروفون من تطبيق Xry")
        if (!SpeechRecognizer.isRecognitionAvailable(context))
            return onError("خدمة التعرف على الصوت غير موجودة. ثبّت أو حدّث تطبيق Google")
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also {
            it.setRecognitionListener(this)
            recognizer = it
        }
        active = true
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-IQ")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        )
    }

    fun cancel() { active = false; recognizer?.cancel() }
    fun destroy() { active = false; recognizer?.destroy(); recognizer = null }

    private fun text(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

    override fun onPartialResults(b: Bundle?) { text(b).let { if (active && it.isNotEmpty()) onText(it, false) } }
    override fun onResults(b: Bundle?) {
        if (!active) return
        active = false
        text(b).let { if (it.isEmpty()) onError("ما سمعتك، حاول مرة ثانية") else onText(it, true) }
    }

    override fun onError(error: Int) {
        if (!active) return
        active = false
        onError(when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ما سمعتك، حاول مرة ثانية"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "التعرف على الصوت يحتاج إنترنت"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "اسمح باستخدام المايكروفون لـ Xry ولتطبيق Google"
            else -> "تعذر الاستماع (رمز $error). حاول مرة ثانية"
        })
    }

    override fun onReadyForSpeech(p: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(v: Float) {}
    override fun onBufferReceived(b: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(t: Int, b: Bundle?) {}
}

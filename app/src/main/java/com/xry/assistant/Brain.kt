package com.xry.assistant

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.util.Base64
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.NotFoundException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.MlKitException
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** An error whose message is ready to show to the user. */
open class UserError(message: String) : Exception(message)

/** Text and image work: Claude when an API key is saved, on-device otherwise. Call from a background thread. */
class Brain(private val context: Context) {
    private val prefs = Prefs(context)
    private var client: Pair<String, AnthropicClient>? = null

    val hasKey get() = prefs.apiKey.isNotEmpty()

    fun summarize(text: String): String =
        if (hasKey) ask("لخص النص الموجود بين وسمي <text> بالعربية بنقاط قصيرة وواضحة. اكتب الملخص فقط.", wrap(text))
        else Summarizer.summarize(text)

    fun translate(text: String, lang: String): String {
        if (hasKey) return ask("ترجم النص الموجود بين وسمي <text> إلى ${target(text, lang)}. اكتب الترجمة فقط.", wrap(text))
        return offlineTranslate(text, lang)
    }

    fun translateImage(image: Bitmap, lang: String): String {
        if (hasKey) return ask(
            "اقرأ كل النص الظاهر في الصورة وترجمه إلى ${name(lang.ifEmpty { "ar" })} مع الحفاظ على ترتيبه. " +
                "اكتب الترجمة فقط، وإن لم يوجد نص فقل ذلك.",
            "ترجم هذه الصورة", image
        )
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val text = try {
            await(recognizer.process(InputImage.fromBitmap(image, 0)), 30).text
        } finally {
            recognizer.close()
        }
        if (text.isBlank()) throw UserError("ما لقيت كتابة بالصورة. الوضع المجاني يقرأ الحروف اللاتينية فقط (إنجليزي، تركي، فرنسي...)")
        return offlineTranslate(text, lang)
    }

    fun answer(question: String): String = ask("أنت مساعد صوتي. أجب بالعربية بإيجاز وبدون مقدمات.", question)

    /** Turns free speech into steps. Only the user's own words are sent, never screen content. */
    fun plan(command: String): List<Step> {
        val json = JSONObject(ask(PLAN_PROMPT, command, schema = true))
        val steps = json.getJSONArray("steps")
        return (0 until steps.length()).map { i ->
            val s = steps.getJSONObject(i)
            Step(Action.valueOf(s.getString("action")), s.getString("arg"), s.getString("lang"))
        }
    }

    private fun wrap(text: String) = "<text>\n$text\n</text>"
    private fun isArabic(text: String) = text.count { it in '\u0600'..'\u06FF' } * 2 > text.count { it.isLetter() }
    private fun name(code: String) = Locale(code).getDisplayLanguage(Locale("ar"))
    private fun target(text: String, lang: String) = name(lang.ifEmpty { if (isArabic(text)) "en" else "ar" })

    private fun claude(): AnthropicClient {
        val key = prefs.apiKey
        client?.let { if (it.first == key) return it.second }
        return AnthropicOkHttpClient.builder().apiKey(key).build().also { client = key to it }
    }

    private fun ask(system: String, user: String, image: Bitmap? = null, schema: Boolean = false): String {
        if (!hasKey) throw UserError("هذا يحتاج مفتاح API. أضفه من إعدادات Xry")
        val content = buildList {
            if (image != null) add(BetaContentBlockParam.ofImage(BetaImageBlockParam.builder().source(
                BetaBase64ImageSource.builder().mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG).data(jpeg(image)).build()
            ).build()))
            add(BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(user).build()))
        }
        val output = BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW) // Low effort keeps voice replies fast.
        if (schema) output.format(BetaJsonOutputFormat.builder().schema(planSchema()).build())
        val params = MessageCreateParams.builder()
            .model(prefs.model).maxTokens(16000L).system(system)
            .outputConfig(output.build())
            .addUserMessageOfContentBlockParams(content)
            .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault()
            .build()
        val message = try {
            claude().beta().messages().create(params)
        } catch (e: UnauthorizedException) {
            throw UserError("مفتاح API غير صحيح. راجعه من الإعدادات")
        } catch (e: NotFoundException) {
            throw UserError("اسم الموديل غير صحيح: ${prefs.model}")
        } catch (e: RateLimitException) {
            throw UserError("وصلت حد الاستخدام. انتظر قليلًا وحاول مرة ثانية")
        } catch (e: AnthropicServiceException) {
            throw UserError("خطأ من خدمة الذكاء (${e.statusCode()}): ${e.message}")
        } catch (e: AnthropicIoException) {
            throw UserError("ماكو اتصال بالإنترنت")
        }
        when (val stop = message.stopReason().orElse(null)) {
            BetaStopReason.END_TURN -> {}
            BetaStopReason.REFUSAL -> throw UserError("الذكاء رفض هذا الطلب")
            BetaStopReason.MAX_TOKENS -> throw UserError("النص طويل جدًا. جرّب جزءًا أقصر")
            else -> throw UserError("الرد ما اكتمل ($stop). حاول مرة ثانية")
        }
        return message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("").trim()
    }

    private fun planSchema(): BetaJsonOutputFormat.Schema {
        val string = mapOf("type" to "string")
        val step = mapOf(
            "type" to "object", "additionalProperties" to false, "required" to listOf("action", "arg", "lang"),
            "properties" to mapOf(
                "action" to mapOf("type" to "string", "enum" to Action.entries.map { it.name }), "arg" to string, "lang" to string
            )
        )
        return BetaJsonOutputFormat.Schema.builder()
            .putAdditionalProperty("type", JsonValue.from("object"))
            .putAdditionalProperty("additionalProperties", JsonValue.from(false))
            .putAdditionalProperty("required", JsonValue.from(listOf("steps")))
            .putAdditionalProperty("properties", JsonValue.from(mapOf("steps" to mapOf("type" to "array", "items" to step))))
            .build()
    }

    private fun jpeg(image: Bitmap): String {
        val scale = minOf(1f, 1568f / maxOf(image.width, image.height))
        val small = if (scale < 1f) Bitmap.createScaledBitmap(
            image, (image.width * scale).toInt().coerceAtLeast(1), (image.height * scale).toInt().coerceAtLeast(1), true
        ) else image
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 88, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun offlineTranslate(text: String, lang: String): String {
        val identifier = LanguageIdentification.getClient()
        val detected = try { await(identifier.identifyLanguage(text), 20) } finally { identifier.close() }
        val source = TranslateLanguage.fromLanguageTag(detected)
            ?: if (isArabic(text)) TranslateLanguage.ARABIC else TranslateLanguage.ENGLISH
        val wanted = lang.ifEmpty { if (source == TranslateLanguage.ARABIC) "en" else "ar" }
        val target = TranslateLanguage.fromLanguageTag(wanted)
            ?: throw UserError("الترجمة إلى ${name(wanted)} غير متوفرة بالوضع المجاني. تحتاج مفتاح API")
        if (source == target) return text
        val translator = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build()
        )
        return try {
            requireModels(source, target)
            await(translator.downloadModelIfNeeded(), 90)
            text.lines().joinToString("\n") { if (it.isBlank()) "" else await(translator.translate(it), 30) }
        } finally {
            translator.close()
        }
    }

    /** ML Kit waits for a connection instead of failing, which would block every later command. */
    private fun requireModels(vararg languages: String) {
        val manager = RemoteModelManager.getInstance()
        val ready = languages.all { await(manager.isModelDownloaded(TranslateRemoteModel.Builder(it).build()), 10) }
        if (!ready && context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
            throw UserError("أول ترجمة تحتاج إنترنت لتنزيل ملف اللغة")
    }

    private fun <T> await(task: Task<T>, seconds: Long): T = try {
        Tasks.await(task, seconds, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        throw UserError("العملية أخذت وقتًا طويلًا. تأكد من الإنترنت وحاول مرة ثانية")
    } catch (e: ExecutionException) {
        val code = (e.cause as? MlKitException)?.errorCode
        if (code == MlKitException.NETWORK_ISSUE || code == MlKitException.UNAVAILABLE)
            throw UserError("أول ترجمة تحتاج إنترنت لتنزيل ملف اللغة")
        throw UserError("صار خطأ: ${e.cause?.message}")
    }

    private companion object {
        const val PLAN_PROMPT = """You convert a spoken phone command (often Iraqi Arabic, possibly mis-transcribed) into ordered steps.
Each step has action, arg and lang. Use an empty string when arg or lang does not apply. lang is an ISO 639-1 target language.
OPEN: arg = app name as spoken. TYPE: arg = exact text to type in the focused field. CLEAR: empty the field.
CLICK: arg = visible label of the button. SEND: press the send button. SEARCH: arg = web query.
SCROLL_DOWN, SCROLL_UP: one swipe. AUTO_SCROLL: slow continuous scroll. FASTER, SLOWER: its speed. STOP: stop it.
BACK, HOME, RECENTS, NOTIFICATIONS, VOLUME_UP, VOLUME_DOWN, SCREENSHOT: system actions.
SUMMARIZE, TRANSLATE, READ: arg = the given text, or empty for what is on screen. TRANSLATE_IMAGE: translate the image on screen.
ASK: arg = a general question to answer. UNKNOWN: the phone cannot do it with these actions.
Only include steps the user asked for. Never add SEND unless they asked to send."""
    }
}

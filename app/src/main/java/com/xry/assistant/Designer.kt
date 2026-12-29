package com.xry.assistant

import com.caverock.androidsvg.SVGParseException
import com.caverock.androidsvg.SVG
import android.graphics.RectF
import android.graphics.Color
import android.graphics.Canvas
import android.content.Context
import android.graphics.Bitmap
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.NotFoundException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.MessageCreateParams

/** An error whose message is ready to show to the user. */
class UserError(message: String) : Exception(message)

/** Has Claude compose an original picture. Needs the user's API key. Call from a background thread. */
class Designer(context: Context) {
    private val prefs = Prefs(context)

    fun design(subject: String): Bitmap {
        val client = AnthropicOkHttpClient.builder().apiKey(prefs.apiKey).build()
        val params = MessageCreateParams.builder().model(prefs.model).maxTokens(16000L).system(PROMPT)
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.MEDIUM).build())
            .addUserMessage(subject)
            .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault()
            .build()
        val message = try {
            client.beta().messages().create(params)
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
        } finally {
            client.close()
        }
        when (val stop = message.stopReason().orElse(null)) {
            BetaStopReason.END_TURN -> {}
            BetaStopReason.REFUSAL -> throw UserError("الذكاء رفض هذا الطلب")
            else -> throw UserError("الرسمة ما اكتملت ($stop). حاول مرة ثانية")
        }
        val text = message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
        val start = text.indexOf("<svg"); val end = text.lastIndexOf("</svg>")
        if (start < 0 || end < start) throw UserError("الذكاء ما أعطى رسمة. حاول مرة ثانية")
        return render(text.substring(start, end + 6), 1200)
    }

    private fun render(source: String, size: Int): Bitmap = try {
        val svg = SVG.getFromString(source)
        svg.setDocumentWidth("100%"); svg.setDocumentHeight("100%")
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply { drawColor(Color.WHITE); svg.renderToCanvas(this, RectF(0f, 0f, size.toFloat(), size.toFloat())) }
        }
    } catch (e: SVGParseException) {
        throw UserError("الرسمة وصلت ناقصة. حاول مرة ثانية")
    }

    private companion object {
        const val PROMPT = """You are a master illustrator. Draw what the user names (usually in Arabic) as one polished SVG picture.
It will be redrawn stroke by stroke by a robot pen, so composition and clear shapes matter.
- Use viewBox="0 0 1000 1000" on a plain white background, with the subject large and centred.
- Build it from smooth bezier paths with accurate anatomy and proportions, never crude circles and boxes.
- Give shapes solid fills with two or three tones for light and shadow, and dark outlines 6 to 10 units wide.
- Include the details that make the subject recognisable and expressive.
- Use only path, circle, ellipse, line, polygon, polyline and g, with presentation attributes. No text, gradients, filters, images, style blocks or scripts.
Reply with the SVG only."""
    }
}

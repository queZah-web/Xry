package com.xry.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.hypot

/** Understands pictures on the phone itself; nothing is uploaded. Call from a background thread. */
class Vision(private val context: Context) {

    /** How much each pixel belongs to a face, 0..1, or null when there is none. */
    fun faces(picture: Bitmap): FloatArray? {
        val options = FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE).setMinFaceSize(0.06f).build()
        val boxes = try {
            FaceDetection.getClient(options).use { Tasks.await(it.process(InputImage.fromBitmap(picture, 0)), 15, TimeUnit.SECONDS) }.map { it.boundingBox }
        } catch (e: ExecutionException) {
            Log.w("Xry", "Face detection failed", e); return null
        } catch (e: TimeoutException) {
            return null
        }
        if (boxes.isEmpty()) return null
        fun near(b: Rect, x: Int, y: Int): Float {
            // Full strength over the face, fading out just beyond it.
            val d = hypot((x - b.exactCenterX()) / (b.width() * 0.6f), (y - b.exactCenterY()) / (b.height() * 0.65f))
            return ((1.25f - d) / 0.25f).coerceIn(0f, 1f)
        }
        return FloatArray(picture.width * picture.height) { i -> boxes.maxOf { near(it, i % picture.width, i / picture.width) } }
    }

    /** How much each pixel belongs to the main subject, 0..1. */
    fun subject(picture: Bitmap): FloatArray {
        val image = InputImage.fromBitmap(picture, 0)
        val general = SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build())
        try {
            val buffer = Tasks.await(general.process(image), 15, TimeUnit.SECONDS).foregroundConfidenceMask
            if (buffer != null) return FloatArray(picture.width * picture.height).also { buffer.rewind(); buffer.get(it) }
        } catch (e: ExecutionException) {
            Log.i("Xry", "Subject model not ready: ${e.cause?.message}")
            // Fetched by Google Play services in the background, ready for next time.
            ModuleInstall.getClient(context).installModules(ModuleInstallRequest.newBuilder().addApi(general).build())
        } catch (e: TimeoutException) {
            // Fall through to the people-only model.
        } finally {
            general.close()
        }
        val mask = try {
            Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build())
                .use { Tasks.await(it.process(image), 15, TimeUnit.SECONDS) }
        } catch (e: ExecutionException) {
            throw UserError("ما قدرت أقص الخلفية لهذه الصورة")
        } catch (e: TimeoutException) {
            throw UserError("قص الخلفية طوّل. حاول مرة ثانية")
        }
        val buffer = mask.buffer.apply { rewind() }.asFloatBuffer()
        val out = FloatArray(mask.width * mask.height).also { buffer.get(it) }
        if (out.count { it > 0.5f } < out.size / 40) throw UserError("أداة قص الأشياء تتحمّل الآن من Google. جرّب بعد دقيقة، أو استخدم القص اليدوي")
        return out
    }
}

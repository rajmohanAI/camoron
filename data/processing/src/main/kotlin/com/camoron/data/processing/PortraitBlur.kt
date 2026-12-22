package com.camoron.data.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import com.camoron.core.common.DiagnosticLog
import com.camoron.core.common.timed
import com.camoron.domain.model.ImagePoint
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Portrait: keeps the subject of a photo sharp and blurs what is behind it, as a wide-aperture
 * lens would. An on-device model (MediaPipe's selfie multiclass segmenter, Apache 2.0) finds
 * people; when there are none, ML Kit's subject segmenter finds the main object instead (a
 * bottle, a cup, a pet). [PortraitMath] snaps the mask to the photo's edges and blurs the
 * background without the subject's colours bleeding into it.
 */
@Singleton
class PortraitBlur @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private var interpreter: Interpreter? = null
    private var failed = false
    private var subjectSegmenter: SubjectSegmenter? = null
    private var subjectsFailed = false
    private var previewFailed = false

    /**
     * Blurs the background of [bitmap] (mutable ARGB_8888) in place. [rotationDegrees] turns its
     * pixels upright, as the model expects people the right way up. Returns false, leaving the
     * photo as it was, when nobody is in it or the model couldn't run. [strength] scales the blur:
     * 1 is about an f/1.8 lens, 2 twice as soft, 0.25 barely softened. [focus] is where the user
     * tapped, from 0 to 1 across the upright photo: the subject there is kept sharp. Blocking.
     */
    @Synchronized
    fun blur(bitmap: Bitmap, rotationDegrees: Int, strength: Float = 1f, focus: ImagePoint? = null): Boolean {
        if (failed) return false
        return try {
            DiagnosticLog.timed(TAG, "Portrait blur of ${bitmap.width}x${bitmap.height}") { run(bitmap, rotationDegrees, strength, focus) }
        } catch (e: OutOfMemoryError) {
            DiagnosticLog.record(TAG, "Not enough memory for the portrait blur", e)
            false
        } catch (e: Exception) {
            // A model problem must never cost the photo; stop trying for this session.
            DiagnosticLog.record(TAG, "Portrait blur failed; turning it off", e)
            failed = true
            runCatching { interpreter?.close() }
            interpreter = null
            false
        }
    }

    /**
     * The subject of a live viewfinder frame, for Portrait's live look: [pixels] ([width]×[height]
     * ARGB, already upright) come back as a mask of the same size (1 keep sharp, 0 blur), snapped
     * to the frame's edges. Null when there is nothing to keep sharp or the models can't run.
     * [focus] is where the user tapped (0 to 1 across the frame). Blocking and the slow half of the
     * live look; meant for small frames (a few hundred pixels across).
     */
    @Synchronized
    fun previewSubject(pixels: IntArray, width: Int, height: Int, focus: ImagePoint? = null): FloatArray? {
        if (failed || previewFailed || width <= 0 || height <= 0 || pixels.size < width * height) return null
        return try {
            val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            val probability = keepMask(bitmap, 0, focus, quiet = true)
            bitmap.recycle()
            if (probability == null) return null
            val guide = FloatArray(width * height)
            for (i in guide.indices) {
                val c = pixels[i]
                guide[i] = (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f
            }
            PortraitMath.refineMask(probability, MODEL_SIZE, guide, width, height)
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            // Only the live look is lost; photos still get their blur.
            DiagnosticLog.record(TAG, "Portrait preview failed; turning the live blur off", e)
            previewFailed = true
            null
        }
    }

    /**
     * What to keep sharp, on a [MODEL_SIZE]² grid laid over [bitmap] as stored: one subject, never
     * scattered patches. With a tap ([focus], upright), the person or object under it; otherwise
     * the people if there are any, else the main object. Null when nothing clear is found.
     */
    private fun keepMask(bitmap: Bitmap, rotationDegrees: Int, focus: ImagePoint?, quiet: Boolean = false): FloatArray? {
        val seed = focus?.let { PortraitMath.cellAt(it.x, it.y, MODEL_SIZE) }
        val people = segment(bitmap, rotationDegrees)
        val hasPeople = PortraitMath.coverage(people) >= MIN_COVERAGE
        val onPerson = seed != null && people[seed] > 0.5f
        var what = "the person"
        val upright = if (hasPeople && (seed == null || onPerson)) {
            // Objects that the "person" is part of (a statue) or holds come along with it.
            val merged = subjects(bitmap, rotationDegrees)?.let { PortraitMath.withOverlapping(people, it) } ?: people
            if (merged !== people) what = "the person and what goes with it"
            PortraitMath.isolate(merged, MODEL_SIZE, seed)
        } else {
            val objects = subjects(bitmap, rotationDegrees)
            val pick = objects?.let { PortraitMath.pickSubject(it, MODEL_SIZE, seed) }
            when {
                objects != null && pick != null -> PortraitMath.isolate(objects[pick], MODEL_SIZE, seed).also { what = "the object" }
                // Tapped where no object was found: the people, if any, rather than nothing.
                hasPeople -> PortraitMath.isolate(people, MODEL_SIZE)
                else -> null
            }
        }
        val coverage = upright?.let { PortraitMath.coverage(it) } ?: 0f
        if (upright == null || coverage < MIN_COVERAGE || coverage > MAX_COVERAGE) {
            if (!quiet) DiagnosticLog.info(TAG, "Nothing clear to keep sharp for portrait (%.1f%% of the frame); kept as taken".format(coverage * 100))
            return null
        }
        if (!quiet) DiagnosticLog.info(TAG, "Keeping $what sharp (%.1f%% of the frame%s)".format(coverage * 100, if (seed != null) ", where tapped" else ""))
        // Back from upright to the way the pixels are stored.
        return PortraitMath.rotateSquare(upright, MODEL_SIZE, -rotationDegrees)
    }

    /**
     * ML Kit's objects in [bitmap], each as its own confidence grid, upright, on the same grid as
     * [segment]. Null if the segmenter isn't available (its model is fetched by Play services) or
     * fails; that only turns off objects, never Portrait for people.
     */
    private fun subjects(bitmap: Bitmap, rotationDegrees: Int): List<FloatArray>? {
        if (subjectsFailed) return null
        return try {
            val upright = uprightSquare(bitmap, rotationDegrees)
            val client = subjectSegmenter ?: SubjectSegmentation.getClient(
                SubjectSegmenterOptions.Builder()
                    .enableMultipleSubjects(SubjectSegmenterOptions.SubjectResultOptions.Builder().enableConfidenceMask().build())
                    .build(),
            ).also { subjectSegmenter = it }
            val result = Tasks.await(client.process(InputImage.fromBitmap(upright, 0)), SUBJECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            upright.recycle()
            result.subjects.mapNotNull { subject ->
                val buffer = subject.confidenceMask ?: return@mapNotNull null
                val w = subject.width
                val h = subject.height
                if (w <= 0 || h <= 0) return@mapNotNull null
                buffer.rewind()
                if (buffer.remaining() < w * h) return@mapNotNull null
                val values = FloatArray(w * h)
                buffer.get(values)
                val grid = FloatArray(MODEL_SIZE * MODEL_SIZE)
                for (y in 0 until h) for (x in 0 until w) {
                    val gx = subject.startX + x
                    val gy = subject.startY + y
                    if (gx in 0 until MODEL_SIZE && gy in 0 until MODEL_SIZE) grid[gy * MODEL_SIZE + gx] = values[y * w + x]
                }
                grid
            }
        } catch (e: Exception) {
            DiagnosticLog.record(TAG, "Object finder unavailable; Portrait keeps people only", e)
            subjectsFailed = true
            null
        }
    }

    private fun run(bitmap: Bitmap, rotationDegrees: Int, strength: Float, focus: ImagePoint?): Boolean {
        val probability = keepMask(bitmap, rotationDegrees, focus) ?: return false
        val width = bitmap.width
        val height = bitmap.height
        // The edge is worked out finer than the blur: a blurred background hides its working
        // size, the subject's outline doesn't.
        val (mw, mh) = workSize(width, height, MASK_SIZE)
        val maskPixels = scaledPixels(bitmap, mw, mh)
        val maskGuide = FloatArray(mw * mh)
        split(maskPixels, maskGuide, null)
        val mask = PortraitMath.refineMask(probability, MODEL_SIZE, maskGuide, mw, mh)

        val (ww, wh) = workSize(width, height, WORK_SIZE)
        val pixels = scaledPixels(bitmap, ww, wh)
        val planes = Array(3) { FloatArray(ww * wh) }
        split(pixels, null, planes)
        val weights = FloatArray(ww * wh) { i ->
            PortraitMath.bilinear(mask, mw, mh, (i % ww + 0.5f) * mw / ww - 0.5f, (i / ww + 0.5f) * mh / wh - 0.5f)
        }
        val radius = max(1, (max(ww, wh) * BLUR_RADIUS * strength).roundToInt())
        val blurred = PortraitMath.blurBackground(planes, weights, ww, wh, radius)
        composite(bitmap, mask, mw, mh, blurred, ww, wh)
        return true
    }

    /** [width]×[height] scaled so its long side is at most [longSide]. */
    private fun workSize(width: Int, height: Int, longSide: Int): Pair<Int, Int> {
        val scale = (longSide.toFloat() / max(width, height)).coerceAtMost(1f)
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }

    private fun scaledPixels(bitmap: Bitmap, w: Int, h: Int): IntArray {
        val work = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        work.getPixels(pixels, 0, w, 0, 0, w, h)
        if (work !== bitmap) work.recycle()
        return pixels
    }

    /** Brightness [guide] and linear colour [planes] of [pixels] (either may be skipped), for the mask and the blur. */
    private fun split(pixels: IntArray, guide: FloatArray?, planes: Array<FloatArray>?) {
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            if (guide != null) guide[i] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            if (planes != null) {
                planes[0][i] = PortraitMath.toLinear(r)
                planes[1][i] = PortraitMath.toLinear(g)
                planes[2][i] = PortraitMath.toLinear(b)
            }
        }
    }

    /** [bitmap] squeezed to a new [MODEL_SIZE]² bitmap and turned upright. */
    private fun uprightSquare(bitmap: Bitmap, rotationDegrees: Int): Bitmap {
        val scaled = Bitmap.createScaledBitmap(bitmap, MODEL_SIZE, MODEL_SIZE, true)
        val upright = if (rotationDegrees % 360 == 0) {
            if (scaled === bitmap) scaled.copy(Bitmap.Config.ARGB_8888, false) else scaled
        } else {
            Bitmap.createBitmap(scaled, 0, 0, MODEL_SIZE, MODEL_SIZE, Matrix().apply { postRotate(rotationDegrees.toFloat()) }, true)
        }
        if (upright !== scaled && scaled !== bitmap) scaled.recycle()
        return upright
    }

    /** The model's person probability on a [MODEL_SIZE]² grid over [bitmap] turned upright. */
    private fun segment(bitmap: Bitmap, rotationDegrees: Int): FloatArray {
        val upright = uprightSquare(bitmap, rotationDegrees)
        val pixels = IntArray(MODEL_SIZE * MODEL_SIZE)
        upright.getPixels(pixels, 0, MODEL_SIZE, 0, 0, MODEL_SIZE, MODEL_SIZE)
        upright.recycle()

        val input = ByteBuffer.allocateDirect(pixels.size * 3 * 4).order(ByteOrder.nativeOrder())
        for (c in pixels) {
            input.putFloat(((c shr 16) and 0xFF) / 127.5f - 1f)
            input.putFloat(((c shr 8) and 0xFF) / 127.5f - 1f)
            input.putFloat((c and 0xFF) / 127.5f - 1f)
        }
        input.rewind()
        val output = ByteBuffer.allocateDirect(pixels.size * CLASSES * 4).order(ByteOrder.nativeOrder())
        interpreter().run(input, output)
        output.rewind()
        val logits = FloatArray(pixels.size * CLASSES)
        output.asFloatBuffer().get(logits)
        return PortraitMath.personProbability(logits, pixels.size, CLASSES)
    }

    /**
     * Lays the blurred background ([ww]×[wh]) under the sharp subject at full resolution, row by
     * row, through the finer [mask] ([mw]×[mh]).
     */
    private fun composite(bitmap: Bitmap, mask: FloatArray, mw: Int, mh: Int, blurred: Array<FloatArray>, ww: Int, wh: Int) {
        val width = bitmap.width
        val height = bitmap.height
        // Where each output column falls in the mask and in the blurred background.
        val mx = FloatArray(width) { ((it + 0.5f) * mw / width - 0.5f).coerceIn(0f, (mw - 1).toFloat()) }
        val sx = FloatArray(width) { ((it + 0.5f) * ww / width - 0.5f).coerceIn(0f, (ww - 1).toFloat()) }
        val row = IntArray(width)
        for (y in 0 until height) {
            val my = (y + 0.5f) * mh / height - 0.5f
            val wy = (y + 0.5f) * wh / height - 0.5f
            bitmap.getPixels(row, 0, width, 0, y, width, 1)
            var changed = false
            for (x in 0 until width) {
                val m = PortraitMath.bilinear(mask, mw, mh, mx[x], my)
                if (m >= KEEP) continue
                val c = row[x]
                val keep = m.coerceAtLeast(0f)
                val r = PortraitMath.toLinear((c shr 16) and 0xFF) * keep + PortraitMath.bilinear(blurred[0], ww, wh, sx[x], wy) * (1 - keep)
                val g = PortraitMath.toLinear((c shr 8) and 0xFF) * keep + PortraitMath.bilinear(blurred[1], ww, wh, sx[x], wy) * (1 - keep)
                val b = PortraitMath.toLinear(c and 0xFF) * keep + PortraitMath.bilinear(blurred[2], ww, wh, sx[x], wy) * (1 - keep)
                row[x] = (c and 0xFF000000.toInt()) or (PortraitMath.toSrgb(r) shl 16) or (PortraitMath.toSrgb(g) shl 8) or PortraitMath.toSrgb(b)
                changed = true
            }
            if (changed) bitmap.setPixels(row, 0, width, 0, y, width, 1)
        }
    }

    private fun interpreter(): Interpreter = interpreter ?: run {
        val model = context.assets.openFd(MODEL).use { fd ->
            FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
        Interpreter(model, Interpreter.Options().setNumThreads(CPU_THREADS)).also { interpreter = it }
    }

    private companion object {
        const val TAG = "PortraitBlur"
        const val MODEL = "selfie_multiclass.tflite"
        const val MODEL_SIZE = 256
        const val CLASSES = 6
        const val CPU_THREADS = 4
        /** Long side of the image the blur is worked out on. */
        const val WORK_SIZE = 1024
        /** Long side of the image the subject's edge is worked out on: finer, as the edge shows. */
        const val MASK_SIZE = 1536
        /** Blur radius as a fraction of the photo's long side, roughly an f/1.8 portrait lens. */
        const val BLUR_RADIUS = 0.012f
        const val MIN_COVERAGE = 0.01f
        /** A subject filling nearly the whole frame is the scene itself, with nothing behind it to blur. */
        const val MAX_COVERAGE = 0.92f
        const val SUBJECT_TIMEOUT_SECONDS = 5L
        /** Mask values from here up count as fully sharp, and the pixel is left untouched. */
        const val KEEP = 0.998f
    }
}

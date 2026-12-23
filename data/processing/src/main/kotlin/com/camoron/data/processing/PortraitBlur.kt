package com.camoron.data.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import com.camoron.core.common.DiagnosticLog
import com.camoron.core.common.timed
import com.camoron.domain.model.ImagePoint
import com.camoron.domain.portrait.PortraitFrame
import dagger.hilt.android.qualifiers.ApplicationContext
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Portrait: keeps the subject sharp and blurs what is behind it, as a wide-aperture lens would,
 * for the photo and, frame by frame, for the viewfinder. Two of Google's on-device MediaPipe
 * models (Apache 2.0) find the subject:
 *
 * - Magic Touch, the tap-to-select model, picks out whatever object is at a point: the tap, else
 *   the face, else the middle of the frame. It handles people, statues, keyboards and food alike.
 * - The selfie multiclass model adds the person's hair and clothes edges, but only when it is sure
 *   there is a face: on its own it also calls burgers, fruit and cats "people" (tested Dec 2026).
 *
 * [PortraitMath] snaps the cutout to the picture's edges and blurs the background without the
 * subject's colours bleeding into it. The viewfinder ([previewFrame]) does all of it on each
 * frame's own pixels, so the cutout always matches the picture shown.
 */
@Singleton
class PortraitBlur @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private var people: Interpreter? = null
    private var touch: Interpreter? = null
    private var failed = false
    private var previewFailed = false

    /**
     * Blurs the background of [bitmap] (mutable ARGB_8888) in place. [rotationDegrees] turns its
     * pixels upright, as the models expect. Returns false, leaving the photo as it was, when
     * there is nothing clear to keep sharp or the models couldn't run. [strength] scales the blur:
     * 1 is about an f/1.8 lens, 2 twice as soft, 0.25 barely softened. [focus] is where the user
     * tapped, from 0 to 1 across the upright photo: the subject there is kept sharp. Blocking.
     */
    @Synchronized
    fun blur(bitmap: Bitmap, rotationDegrees: Int, strength: Float = 1f, focus: ImagePoint? = null): Boolean {
        if (failed) return false
        return try {
            DiagnosticLog.timed(TAG, "Portrait blur of ${bitmap.width}x${bitmap.height}") {
                val keep = keepMask(bitmap, rotationDegrees, focus) ?: return@timed false
                apply(bitmap, keep, strength)
                true
            }
        } catch (e: OutOfMemoryError) {
            DiagnosticLog.record(TAG, "Not enough memory for the portrait blur", e)
            false
        } catch (e: Exception) {
            // A model problem must never cost the photo; stop trying for this session.
            DiagnosticLog.record(TAG, "Portrait blur failed; turning it off", e)
            failed = true
            release()
            false
        }
    }

    /**
     * One finished frame of Portrait's live viewfinder: [pixels] ([width]×[height] ARGB, upright,
     * as on screen) come back with the subject sharp and the background blurred, worked out from
     * these very pixels, so the cutout always matches the picture shown (frame-locked). The same
     * steps as the photo, only smaller. Null when there is nothing clear to keep sharp or the
     * models can't run. [focus] is where the user tapped (0 to 1 across the frame). Blocking.
     *
     * Before Dec 2026 the viewfinder cut the subject from an older frame than the one on screen
     * and tried to follow the movement in between; with a phone in the hand the cutout landed
     * beside the subject (Raja's samples, 22 and 23 Dec 2026).
     */
    @Synchronized
    fun previewFrame(pixels: IntArray, width: Int, height: Int, focus: ImagePoint?, strength: Float): PortraitFrame? {
        if (failed || previewFailed || width <= 0 || height <= 0 || pixels.size < width * height) return null
        var bitmap: Bitmap? = null
        return try {
            val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap = it }
            frame.setPixels(pixels, 0, width, 0, 0, width, height)
            val keep = keepMask(frame, 0, focus, quiet = true) ?: return null
            val (out, coverage) = PortraitMath.finishFrame(pixels, width, height, keep, MODEL_SIZE, strength)
            PortraitFrame(out, coverage)
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            // Only the live look is lost; photos still get their blur.
            DiagnosticLog.record(TAG, "Portrait preview failed; turning the live blur off", e)
            previewFailed = true
            null
        } finally {
            bitmap?.recycle()
        }
    }

    /**
     * What to keep sharp, on a [MODEL_SIZE]² grid laid over [bitmap] as stored: one subject, never
     * scattered patches; see [PortraitMath.chooseKeep]. Null when nothing clear is found.
     */
    private fun keepMask(bitmap: Bitmap, rotationDegrees: Int, focus: ImagePoint?, quiet: Boolean = false): FloatArray? {
        val logits = segment(bitmap, rotationDegrees)
        val cells = MODEL_SIZE * MODEL_SIZE
        val face = PortraitMath.faceSeed(logits, cells, CLASSES)
        val person = face?.let { PortraitMath.personProbability(logits, cells, CLASSES) }
        // Where the subject is: the tap, else the face, else the middle of the frame.
        val point = focus ?: face?.let { ImagePoint((it % MODEL_SIZE + 0.5f) / MODEL_SIZE, (it / MODEL_SIZE + 0.5f) / MODEL_SIZE) }
            ?: ImagePoint(0.5f, 0.5f)
        val seed = PortraitMath.cellAt(point.x, point.y, MODEL_SIZE)
        val objects = PortraitMath.shrinkGrid(touchMask(bitmap, rotationDegrees, point), TOUCH_SIZE, MODEL_SIZE)
        // Guessing the middle of the frame needs a clear object there, not a patch of sky.
        val minCoverage = if (focus == null && face == null) MIN_GUESSED_COVERAGE else MIN_COVERAGE
        val upright = PortraitMath.chooseKeep(objects, person, MODEL_SIZE, seed, minCoverage)
        if (upright == null) {
            if (!quiet) DiagnosticLog.info(TAG, "Nothing clear to keep sharp for portrait; kept as taken")
            return null
        }
        if (!quiet) {
            val what = if (person != null && person[seed] > 0.5f) "the person" else "the object"
            val where = if (focus != null) "where tapped" else if (face != null) "at the face" else "in the middle"
            DiagnosticLog.info(TAG, "Keeping $what $where sharp (%.1f%% of the frame)".format(PortraitMath.coverage(upright) * 100))
        }
        // Back from upright to the way the pixels are stored.
        return PortraitMath.rotateSquare(upright, MODEL_SIZE, -rotationDegrees)
    }

    /**
     * Blurs the background of [bitmap] in place around [keep] (the models' grid over it, as
     * stored). The edge is worked out at [MASK_SIZE] on the long side, finer than the blur at
     * [WORK_SIZE]: a blurred background hides its working size, the subject's outline doesn't.
     */
    private fun apply(bitmap: Bitmap, keep: FloatArray, strength: Float) {
        val width = bitmap.width
        val height = bitmap.height
        val (mw, mh) = workSize(width, height, MASK_SIZE)
        val maskPixels = scaledPixels(bitmap, mw, mh)
        val maskGuide = FloatArray(mw * mh)
        split(maskPixels, maskGuide, null)
        val mask = PortraitMath.refineMask(keep, MODEL_SIZE, maskGuide, mw, mh)

        val (ww, wh) = workSize(width, height, WORK_SIZE)
        val pixels = scaledPixels(bitmap, ww, wh)
        val planes = Array(3) { FloatArray(ww * wh) }
        split(pixels, null, planes)
        val weights = FloatArray(ww * wh) { i ->
            PortraitMath.bilinear(mask, mw, mh, (i % ww + 0.5f) * mw / ww - 0.5f, (i / ww + 0.5f) * mh / wh - 0.5f)
        }
        val radius = max(1, (max(ww, wh) * PortraitMath.BLUR_RADIUS * strength).roundToInt())
        val blurred = PortraitMath.blurBackground(planes, weights, ww, wh, radius)
        composite(bitmap, mask, mw, mh, blurred, ww, wh)
    }

    private fun workSize(width: Int, height: Int, longSide: Int): Pair<Int, Int> {
        val scale = (longSide.toFloat() / max(width, height)).coerceAtMost(1f)
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }
    private fun scaledPixels(bitmap: Bitmap, w: Int, h: Int): IntArray {
        if (w == bitmap.width && h == bitmap.height) {
            return IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
        }
        val work = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        work.getPixels(pixels, 0, w, 0, 0, w, h)
        if (work !== bitmap) work.recycle()
        return pixels
    }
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

    /** [bitmap] squeezed to a new [size]² bitmap and turned upright. */
    private fun uprightSquare(bitmap: Bitmap, rotationDegrees: Int, size: Int): Bitmap {
        val scaled = Bitmap.createScaledBitmap(bitmap, size, size, true)
        val upright = if (rotationDegrees % 360 == 0) {
            if (scaled === bitmap) scaled.copy(Bitmap.Config.ARGB_8888, false) else scaled
        } else {
            Bitmap.createBitmap(scaled, 0, 0, size, size, Matrix().apply { postRotate(rotationDegrees.toFloat()) }, true)
        }
        if (upright !== scaled && scaled !== bitmap) scaled.recycle()
        return upright
    }

    /** The person model's class scores on a [MODEL_SIZE]² grid over [bitmap] turned upright. */
    private fun segment(bitmap: Bitmap, rotationDegrees: Int): FloatArray {
        val upright = uprightSquare(bitmap, rotationDegrees, MODEL_SIZE)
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
        peopleModel().run(input, output)
        output.rewind()
        return FloatArray(pixels.size * CLASSES).also { output.asFloatBuffer().get(it) }
    }

    /**
     * Magic Touch's mask (0 to 1, [TOUCH_SIZE]² over [bitmap] turned upright) of the object at
     * [point] (0 to 1 across the upright picture). Its input is the picture (RGB, 0 to 1) and a
     * fourth channel marking the point with a small Gaussian spot.
     */
    private fun touchMask(bitmap: Bitmap, rotationDegrees: Int, point: ImagePoint): FloatArray {
        val upright = uprightSquare(bitmap, rotationDegrees, TOUCH_SIZE)
        val pixels = IntArray(TOUCH_SIZE * TOUCH_SIZE)
        upright.getPixels(pixels, 0, TOUCH_SIZE, 0, 0, TOUCH_SIZE, TOUCH_SIZE)
        upright.recycle()

        val px = point.x * TOUCH_SIZE
        val py = point.y * TOUCH_SIZE
        val k = 1f / (2f * TOUCH_SPOT * TOUCH_SPOT)
        val input = ByteBuffer.allocateDirect(pixels.size * 4 * 4).order(ByteOrder.nativeOrder())
        for (i in pixels.indices) {
            val c = pixels[i]
            val dx = i % TOUCH_SIZE + 0.5f - px
            val dy = i / TOUCH_SIZE + 0.5f - py
            input.putFloat(((c shr 16) and 0xFF) / 255f)
            input.putFloat(((c shr 8) and 0xFF) / 255f)
            input.putFloat((c and 0xFF) / 255f)
            input.putFloat(exp(-(dx * dx + dy * dy) * k))
        }
        input.rewind()
        val output = ByteBuffer.allocateDirect(pixels.size * 4).order(ByteOrder.nativeOrder())
        touchModel().run(input, output)
        output.rewind()
        return FloatArray(pixels.size).also { output.asFloatBuffer().get(it) }
    }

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
                if (m >= PortraitMath.KEEP) continue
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

    private fun peopleModel(): Interpreter = people ?: load(PEOPLE_MODEL).also { people = it }

    private fun touchModel(): Interpreter = touch ?: load(TOUCH_MODEL).also { touch = it }

    private fun load(asset: String): Interpreter {
        val model = context.assets.openFd(asset).use { fd ->
            FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
        return Interpreter(model, Interpreter.Options().setNumThreads(CPU_THREADS))
    }

    private fun release() {
        runCatching { people?.close() }
        runCatching { touch?.close() }
        people = null
        touch = null
    }

    private companion object {
        const val TAG = "PortraitBlur"
        const val PEOPLE_MODEL = "selfie_multiclass.tflite"
        /** MediaPipe's interactive segmenter, shared with the editor's magic eraser. */
        const val TOUCH_MODEL = "magic_touch.tflite"
        const val MODEL_SIZE = 256
        const val TOUCH_SIZE = 512
        /** Size of the spot marking the point for Magic Touch, in its input's pixels. */
        const val TOUCH_SPOT = 10f
        const val CLASSES = 6
        const val CPU_THREADS = 4
        /** Long side of the image the blur is worked out on. */
        const val WORK_SIZE = 1024
        /** Long side of the image the subject's edge is worked out on: finer, as the edge shows. */
        const val MASK_SIZE = 1536
        const val MIN_COVERAGE = 0.01f
        /** With no tap and no face, the middle of the frame must hold a clear object this big. */
        const val MIN_GUESSED_COVERAGE = 0.04f
    }
}

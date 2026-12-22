package com.camoron.domain.portrait

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/**
 * A repeatable check of Portrait's live viewfinder with no one in front of the camera: a made-up
 * head and shoulders in front of a busy room, its mask made by the "models" on a small copy of
 * an older frame, as on a phone, and turned into the full-size matte by [PortraitMatte]. Run by
 * the unit tests and by the Camoron Tester on each phone, so the report shows how clean the edge
 * is there and how long the matte takes per frame on the phone's processor (the phone itself
 * runs it on the GPU, far quicker).
 */
object PortraitMotionCheck {

    data class Result(
        /** Share of the subject that would be blurred, worst frame. */
        val croppedSubject: Float,
        /** The same with the small mask simply stretched over the frame, for comparison. */
        val croppedStretched: Float,
        /** Share of the background left sharp, on average. */
        val sharpBackground: Float,
        /** The same with the small mask simply stretched. */
        val sharpStretched: Float,
        val frames: Int,
        /** Average time [PortraitMatte.upsample] took per frame on this processor, in milliseconds. */
        val matteMs: Float,
    )

    /**
     * Moves the subject [speed] pixels per frame on a [w]×[h] frame for [frames] frames; the
     * models see a copy [scale] times smaller, each mask is [lag] frames old when it arrives, and
     * a new one comes every [every] frames. [noise] adds sensor grain (0 to 1) and [shake] moves
     * the phone by up to that many pixels.
     */
    fun run(
        w: Int = 270,
        h: Int = 480,
        frames: Int = 24,
        speed: Float = 0f,
        lag: Int = 3,
        every: Int = 3,
        scale: Int = 3,
        noise: Float = 0f,
        shake: Float = 0f,
    ): Result {
        val mw = w / scale
        val mh = h / scale
        var worst = 0f
        var worstStretched = 0f
        var sharp = 0f
        var sharpStretched = 0f
        var counted = 0
        var nanos = 0L
        val history = ArrayDeque<Pair<FloatArray, FloatArray>>()
        var mask: FloatArray? = null
        var guide: FloatArray? = null
        var lastMask = -every
        for (t in 0 until frames) {
            val cx = w * 0.5f + if (speed == 0f) 0f else sin(t * 0.15f) * w * 0.2f * (speed / 4f)
            val cy = h * 0.42f
            val sx = shake * sin(t * 0.9f)
            val sy = shake * sin(t * 0.7f + 1f)
            val truth = subject(w, h, cx + sx, cy + sy)
            val rgb = frame(w, h, truth, cx + sx, cy + sy, sx * 0.5f, sy * 0.5f)
            if (noise > 0f) grain(rgb, noise, t)
            history.addLast(truth to rgb)
            if (history.size > lag + 1) history.removeFirst()
            if (t - lastMask >= every && history.size > lag) {
                val (oldTruth, oldRgb) = history.first()
                mask = modelMask(oldTruth, w, h, scale)
                guide = shrink(oldRgb, w, h, scale)
                lastMask = t
            }
            val m = mask ?: continue
            val g = guide ?: continue
            val started = System.nanoTime()
            val matte = PortraitMatte.upsample(m, g, mw, mh, rgb, w, h)
            nanos += System.nanoTime() - started
            val stretched = stretch(m, mw, mh, w, h)
            worst = max(worst, cropped(truth, matte))
            worstStretched = max(worstStretched, cropped(truth, stretched))
            sharp += sharpBackground(truth, matte)
            sharpStretched += sharpBackground(truth, stretched)
            counted++
        }
        val n = counted.coerceAtLeast(1)
        return Result(
            croppedSubject = worst,
            croppedStretched = worstStretched,
            sharpBackground = sharp / n,
            sharpStretched = sharpStretched / n,
            frames = counted,
            matteMs = nanos / 1_000_000f / n,
        )
    }

    /**
     * What a segmentation model gives back for [truth]: a mask [scale] times smaller whose cells
     * are firmly in or out (as the models' are), so its edge is a staircase on the full frame.
     */
    fun modelMask(truth: FloatArray, w: Int, h: Int, scale: Int): FloatArray {
        val mw = w / scale
        val mh = h / scale
        return FloatArray(mw * mh) { i ->
            val x0 = (i % mw) * scale
            val y0 = (i / mw) * scale
            var sum = 0f
            for (dy in 0 until scale) for (dx in 0 until scale) sum += truth[(y0 + dy).coerceAtMost(h - 1) * w + (x0 + dx).coerceAtMost(w - 1)]
            if (sum / (scale * scale) >= 0.5f) 1f else 0f
        }
    }

    /** [rgb] ([w]×[h], three floats a pixel) averaged down [scale] times, as the models' copy. */
    fun shrink(rgb: FloatArray, w: Int, h: Int, scale: Int): FloatArray {
        val mw = w / scale
        val mh = h / scale
        val out = FloatArray(mw * mh * 3)
        val k = 1f / (scale * scale)
        for (my in 0 until mh) for (mx in 0 until mw) for (c in 0 until 3) {
            var sum = 0f
            for (dy in 0 until scale) for (dx in 0 until scale) sum += rgb[((my * scale + dy) * w + mx * scale + dx) * 3 + c]
            out[(my * mw + mx) * 3 + c] = sum * k
        }
        return out
    }

    /** The small mask stretched over the full frame (bilinear), as the old viewfinder did. */
    fun stretch(mask: FloatArray, mw: Int, mh: Int, w: Int, h: Int): FloatArray = FloatArray(w * h) { i ->
        val fx = ((i % w + 0.5f) * mw / w - 0.5f).coerceIn(0f, mw - 1f)
        val fy = ((i / w + 0.5f) * mh / h - 0.5f).coerceIn(0f, mh - 1f)
        val x0 = fx.toInt().coerceAtMost(mw - 1)
        val y0 = fy.toInt().coerceAtMost(mh - 1)
        val x1 = (x0 + 1).coerceAtMost(mw - 1)
        val y1 = (y0 + 1).coerceAtMost(mh - 1)
        val tx = fx - x0
        val ty = fy - y0
        val top = mask[y0 * mw + x0] * (1 - tx) + mask[y0 * mw + x1] * tx
        val bottom = mask[y1 * mw + x0] * (1 - tx) + mask[y1 * mw + x1] * tx
        top * (1 - ty) + bottom * ty
    }

    /** Share of the subject's pixels that [mask] would blur. */
    fun cropped(truth: FloatArray, mask: FloatArray): Float {
        var inside = 0
        var blurred = 0
        for (i in truth.indices) {
            if (truth[i] < 0.5f) continue
            inside++
            if (mask[i] < 0.5f) blurred++
        }
        return if (inside == 0) 0f else blurred.toFloat() / inside
    }

    /** Share of the background's pixels that [mask] would leave sharp. */
    fun sharpBackground(truth: FloatArray, mask: FloatArray): Float {
        var outside = 0
        var sharp = 0
        for (i in truth.indices) {
            if (truth[i] >= 0.5f) continue
            outside++
            if (mask[i] >= 0.5f) sharp++
        }
        return if (outside == 0) 0f else sharp.toFloat() / outside
    }

    /** A head (ellipse) on shoulders, centred on the head at ([cx], [cy]). */
    fun subject(w: Int, h: Int, cx: Float, cy: Float): FloatArray {
        val head = w * 0.17f
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val hx = (x - cx) / head
            val hy = (y - cy) / (head * 1.25f)
            val inHead = hx * hx + hy * hy <= 1f
            val shoulderTop = cy + head * 1.5f
            val inBody = y >= shoulderTop && kotlin.math.abs(x - cx) <= head * 1.1f + (y - shoulderTop) * 0.8f
            if (inHead || inBody) out[y * w + x] = 1f
        }
        return out
    }

    /**
     * The frame in colour (three floats a pixel): a textured, warm subject whose texture moves
     * with it in front of a fixed, busy room (wood, grey walls, blocks), moved by ([bx], [by]).
     */
    fun frame(w: Int, h: Int, truth: FloatArray, cx: Float, cy: Float, bx: Float = 0f, by: Float = 0f): FloatArray {
        val out = FloatArray(w * h * 3)
        for (i in 0 until w * h) {
            val x = i % w
            val y = i / w
            if (truth[i] >= 0.5f) {
                val u = x - cx
                val v = y - cy
                val t = 0.12f * sin(u * 0.35f) * sin(v * 0.27f) + 0.08f * sin((u + v) * 0.11f)
                out[i * 3] = 0.62f + t
                out[i * 3 + 1] = 0.22f + t * 0.6f
                out[i * 3 + 2] = 0.2f + t * 0.5f
            } else {
                val px = x - bx
                val py = y - by
                val block = ((floor(px / 23).toInt() + floor(py / 31).toInt()) % 3 + 3) % 3 * 0.1f
                val wave = 0.08f * sin(px * 0.21f) * sin(py * 0.17f)
                if (py > h * 0.6f) {
                    // A wooden table.
                    out[i * 3] = 0.68f + wave + block * 0.5f
                    out[i * 3 + 1] = 0.55f + wave + block * 0.5f
                    out[i * 3 + 2] = 0.4f + wave
                } else {
                    out[i * 3] = 0.45f + block + wave
                    out[i * 3 + 1] = 0.47f + block + wave
                    out[i * 3 + 2] = 0.5f + block + wave
                }
            }
        }
        return out
    }

    /** Sensor grain of about [amount] (0 to 1), repeatable for frame [t]. */
    fun grain(rgb: FloatArray, amount: Float, t: Int) {
        var seed = 0x9E3779B9L * (t + 1)
        for (i in rgb.indices) {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            val a = ((seed ushr 40) and 0xFFFF) / 65535f
            val b = ((seed ushr 20) and 0xFFFF) / 65535f
            rgb[i] = (rgb[i] + (a + b - 1f) * amount).coerceIn(0f, 1f)
        }
    }
}

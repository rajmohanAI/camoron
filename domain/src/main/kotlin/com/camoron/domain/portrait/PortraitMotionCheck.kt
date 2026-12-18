package com.camoron.domain.portrait

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/**
 * A repeatable check of Portrait's live blur on a moving subject, with no person in front of the
 * camera: a made-up head and shoulders crosses a busy background while its mask arrives late, as
 * the models' masks do on a phone. Run by the unit tests and by the Camoron Tester on each phone,
 * so the report shows how the tracker does there and how long it takes per frame.
 */
object PortraitMotionCheck {

    data class Result(
        /** Share of the subject the blur would cover, worst frame, with the tracker. */
        val croppedTracked: Float,
        /** The same without the tracker (the stale mask as is), for comparison. */
        val croppedStale: Float,
        /** Share of the background left sharp around the subject, on average, with the tracker. */
        val sharpBackground: Float,
        /** Frames the tracker gave up on (sharp picture shown instead). */
        val lostFrames: Int,
        val frames: Int,
        /** Average time the tracker took per frame, in milliseconds. */
        val trackMs: Float,
    )

    /**
     * Moves the subject [speed] pixels per frame (on a [w]×[h] frame, about the viewfinder's
     * working size) for [frames] frames; each mask is [lag] frames old when it arrives, and a new
     * one comes every [every] frames. A real viewfinder is never clean: [noise] adds sensor grain
     * (brightness, 0 to 1, as in dim light), [exposure] swings the brightness by up to that share
     * as auto exposure settles, and [shake] moves the
     * phone in the hand by up to that many pixels, the background less than the subject (it is
     * further away).
     */
    fun run(
        w: Int = 270,
        h: Int = 480,
        frames: Int = 60,
        speed: Float = 4f,
        lag: Int = 4,
        every: Int = 3,
        noise: Float = 0f,
        shake: Float = 0f,
        exposure: Float = 0f,
    ): Result {
        val tracker = PortraitTracker()
        var worstTracked = 0f
        var worstStale = 0f
        var sharpTotal = 0f
        var lost = 0
        var trackedFrames = 0
        var trackNanos = 0L
        val masks = ArrayDeque<Pair<FloatArray, FloatArray>>()
        var lastMaskFrame = -every
        for (t in 0 until frames) {
            // Back and forth across the middle of the frame, turning at the sides.
            val span = w * 0.5f
            val travel = (t * speed) % (2 * span)
            val cx = w * 0.25f + if (travel <= span) travel else 2 * span - travel
            // A little up-and-down too, as a head moves.
            val cy = h * 0.42f + sin(t * 0.25f) * speed * 1.5f
            // A hand's tremor: a slow wobble, the far background moving half as much.
            val sx = shake * sin(t * 0.9f)
            val sy = shake * sin(t * 0.7f + 1f)
            val truth = subject(w, h, cx + sx, cy + sy)
            val luma = frame(w, h, truth, cx + sx, cy + sy, sx * 0.5f, sy * 0.5f)
            if (noise > 0f || exposure > 0f) grain(luma, noise, t, exposure)
            masks.addLast(truth to luma)
            if (masks.size > lag + 1) masks.removeFirst()
            if (t - lastMaskFrame >= every && masks.size > lag) {
                val (mask, maskLuma) = masks.first()
                tracker.setSubject(mask, maskLuma, w, h)
                lastMaskFrame = t
            }
            val stale = if (masks.size > lag) masks.first().first else continue
            val started = System.nanoTime()
            val followed = tracker.follow(luma, w, h)
            trackNanos += System.nanoTime() - started
            trackedFrames++
            worstStale = max(worstStale, cropped(truth, stale))
            if (followed == null) {
                lost++
                continue
            }
            worstTracked = max(worstTracked, cropped(truth, followed))
            sharpTotal += sharpBackground(truth, followed)
        }
        val shown = (trackedFrames - lost).coerceAtLeast(1)
        return Result(
            croppedTracked = worstTracked,
            croppedStale = worstStale,
            sharpBackground = sharpTotal / shown,
            lostFrames = lost,
            frames = trackedFrames,
            trackMs = trackNanos / 1_000_000f / trackedFrames.coerceAtLeast(1),
        )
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
     * The frame's brightness: a fixed, busy background (stripes and blocks, like a room) behind a
     * textured subject whose texture moves with it.
     */
    fun frame(w: Int, h: Int, truth: FloatArray, cx: Float, cy: Float, bx: Float = 0f, by: Float = 0f): FloatArray = FloatArray(w * h) { i ->
        val x = i % w
        val y = i / w
        if (truth[i] >= 0.5f) {
            val u = x - cx
            val v = y - cy
            0.25f + 0.12f * sin(u * 0.35f) * sin(v * 0.27f) + 0.08f * sin((u + v) * 0.11f)
        } else {
            // The background, moved by ([bx], [by]) as the phone shakes.
            val px = x - bx
            val py = y - by
            val block = ((floor(px / 23).toInt() + floor(py / 31).toInt()) % 3 + 3) % 3 * 0.12f
            0.55f + block + 0.1f * sin(px * 0.21f) * sin(py * 0.17f)
        }
    }

    /**
     * Sensor grain of about [amount] (0 to 1) and a slight exposure drift, as a phone's viewfinder
     * shows in ordinary indoor light; repeatable for frame [t].
     */
    fun grain(luma: FloatArray, amount: Float, t: Int, drift: Float = 0.02f) {
        var seed = 0x9E3779B9L * (t + 1)
        val exposure = 1f + drift * sin(t * 0.4f)
        for (i in luma.indices) {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            // Sum of two uniforms: roughly bell-shaped grain in -amount..amount.
            val a = ((seed ushr 40) and 0xFFFF) / 65535f
            val b = ((seed ushr 20) and 0xFFFF) / 65535f
            luma[i] = (luma[i] * exposure + (a + b - 1f) * amount).coerceIn(0f, 1f)
        }
    }
}

package com.camoron.domain.portrait

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Keeps Portrait's live blur on the subject while the subject or the phone moves.
 *
 * Finding the subject takes the models a moment, so by the time a mask arrives the person in the
 * viewfinder has already moved on. Used as is, that mask blurs part of the subject and leaves a
 * sharp patch of background where they were (Raja's sample, Dec 2026). The tracker fixes that
 * between masks, on every frame and in a few milliseconds:
 *
 * 1. It finds how far the subject has moved since its mask was made, by matching the subject's
 *    own pixels in the new frame (coarse to fine, starting from where it was last seen), and
 *    shifts the mask by that much.
 * 2. It grows the mask in step with how fast the subject is moving, so a quick move leaves a thin
 *    sharp margin around the subject instead of cutting into it.
 * 3. Wherever, close to the subject, the picture no longer matches the mask's frame even after the
 *    shift (a turning head, a waving hand, hair), it keeps the picture sharp.
 *
 * When the subject can't be followed at all (a sudden large change), [follow] returns null and
 * the viewfinder shows the plain sharp picture until the next mask, rather than a wrong blur.
 *
 * All sizes are in the small working frame's pixels. Thread safe.
 */
class PortraitTracker {

    private var refMask: FloatArray? = null
    private var refLuma: FloatArray? = null
    private var width = 0
    private var height = 0
    /** Subject pixels (indices into the reference) that are matched against each new frame. */
    private var samples = IntArray(0)
    private var sampleX = IntArray(0)
    private var sampleY = IntArray(0)
    /**
     * Background pixels (indices into the reference), well away from the subject, that show how
     * much the whole picture brightened or darkened since the mask's frame (auto exposure) and how
     * grainy it is.
     */
    private var backgroundSamples = IntArray(0)
    /** Brightness of the frame being followed relative to the reference frame (auto exposure). */
    private var gain = 1f
    /** Previous answer of [follow], held for a moment when the subject can't be matched. */
    private var lastShown: FloatArray? = null
    private var lostRun = 0
    /** Where the subject is now, relative to where it was in the reference frame. */
    private var offsetX = 0
    private var offsetY = 0
    /** How far the subject moved between the last two frames, smoothed, in pixels. */
    private var speed = 0f
    /**
     * Set by a new mask: it was made from a frame a few frames back, so the subject may be well
     * away from it by now and the first search looks further.
     */
    private var fresh = false

    /** Forgets the subject; [follow] returns null until [setSubject] is called again. */
    @Synchronized
    fun clear() {
        refMask = null
        refLuma = null
        samples = IntArray(0)
        sampleX = IntArray(0)
        sampleY = IntArray(0)
        backgroundSamples = IntArray(0)
        offsetX = 0
        offsetY = 0
        speed = 0f
        gain = 1f
        lastShown = null
        lostRun = 0
    }

    /**
     * A fresh subject [mask] (0 background to 1 subject), made from the frame whose brightness is
     * [luma] ([w]×[h], each 0 to 1; see [luma]).
     */
    @Synchronized
    fun setSubject(mask: FloatArray, luma: FloatArray, w: Int, h: Int) {
        require(mask.size >= w * h && luma.size >= w * h)
        if (w != width || h != height) speed = 0f
        width = w
        height = h
        refMask = mask.copyOf(w * h)
        refLuma = luma.copyOf(w * h)
        offsetX = 0
        offsetY = 0
        fresh = true
        samples = pickSamples(mask, w, h)
        sampleX = IntArray(samples.size) { samples[it] % w }
        sampleY = IntArray(samples.size) { samples[it] / w }
        backgroundSamples = pickBackground(mask, w, h)
    }

    /**
     * The subject mask for the frame whose brightness is [luma] ([w]×[h]): the latest mask moved
     * to where the subject is now, grown by how fast it is moving, and kept sharp wherever the
     * subject has changed shape. Null when there is no subject or it can't be followed.
     */
    @Synchronized
    fun follow(luma: FloatArray, w: Int, h: Int): FloatArray? {
        val mask = refMask ?: return null
        val ref = refLuma ?: return null
        if (w != width || h != height || luma.size < w * h) return null

        val wide = fresh
        fresh = false
        // Auto exposure brightens or darkens the whole picture as the subject moves; compare like
        // with like, or the whole frame looks changed and the background around the subject stays
        // sharp (or the subject is lost and the blur blinks off).
        val grain = measureExposure(ref, luma)
        val match = locate(ref, luma, wide)
        // The jump onto a new mask isn't the subject's speed: that is measured frame to frame.
        if (!wide) {
            val moved = hypot((match.x - offsetX).toFloat(), (match.y - offsetY).toFloat())
            speed = speed * (1 - SPEED_SMOOTHING) + moved * SPEED_SMOOTHING
        }
        offsetX = match.x
        offsetY = match.y
        lastResidual = match.residual
        if (match.residual > LOST_RESIDUAL) {
            // One bad frame (a flash of motion blur, a hand across the lens) shouldn't make the
            // blur blink: hold the last answer, a little wider, for a few frames first.
            val held = lastShown
            lostRun++
            if (held == null || lostRun > LOST_HOLD_FRAMES) {
                lastShown = null
                return null
            }
            val wider = maxFilter(held, w, h, (min(w, h) * HOLD_GROW).roundToInt().coerceAtLeast(1))
            lastShown = wider
            return wider.copyOf()
        }
        lostRun = 0

        val n = w * h
        val shifted = FloatArray(n)
        // Edges carry on past the frame: shoulders cut by the bottom edge stay cut by it.
        for (y in 0 until h) {
            val row = y * w
            val srcRow = (y - offsetY).coerceIn(0, h - 1) * w
            for (x in 0 until w) shifted[row + x] = mask[srcRow + (x - offsetX).coerceIn(0, w - 1)]
        }

        // A faster move, or a poorer match, gets a wider sharp margin; a still subject keeps a
        // tight edge.
        val shortSide = min(w, h)
        val uncertain = ((match.residual - CALM_RESIDUAL) / (LOST_RESIDUAL - CALM_RESIDUAL)).coerceIn(0f, 1f)
        val grow = (MIN_GROW + speed * GROW_PER_PIXEL + uncertain * shortSide * UNCERTAIN_GROW)
            .coerceAtMost(shortSide * MAX_GROW).roundToInt()
        val grown = maxFilter(shifted, w, h, grow)

        // Close to the subject, keep sharp whatever changed since the mask's frame.
        val reach = maxFilter(grown, w, h, (shortSide * CHANGE_REACH).roundToInt().coerceAtLeast(2))
        val changed = FloatArray(n)
        var anyChange = false
        // A change has to stand out from the picture's grain to count.
        val limit = max(CHANGE_LIMIT, grain * GRAIN_FACTOR)
        for (y in 0 until h) {
            val sy = y - offsetY
            val row = y * w
            for (x in 0 until w) {
                val i = row + x
                if (reach[i] < 0.5f || grown[i] >= 1f) continue
                val sx = x - offsetX
                // Changed from where the subject was (moved with it) and from what was here before
                // (the background, which stays put): a part of the subject that didn't move as a whole.
                val movedWith = if (sy in 0 until h && sx in 0 until w) abs(luma[i] - ref[sy * w + sx] * gain) else 1f
                val stayed = abs(luma[i] - ref[i] * gain)
                if (movedWith > limit && stayed > limit) {
                    changed[i] = 1f
                    anyChange = true
                }
            }
        }
        if (anyChange) {
            // Only patches count, not lone specks of grain: a pixel is kept if most of its
            // neighbourhood changed, then the patch is softened so it doesn't show an edge.
            val share = boxBlur(changed, w, h, CHANGE_SOFTEN)
            for (i in 0 until n) changed[i] = if (share[i] >= PATCH_SHARE) 1f else 0f
            val soft = boxBlur(maxFilter(changed, w, h, CHANGE_SOFTEN), w, h, CHANGE_SOFTEN)
            for (i in 0 until n) {
                val keep = (soft[i] * 2f).coerceAtMost(1f)
                if (keep > grown[i]) grown[i] = keep
            }
        }
        lastShown = grown.copyOf()
        return grown
    }

    /**
     * Sets [gain] from the background samples (how much brighter the frame is than the mask's)
     * and returns the picture's grain: the typical brightness difference left after that.
     */
    private fun measureExposure(ref: FloatArray, luma: FloatArray): Float {
        val picked = backgroundSamples
        if (picked.size < MIN_BACKGROUND_SAMPLES) {
            gain = 1f
            return 0f
        }
        var now = 0f
        var before = 0f
        for (i in picked) {
            now += luma[i]
            before += ref[i]
        }
        gain = if (before > 1e-3f) (now / before).coerceIn(MIN_GAIN, MAX_GAIN) else 1f
        // The median difference: the background the subject crossed or uncovered doesn't count.
        val diffs = FloatArray(picked.size) { abs(luma[picked[it]] - ref[picked[it]] * gain) }
        diffs.sort()
        return diffs[diffs.size / 2]
    }

    /** How well the last frame matched the subject (mean brightness difference, 0 to 1); for the tester's report. */
    @get:Synchronized
    var lastResidual = 0f
        private set

    /**
     * How fast the subject is moving, in working pixels per frame (smoothed); the viewfinder asks
     * the models for a fresh mask more often while it is high.
     */
    @get:Synchronized
    val motion: Float get() = speed

    /** How far the subject has moved since its latest mask, in working pixels; for the tester's report. */
    @get:Synchronized
    val offset: Pair<Int, Int> get() = offsetX to offsetY

    private class Match(val x: Int, val y: Int, val residual: Float)

    /** Where the reference subject sits in [luma]: searched around the last place it was seen. */
    private fun locate(ref: FloatArray, luma: FloatArray, wide: Boolean): Match {
        if (samples.isEmpty()) return Match(offsetX, offsetY, 0f)
        val reach = max(SEARCH_MIN, (min(width, height) * if (wide) WIDE_SEARCH else SEARCH).roundToInt())
        val stride = if (wide) 3 else 2
        var bestX = offsetX
        var bestY = offsetY
        var best = cost(ref, luma, bestX, bestY, Float.MAX_VALUE)
        // Coarse pass on every other offset, then the neighbours of the best one.
        var dy = -reach
        while (dy <= reach) {
            var dx = -reach
            while (dx <= reach) {
                val c = cost(ref, luma, offsetX + dx, offsetY + dy, best)
                if (c < best) {
                    best = c
                    bestX = offsetX + dx
                    bestY = offsetY + dy
                }
                dx += stride
            }
            dy += stride
        }
        val cx = bestX
        val cy = bestY
        for (fy in -(stride - 1)..(stride - 1)) for (fx in -(stride - 1)..(stride - 1)) {
            if (fx == 0 && fy == 0) continue
            val c = cost(ref, luma, cx + fx, cy + fy, best)
            if (c < best) {
                best = c
                bestX = cx + fx
                bestY = cy + fy
            }
        }
        // A plain, still subject ties with its neighbours: stay put rather than drift.
        val stay = cost(ref, luma, offsetX, offsetY, Float.MAX_VALUE)
        if (stay <= best + TIE) return Match(offsetX, offsetY, stay)
        return Match(bestX, bestY, best)
    }

    /**
     * Mean brightness difference between the reference subject and [luma] with the subject moved
     * by ([dx], [dy]). Gives up early once it can't beat [limit]; samples falling off the frame
     * count as a poor match.
     */
    private fun cost(ref: FloatArray, luma: FloatArray, dx: Int, dy: Int, limit: Float): Float {
        val w = width
        val h = height
        val count = samples.size
        val cap = if (limit == Float.MAX_VALUE) Float.MAX_VALUE else limit * count
        var total = 0f
        for (k in 0 until count) {
            val x = sampleX[k] + dx
            val y = sampleY[k] + dy
            total += if (x in 0 until w && y in 0 until h) abs(ref[samples[k]] * gain - luma[y * w + x]) else OFF_FRAME
            if (total > cap) return Float.MAX_VALUE
        }
        return total / count
    }

    /** About [BACKGROUND_SAMPLES] background pixels, spread over the frame, clear of the subject's edge. */
    private fun pickBackground(mask: FloatArray, w: Int, h: Int): IntArray {
        val near = maxFilter(mask, w, h, (min(w, h) * BACKGROUND_CLEARANCE).roundToInt().coerceAtLeast(1))
        val step = max(1, kotlin.math.sqrt(w * h / BACKGROUND_SAMPLES.toFloat()).roundToInt())
        val picked = ArrayList<Int>(BACKGROUND_SAMPLES * 2)
        var y = step / 2
        while (y < h) {
            var x = step / 2
            while (x < w) {
                val i = y * w + x
                if (near[i] < 0.1f) picked += i
                x += step
            }
            y += step
        }
        return picked.toIntArray()
    }

    private fun pickSamples(mask: FloatArray, w: Int, h: Int): IntArray {
        var inside = 0
        for (i in 0 until w * h) if (mask[i] > 0.5f) inside++
        if (inside == 0) return IntArray(0)
        // About MAX_SAMPLES pixels spread evenly over the subject.
        val step = max(1, kotlin.math.sqrt(inside.toFloat() / MAX_SAMPLES).roundToInt())
        val picked = ArrayList<Int>(MAX_SAMPLES * 2)
        var y = step / 2
        while (y < h) {
            var x = step / 2
            while (x < w) {
                val i = y * w + x
                if (mask[i] > 0.5f) picked += i
                x += step
            }
            y += step
        }
        return picked.toIntArray()
    }

    companion object {
        /** Search reach per frame, as a share of the short side (about 30 px on a 270 px wide frame). */
        private const val SEARCH = 0.11f
        private const val SEARCH_MIN = 6
        /** Reach of the first search on a new mask, which may be a few frames old. */
        private const val WIDE_SEARCH = 0.3f
        private const val MAX_SAMPLES = 2500
        /** Cost of a sample pushed off the frame: as bad as a clear mismatch. */
        private const val OFF_FRAME = 0.25f
        /** Matches this close to staying put count as not having moved. */
        private const val TIE = 0.002f
        /** Mean difference of a good match (sensor noise, small lighting shifts). */
        private const val CALM_RESIDUAL = 0.03f
        /** Beyond this the subject is lost: show the sharp picture until the next mask. */
        private const val LOST_RESIDUAL = 0.16f
        private const val SPEED_SMOOTHING = 0.5f
        private const val MIN_GROW = 1f
        /** Extra sharp margin per pixel the subject moves between frames: the screen has moved on a little by the time the blur shows. */
        private const val GROW_PER_PIXEL = 0.75f
        private const val UNCERTAIN_GROW = 0.03f
        private const val MAX_GROW = 0.06f
        /** How far beyond the grown mask a changed pixel is still taken as the subject's. */
        private const val CHANGE_REACH = 0.03f
        /** Brightness change (0 to 1) that counts as the picture having changed there. */
        private const val CHANGE_LIMIT = 0.07f
        private const val CHANGE_SOFTEN = 1
        /** Share of a pixel's neighbourhood that must have changed for it to count as the subject's. */
        private const val PATCH_SHARE = 0.5f
        /** A change must be this many times the picture's typical grain. */
        private const val GRAIN_FACTOR = 3f
        /** Background kept this far (share of the short side) from the subject when measuring exposure. */
        private const val BACKGROUND_CLEARANCE = 0.08f
        private const val BACKGROUND_SAMPLES = 800
        private const val MIN_BACKGROUND_SAMPLES = 50
        private const val MIN_GAIN = 0.5f
        private const val MAX_GAIN = 2f
        /** Frames the last answer is held when the subject can't be matched, before showing the sharp picture. */
        private const val LOST_HOLD_FRAMES = 3
        /** Extra sharp margin per held frame (share of the short side), as the subject may be moving. */
        private const val HOLD_GROW = 0.012f

        /** Brightness (0 to 1) of ARGB [pixels], as the tracker compares frames. */
        fun luma(pixels: IntArray, count: Int = pixels.size): FloatArray = FloatArray(count) { i ->
            val c = pixels[i]
            (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) / (255f * 256f)
        }

        /**
         * Largest value within [r] pixels (a square) of each pixel of [src] (values 0 or more), in
         * time independent of [r] (van Herk / Gil-Werman).
         */
        fun maxFilter(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
            if (r <= 0) return src.copyOf(w * h)
            val tmp = FloatArray(w * h)
            val out = FloatArray(w * h)
            val g = FloatArray(max(w, h) + 2 * r)
            val hb = FloatArray(max(w, h) + 2 * r)
            for (y in 0 until h) maxLine(src, tmp, y * w, 1, w, r, g, hb)
            for (x in 0 until w) maxLine(tmp, out, x, w, h, r, g, hb)
            return out
        }

        /** One row or column of [maxFilter]: [n] values from [base], [stride] apart. */
        private fun maxLine(src: FloatArray, dst: FloatArray, base: Int, stride: Int, n: Int, r: Int, g: FloatArray, hb: FloatArray) {
            val k = 2 * r + 1
            // Running maxima forwards and backwards within blocks of k, over the line padded by r
            // zeros at each end (padding never wins).
            val m = n + 2 * r
            var start = 0
            while (start < m) {
                val end = min(start + k, m)
                var cur = 0f
                for (q in start until end) {
                    val i = q - r
                    if (i in 0 until n) { val v = src[base + i * stride]; if (v > cur) cur = v }
                    g[q] = cur
                }
                cur = 0f
                for (q in end - 1 downTo start) {
                    val i = q - r
                    if (i in 0 until n) { val v = src[base + i * stride]; if (v > cur) cur = v }
                    hb[q] = cur
                }
                start = end
            }
            // The window [i - r, i + r] is [i, i + 2r] in the padded line.
            for (i in 0 until n) {
                val a = hb[i]
                val b = g[i + 2 * r]
                dst[base + i * stride] = if (a > b) a else b
            }
        }

        /** Mean over a (2r+1)² box, edges clamped. */
        fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
            if (r <= 0) return src.copyOf(w * h)
            val tmp = FloatArray(w * h)
            val out = FloatArray(w * h)
            val norm = 1f / (2 * r + 1)
            for (y in 0 until h) {
                val row = y * w
                var sum = 0f
                for (k in -r..r) sum += src[row + k.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    tmp[row + x] = sum * norm
                    sum += src[row + (x + r + 1).coerceAtMost(w - 1)] - src[row + (x - r).coerceAtLeast(0)]
                }
            }
            for (x in 0 until w) {
                var sum = 0f
                for (k in -r..r) sum += tmp[k.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    out[y * w + x] = sum * norm
                    sum += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
                }
            }
            return out
        }
    }
}

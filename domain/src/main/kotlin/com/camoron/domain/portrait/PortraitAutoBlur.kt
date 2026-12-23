package com.camoron.domain.portrait

import com.camoron.domain.model.PhotoAdjustments
import com.camoron.domain.model.ZoomPreset
import kotlin.math.exp
import kotlin.math.ln

/**
 * Portrait picks its own background blur from what is in the frame, the way a real lens behaves:
 * the closer the subject (the more of the frame it fills), the shallower the focus and the
 * softer the background. A face filling the frame gets about f/1.4, a head and shoulders f/1.8,
 * a person standing further off f/2.8, and someone small in a wide scene f/4, so they still
 * stand out without the whole scene turning to mush. Raja (Dec 2026) asked for this in place of
 * the slider.
 *
 * The blur never jumps: [step] eases towards the new value over about half a second, so a subject
 * walking closer softens the background smoothly. Thread safe.
 */
class PortraitAutoBlur {

    private var target = PhotoAdjustments.DEFAULT_APERTURE
    private var current = PhotoAdjustments.DEFAULT_APERTURE
    private var lastStepNs = 0L

    /** The f-number the live blur and the next photo use, eased; see [step]. */
    @get:Synchronized
    val aperture: Float get() = current

    /** A fresh subject [mask] (0 to 1 per pixel) from the models: aim for the blur it calls for. */
    @Synchronized
    fun onSubject(mask: FloatArray, size: Int = mask.size) {
        target = apertureFor(coverage(mask, size))
    }

    /** A fresh subject that fills [coverage] of the frame (0 to 1): aim for the blur it calls for. */
    @Synchronized
    fun onCoverage(coverage: Float) {
        target = apertureFor(coverage)
    }

    /** Moves the blur a little towards its aim for a frame shown at [nowNs]; returns the f-number. */
    @Synchronized
    fun step(nowNs: Long): Float {
        val last = lastStepNs
        lastStepNs = nowNs
        if (last == 0L || nowNs <= last) return current
        val dtMs = (nowNs - last) / 1_000_000f
        // Eased in the f-numbers' log scale, so every stop takes the same time to cross.
        val k = 1f - exp(-dtMs / EASE_MS)
        current = exp(ln(current) + (ln(target) - ln(current)) * k)
        return current
    }

    /** Back to the starting blur, as when Portrait is opened again. */
    @Synchronized
    fun reset() {
        target = PhotoAdjustments.DEFAULT_APERTURE
        current = PhotoAdjustments.DEFAULT_APERTURE
        lastStepNs = 0L
    }

    companion object {
        /** How quickly the blur follows a change: about 95% of the way in 3 × this. */
        const val EASE_MS = 180f

        /** Share of the frame the subject covers, to f-number; in between, smoothly in log scale. */
        private val STOPS = listOf(
            0.02f to 4.0f,
            0.08f to 2.8f,
            0.20f to 1.8f,
            0.40f to 1.4f,
        )

        /** How much of the frame [mask] covers, 0 to 1. */
        fun coverage(mask: FloatArray, size: Int = mask.size): Float {
            val n = size.coerceAtMost(mask.size)
            if (n <= 0) return 0f
            var sum = 0.0
            for (i in 0 until n) sum += mask[i].coerceIn(0f, 1f)
            return (sum / n).toFloat()
        }

        /** The f-number for a subject that covers [coverage] of the frame. */
        fun apertureFor(coverage: Float): Float {
            val first = STOPS.first()
            val last = STOPS.last()
            if (coverage <= first.first) return first.second
            if (coverage >= last.first) return last.second
            val i = STOPS.indexOfFirst { it.first > coverage }
            val (c0, f0) = STOPS[i - 1]
            val (c1, f1) = STOPS[i]
            val t = (coverage - c0) / (c1 - c0)
            return exp(ln(f0) + (ln(f1) - ln(f0)) * t)
        }

        /**
         * Portrait's zoom buttons: up to three from 1x up (1x, 2x, 3x on most phones). The
         * ultra-wide stretches faces at the edges and the longest zooms are hard to frame a person
         * with, so they're left to Photo.
         */
        fun zoomPresets(all: List<ZoomPreset>): List<ZoomPreset> =
            all.filter { it.label >= 1f - 0.01f }.distinctBy { it.label }.take(3)
    }
}

package com.camoron.domain.portrait

import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * How Portrait's live viewfinder decides, pixel by pixel, what stays sharp: the reference version
 * of the GPU shader in feature/camera's PreviewRenderer, kept in plain Kotlin so it can be tested
 * off the phone and run by the Camoron Tester.
 *
 * The models find the subject on a small copy of a frame (a few hundred pixels across) and a
 * moment later. Stretching that small mask over the full-size picture gave blurry, blocky edges,
 * and an older blocky tracker made it worse (Raja's samples, 22 Dec 2026: sharp rectangles of
 * table round a statue). Instead every full-size pixel looks at the mask cells around it and
 * trusts the ones whose colour, in the frame the mask was made from, matches its own colour now
 * (joint bilateral upsampling). So the outline snaps to the subject's real edge in the current
 * frame, at full resolution, and a subject that moved by a cell or two since still lines up.
 * Nothing is ever grown or filled in squares, so no block can appear.
 */
object PortraitMatte {

    /** Mask cells looked at each side of a pixel (a 5×5 window). Must match the shader. */
    const val RADIUS = 2

    /** Spatial falloff, in mask cells. */
    const val SIGMA_SPACE = 1.2f

    /** Colour falloff (RGB distance, each channel 0 to 1). */
    const val SIGMA_COLOUR = 0.12f

    /** Matte values below this blur fully, above [FIRM_HIGH] stay fully sharp. */
    const val FIRM_LOW = 0.3f
    const val FIRM_HIGH = 0.7f

    /**
     * The matte for a [w]×[h] frame ([frame], RGB 0 to 1, three floats a pixel, top row first)
     * from the models' [mask] ([mw]×[mh], 0 blur to 1 sharp) and [guide], the small frame the
     * mask was made from (RGB, three floats a cell). 1 keeps the pixel sharp.
     */
    fun upsample(mask: FloatArray, guide: FloatArray, mw: Int, mh: Int, frame: FloatArray, w: Int, h: Int): FloatArray {
        require(mask.size >= mw * mh && guide.size >= mw * mh * 3 && frame.size >= w * h * 3)
        val out = FloatArray(w * h)
        val spaceK = 1f / (2f * SIGMA_SPACE * SIGMA_SPACE)
        val colourK = 1f / (2f * SIGMA_COLOUR * SIGMA_COLOUR)
        for (y in 0 until h) {
            val my = (y + 0.5f) * mh / h - 0.5f
            val cy = floor(my + 0.5f).toInt()
            for (x in 0 until w) {
                val mx = (x + 0.5f) * mw / w - 0.5f
                val cx = floor(mx + 0.5f).toInt()
                val p = (y * w + x) * 3
                val r = frame[p]
                val g = frame[p + 1]
                val b = frame[p + 2]
                var sum = 0f
                var total = 0f
                for (dy in -RADIUS..RADIUS) {
                    val qy = (cy + dy).coerceIn(0, mh - 1)
                    val sy = (cy + dy) - my
                    for (dx in -RADIUS..RADIUS) {
                        val qx = (cx + dx).coerceIn(0, mw - 1)
                        val sx = (cx + dx) - mx
                        val q = qy * mw + qx
                        val dr = r - guide[q * 3]
                        val dg = g - guide[q * 3 + 1]
                        val db = b - guide[q * 3 + 2]
                        val weight = exp(-(sx * sx + sy * sy) * spaceK - (dr * dr + dg * dg + db * db) * colourK)
                        sum += mask[q] * weight
                        total += weight
                    }
                }
                val m = if (total > MIN_WEIGHT) sum / total else mask[cy.coerceIn(0, mh - 1) * mw + cx.coerceIn(0, mw - 1)]
                out[y * w + x] = firm(m)
            }
        }
        return out
    }

    /** The smooth step from [FIRM_LOW] to [FIRM_HIGH]: a subject fully sharp, a background fully blurred. */
    fun firm(m: Float): Float {
        val t = ((m - FIRM_LOW) / (FIRM_HIGH - FIRM_LOW)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /** RGB floats (0 to 1, three a pixel) of ARGB [pixels]. */
    fun rgb(pixels: IntArray, count: Int = pixels.size): FloatArray {
        val out = FloatArray(count * 3)
        for (i in 0 until count) {
            val c = pixels[i]
            out[i * 3] = ((c shr 16) and 0xFF) / 255f
            out[i * 3 + 1] = ((c shr 8) and 0xFF) / 255f
            out[i * 3 + 2] = (c and 0xFF) / 255f
        }
        return out
    }

    /**
     * Where the subject's middle is in [mask] ([w]×[h]), as shares of the width and height, or
     * null when there is none; how far it moves between two looks tells whether the subject is
     * moving, so the models look again sooner.
     */
    fun centre(mask: FloatArray, w: Int, h: Int): Pair<Float, Float>? {
        var total = 0.0
        var sx = 0.0
        var sy = 0.0
        for (y in 0 until h) for (x in 0 until w) {
            val m = mask[y * w + x]
            if (m < 0.5f) continue
            total += m
            sx += m * (x + 0.5)
            sy += m * (y + 0.5)
        }
        if (total <= 0.0) return null
        return (sx / total / w).toFloat() to (sy / total / h).toFloat()
    }

    /** [mask] ([w]×[h]) as bytes for a GL texture, top row first. */
    fun bytes(mask: FloatArray, w: Int, h: Int): ByteArray =
        ByteArray(w * h) { (mask[it].coerceIn(0f, 1f) * 255f).roundToInt().toByte() }

    private const val MIN_WEIGHT = 1e-6f
}

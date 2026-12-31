package com.camoron.data.processing

import kotlin.math.sqrt

/**
 * Noise reduction for a merged RAW frame, before it is developed. Merging takes most of the noise
 * out, but local tone mapping then lifts the shadows by several stops, and whatever noise is left
 * there (mostly coloured speckle) would be lifted with them.
 *
 * Works on the half-size image of 2×2 blocks, so the colour filter needs no interpolation first:
 * 1. A variance-stabilising transform turns the sensor's noise (variance `scale·v + offset`) into
 *    the same strength at every brightness, so one setting suits shadows and highlights alike.
 * 2. Each block becomes brightness (the mean of its four values) and three colour differences.
 * 3. Brightness gets a light edge-preserving smoothing, colour a much stronger one guided by the
 *    brightness edges: the eye forgives soft colour, not soft detail.
 * 4. The four values are rebuilt and the transform undone.
 *
 * Pure arithmetic, free of Android types.
 */
internal object RawDenoise {

    /**
     * Denoises [raw] in place: [width]×[height] values, black level removed, out of [range] (as
     * [RawMath.Merge.result] gives them). [noiseScale] and [noiseOffset] describe one frame's noise
     * for values from 0 to 1; [frames] is how many frames the merge averaged.
     */
    fun apply(raw: FloatArray, width: Int, height: Int, range: Float, noiseScale: Float, noiseOffset: Float, frames: Int) {
        val bw = width / 2
        val bh = height / 2
        val s = noiseScale.coerceAtLeast(1e-7f)
        val o = noiseOffset.coerceAtLeast(0f)
        // After the transform one frame's noise has a deviation of 1; averaging divides it by √frames.
        val sigma = 1f / sqrt(frames.coerceAtLeast(1) * MERGE_EFFICIENCY)
        val lumaEpsilon = (LUMA_STRENGTH * sigma).let { it * it }
        val chromaEpsilon = (CHROMA_STRENGTH * sigma).let { it * it }
        fun forward(v: Float) = 2f / s * sqrt((s * (v / range).coerceAtLeast(0f) + o).coerceAtLeast(0f))
        fun inverse(u: Float): Float {
            val t = u * s / 2f
            return ((t * t - o) / s).coerceAtLeast(0f) * range
        }

        // Bands of block rows, each reading HALO extra rows either side (the filters reach that far),
        // so only a band's worth of working planes is ever held. Bands read the untouched input: the
        // output of each band is kept aside and written back once its neighbours no longer need the input.
        val capacity = bw * (BAND + 2 * HALO)
        val planes = Array(11) { FloatArray(capacity) }
        val (y, d1, d2, d3, tmp) = planes
        val w1 = planes[5]; val w2 = planes[6]; val w3 = planes[7]; val w4 = planes[8]; val w5 = planes[9]; val cleanY = planes[10]
        var pending: Pair<Int, FloatArray>? = null
        var start = 0
        while (start < bh) {
            val end = minOf(bh, start + BAND)
            val top = maxOf(0, start - HALO)
            val bottom = minOf(bh, end + HALO)
            val rows = bottom - top
            val n = bw * rows
            for (row in 0 until rows) for (bx in 0 until bw) {
                val i = 2 * (top + row) * width + 2 * bx
                val a = forward(raw[i])
                val b = forward(raw[i + 1])
                val c = forward(raw[i + width])
                val d = forward(raw[i + width + 1])
                val k = row * bw + bx
                // An orthogonal split (a Haar step), so every part carries the same noise.
                y[k] = (a + b + c + d) / 2f
                d1[k] = (a - b + c - d) / 2f
                d2[k] = (a + b - c - d) / 2f
                d3[k] = (a - b - c + d) / 2f
            }
            selfGuided(y, bw, rows, LUMA_RADIUS, lumaEpsilon, tmp, w1, w2, w3, cleanY, n)
            for (plane in listOf(d1, d2, d3)) guided(cleanY, plane, bw, rows, CHROMA_RADIUS, chromaEpsilon, tmp, w1, w2, w3, w4, w5, n)
            // The previous band's output can go in now: this band has read the rows it needed.
            pending?.let { (at, values) -> values.copyInto(raw, at) }
            val out = FloatArray((end - start) * 2 * width)
            for (by in start until end) for (bx in 0 until bw) {
                val k = (by - top) * bw + bx
                val yy = cleanY[k]
                val i = 2 * (by - start) * width + 2 * bx
                out[i] = inverse((yy + d1[k] + d2[k] + d3[k]) / 2f)
                out[i + 1] = inverse((yy - d1[k] + d2[k] - d3[k]) / 2f)
                out[i + width] = inverse((yy + d1[k] - d2[k] - d3[k]) / 2f)
                out[i + width + 1] = inverse((yy - d1[k] - d2[k] + d3[k]) / 2f)
            }
            pending = 2 * start * width to out
            start = end
        }
        pending?.let { (at, values) -> values.copyInto(raw, at) }
    }

    /** Self-guided filter of [src] into [out]: smooths what varies less than √[epsilon], keeps edges. */
    private fun selfGuided(
        src: FloatArray, w: Int, h: Int, r: Int, epsilon: Float,
        tmp: FloatArray, a: FloatArray, b: FloatArray, c: FloatArray, out: FloatArray, n: Int,
    ) {
        DetailMath.boxFilter(src, w, h, r, tmp, a)
        for (i in 0 until n) c[i] = src[i] * src[i]
        DetailMath.boxFilter(c, w, h, r, tmp, b)
        for (i in 0 until n) {
            val m = a[i]
            val variance = (b[i] - m * m).coerceAtLeast(0f)
            val k = variance / (variance + epsilon)
            c[i] = k
            out[i] = m * (1f - k)
        }
        DetailMath.boxFilter(c, w, h, r, tmp, a)
        DetailMath.boxFilter(out, w, h, r, tmp, b)
        for (i in 0 until n) out[i] = a[i] * src[i] + b[i]
    }

    /** Guided filter of [plane] (in place) following the edges of [guide]. */
    private fun guided(
        guide: FloatArray, plane: FloatArray, w: Int, h: Int, r: Int, epsilon: Float,
        tmp: FloatArray, meanG: FloatArray, meanP: FloatArray, meanGP: FloatArray, meanGG: FloatArray, scratch: FloatArray, n: Int,
    ) {
        DetailMath.boxFilter(guide, w, h, r, tmp, meanG)
        DetailMath.boxFilter(plane, w, h, r, tmp, meanP)
        for (i in 0 until n) scratch[i] = guide[i] * plane[i]
        DetailMath.boxFilter(scratch, w, h, r, tmp, meanGP)
        for (i in 0 until n) scratch[i] = guide[i] * guide[i]
        DetailMath.boxFilter(scratch, w, h, r, tmp, meanGG)
        for (i in 0 until n) {
            val mg = meanG[i]
            val variance = (meanGG[i] - mg * mg).coerceAtLeast(0f)
            val a = (meanGP[i] - mg * meanP[i]) / (variance + epsilon)
            meanGP[i] = a
            meanGG[i] = meanP[i] - a * mg
        }
        DetailMath.boxFilter(meanGP, w, h, r, tmp, meanG)
        DetailMath.boxFilter(meanGG, w, h, r, tmp, meanP)
        for (i in 0 until n) plane[i] = meanG[i] * guide[i] + meanP[i]
    }

    /** Share of a full average that a merge achieves, since moving or misaligned blocks count less. */
    private const val MERGE_EFFICIENCY = 0.7f
    private const val LUMA_RADIUS = 2
    private const val LUMA_STRENGTH = 0.6f
    private const val CHROMA_RADIUS = 6
    private const val CHROMA_STRENGTH = 4f
    private const val BAND = 128
    /** Rows each band reads beyond its own: the luma filter's reach plus the colour filter's. */
    private const val HALO = 2 * LUMA_RADIUS + 2 * CHROMA_RADIUS + 2
}

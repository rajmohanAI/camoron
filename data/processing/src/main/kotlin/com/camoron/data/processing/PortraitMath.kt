package com.camoron.data.processing

import com.camoron.domain.model.ImagePoint
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The pixel work behind Portrait, on plain float planes so it can be tested off the phone: refining
 * the person mask to follow the photo's edges, and blurring the background without letting the
 * person's colours bleed into it.
 */
internal object PortraitMath {

    /** Mean over a (2r+1)² box, edges clamped, in two running-sum passes. */
    fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        if (r <= 0) return src.copyOf()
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

    /**
     * Edge-aware smoothing of [input] steered by [guide] (He et al.'s guided filter): the coarse
     * mask from the model snaps to the outline of the person in the photo.
     */
    fun guidedFilter(guide: FloatArray, input: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val meanI = boxBlur(guide, w, h, r)
        val meanP = boxBlur(input, w, h, r)
        val corrIP = boxBlur(FloatArray(n) { guide[it] * input[it] }, w, h, r)
        val corrII = boxBlur(FloatArray(n) { guide[it] * guide[it] }, w, h, r)
        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val variance = corrII[i] - meanI[i] * meanI[i]
            val covariance = corrIP[i] - meanI[i] * meanP[i]
            a[i] = covariance / (variance + eps)
            b[i] = meanP[i] - a[i] * meanI[i]
        }
        val meanA = boxBlur(a, w, h, r)
        val meanB = boxBlur(b, w, h, r)
        return FloatArray(n) { meanA[it] * guide[it] + meanB[it] }
    }

    /** The person mask at [w]×[h], from the model's [probability] grid, following [guide]'s edges. */
    fun refineMask(probability: FloatArray, size: Int, guide: FloatArray, w: Int, h: Int): FloatArray {
        val coarse = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            coarse[y * w + x] = bilinear(probability, size, size, (x + 0.5f) * size / w - 0.5f, (y + 0.5f) * size / h - 0.5f)
        }
        val radius = max(2, (max(w, h) * GUIDE_RADIUS).roundToInt())
        val refined = guidedFilter(guide, coarse, w, h, radius, GUIDE_EPS)
        // Firm up the transition so the person is fully sharp and the background fully blurred.
        for (i in refined.indices) {
            val t = ((refined[i] - EDGE_LOW) / (EDGE_HIGH - EDGE_LOW)).coerceIn(0f, 1f)
            refined[i] = t * t * (3 - 2 * t)
        }
        return refined
    }

    /**
     * The background of linear-light [planes] blurred as a lens would, weighted by 1 − [mask] so the
     * person's colours don't spread into it (a normalised, premultiplied blur). Where there is no
     * background nearby the original pixel is kept.
     */
    fun blurBackground(planes: Array<FloatArray>, mask: FloatArray, w: Int, h: Int, radius: Int): Array<FloatArray> {
        val weight = FloatArray(w * h) { 1f - mask[it] }
        val total = repeatBlur(weight, w, h, radius)
        return Array(planes.size) { c ->
            val plane = planes[c]
            val sum = repeatBlur(FloatArray(w * h) { plane[it] * weight[it] }, w, h, radius)
            FloatArray(w * h) { i -> if (total[i] > MIN_WEIGHT) sum[i] / total[i] else plane[i] }
        }
    }

    /**
     * Portrait's live overlay for one viewfinder frame: [pixels] ([w]×[h] ARGB) come back with the
     * background blurred by [radius] and the subject ([mask], 1 sharp) left transparent, so the
     * sharp preview shows through. The blur is worked out at half size, which a blurred background
     * doesn't show and which makes it about four times quicker; the subject's outline still comes
     * from the full-size [mask], so the edge is as close as before.
     */
    fun liveOverlay(pixels: IntArray, w: Int, h: Int, mask: FloatArray, radius: Int): IntArray {
        val hw = (w + 1) / 2
        val hh = (h + 1) / 2
        val small = hw * hh
        val planes = Array(3) { FloatArray(small) }
        // Half-size subject: a cell counts as the subject if any of its pixels does, so the
        // subject's colours never spread into the blurred background.
        val subject = FloatArray(small)
        for (y in 0 until hh) for (x in 0 until hw) {
            var r = 0f
            var g = 0f
            var b = 0f
            var m = 0f
            var count = 0
            for (dy in 0..1) {
                val sy = 2 * y + dy
                if (sy >= h) continue
                for (dx in 0..1) {
                    val sx = 2 * x + dx
                    if (sx >= w) continue
                    val c = pixels[sy * w + sx]
                    r += LINEAR_TABLE[(c shr 16) and 0xFF]
                    g += LINEAR_TABLE[(c shr 8) and 0xFF]
                    b += LINEAR_TABLE[c and 0xFF]
                    m = max(m, mask[sy * w + sx])
                    count++
                }
            }
            val j = y * hw + x
            planes[0][j] = r / count
            planes[1][j] = g / count
            planes[2][j] = b / count
            subject[j] = m.coerceIn(0f, 1f)
        }
        val blurred = blurBackground(planes, subject, hw, hh, max(1, (radius + 1) / 2))
        val out = IntArray(w * h)
        for (y in 0 until h) {
            // Centre of this pixel on the half-size grid, edges clamped.
            val fy = ((y + 0.5f) / 2f - 0.5f).coerceIn(0f, (hh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, hh - 1)
            val ty = fy - y0
            for (x in 0 until w) {
                val i = y * w + x
                val alpha = ((1f - mask[i].coerceIn(0f, 1f)) * 255f + 0.5f).toInt()
                if (alpha == 0) continue
                val fx = ((x + 0.5f) / 2f - 0.5f).coerceIn(0f, (hw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(x0 + 1, hw - 1)
                val tx = fx - x0
                val a = y0 * hw + x0
                val bq = y0 * hw + x1
                val c = y1 * hw + x0
                val d = y1 * hw + x1
                fun sample(p: FloatArray): Int {
                    val top = p[a] + (p[bq] - p[a]) * tx
                    val bottom = p[c] + (p[d] - p[c]) * tx
                    return toSrgbFast(top + (bottom - top) * ty)
                }
                out[i] = (alpha shl 24) or (sample(blurred[0]) shl 16) or (sample(blurred[1]) shl 8) or sample(blurred[2])
            }
        }
        return out
    }

    /** Three box blurs of radius r/√3 each come close to a smooth, round lens blur of radius r. */
    private fun repeatBlur(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val r = max(1, (radius / 1.732f).roundToInt())
        return boxBlur(boxBlur(boxBlur(src, w, h, r), w, h, r), w, h, r)
    }

    /** Sample of [grid] at fractional pixel ([x], [y]), edges clamped. */
    fun bilinear(grid: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = cx.toInt().coerceAtMost(w - 2).coerceAtLeast(0)
        val y0 = cy.toInt().coerceAtMost(h - 2).coerceAtLeast(0)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val fx = cx - x0
        val fy = cy - y0
        val top = grid[y0 * w + x0] + (grid[y0 * w + x1] - grid[y0 * w + x0]) * fx
        val bottom = grid[y1 * w + x0] + (grid[y1 * w + x1] - grid[y1 * w + x0]) * fx
        return top + (bottom - top) * fy
    }

    /** Person probability per cell from the model's six class scores (background is class 0). */
    fun personProbability(logits: FloatArray, cells: Int, classes: Int): FloatArray = FloatArray(cells) { i ->
        val base = i * classes
        var top = logits[base]
        for (k in 1 until classes) top = max(top, logits[base + k])
        var total = 0f
        var background = 0f
        for (k in 0 until classes) {
            val e = kotlin.math.exp(logits[base + k] - top)
            total += e
            if (k == 0) background = e
        }
        1f - background / total
    }

    /** [grid] (n×n) turned [degrees] clockwise, a multiple of 90. */
    fun rotateSquare(grid: FloatArray, n: Int, degrees: Int): FloatArray {
        val turns = ((degrees / 90) % 4 + 4) % 4
        if (turns == 0) return grid.copyOf()
        return FloatArray(n * n) { i ->
            val x = i % n
            val y = i / n
            when (turns) {
                1 -> grid[(n - 1 - x) * n + y]
                2 -> grid[(n - 1 - y) * n + (n - 1 - x)]
                else -> grid[x * n + (n - 1 - y)]
            }
        }
    }

    /**
     * The one subject to keep sharp from [mask] (n×n, 0 to 1): the connected region under [seed]
     * (a cell index, where the user tapped) or else the largest, with its holes filled. Stray
     * patches elsewhere are dropped, so the background never shows torn sharp islands. A soft rim
     * two cells wide around the region keeps its edge values for the guided filter to refine.
     */
    fun isolate(mask: FloatArray, n: Int, seed: Int? = null): FloatArray {
        val solid = BooleanArray(n * n) { mask[it] > 0.5f }
        val label = IntArray(n * n) { -1 }
        val sizes = ArrayList<Int>()
        val stack = IntArray(n * n)
        for (start in solid.indices) {
            if (!solid[start] || label[start] >= 0) continue
            val id = sizes.size
            var top = 0
            var count = 0
            stack[top++] = start
            label[start] = id
            while (top > 0) {
                val i = stack[--top]
                count++
                val x = i % n
                val y = i / n
                for (j in neighbours(x, y, n)) if (j >= 0 && solid[j] && label[j] < 0) {
                    label[j] = id
                    stack[top++] = j
                }
            }
            sizes += count
        }
        if (sizes.isEmpty()) return FloatArray(n * n)
        val chosen = seed?.let { label.getOrNull(it) }?.takeIf { it >= 0 } ?: sizes.indices.maxBy { sizes[it] }
        val keep = BooleanArray(n * n) { label[it] == chosen }

        // Fill holes: background that can't reach the border is enclosed by the subject.
        val outside = BooleanArray(n * n)
        var top = 0
        for (i in 0 until n * n) {
            val x = i % n
            val y = i / n
            if ((x == 0 || y == 0 || x == n - 1 || y == n - 1) && !keep[i]) {
                outside[i] = true
                stack[top++] = i
            }
        }
        while (top > 0) {
            val i = stack[--top]
            for (j in neighbours(i % n, i / n, n)) if (j >= 0 && !keep[j] && !outside[j]) {
                outside[j] = true
                stack[top++] = j
            }
        }
        val near = dilate(keep, n, RIM)
        return FloatArray(n * n) { i ->
            when {
                keep[i] -> mask[i]
                !outside[i] -> 1f
                near[i] -> mask[i]
                else -> 0f
            }
        }
    }

    /**
     * Which of [subjects] (each n×n, 0 to 1) to keep: the one under [seed] if any covers it, else
     * the one nearest to it; with no seed, the biggest, favouring the middle of the frame.
     */
    fun pickSubject(subjects: List<FloatArray>, n: Int, seed: Int?): Int? {
        if (subjects.isEmpty()) return null
        if (seed != null) {
            subjects.indices.firstOrNull { subjects[it][seed] > 0.5f }?.let { return it }
            val sx = seed % n
            val sy = seed / n
            return subjects.indices.minBy { k -> nearest(subjects[k], n, sx, sy) }
        }
        return subjects.indices.maxBy { k ->
            var score = 0f
            val m = subjects[k]
            for (i in m.indices) if (m[i] > 0.5f) {
                val dx = (i % n + 0.5f) / n - 0.5f
                val dy = (i / n + 0.5f) / n - 0.5f
                score += 1f - (dx * dx + dy * dy)
            }
            score
        }
    }

    /** Squared distance in cells from ([x], [y]) to the nearest solid cell of [mask]. */
    private fun nearest(mask: FloatArray, n: Int, x: Int, y: Int): Int {
        var best = Int.MAX_VALUE
        for (i in mask.indices) if (mask[i] > 0.5f) {
            val dx = i % n - x
            val dy = i / n - y
            best = minOf(best, dx * dx + dy * dy)
        }
        return best
    }

    /**
     * Where a tap at ([x], [y]) on the camera's whole upright frame (width over height
     * [fullAspect]) lands in the photo once it is centre-cropped to [cropAspect] (width over
     * height; null for no crop). Null when the tap lies outside what the photo keeps.
     */
    fun focusInCrop(x: Float, y: Float, fullAspect: Float, cropAspect: Float?): ImagePoint? {
        var fx = x
        var fy = y
        if (cropAspect != null && fullAspect > 0f && cropAspect > 0f) {
            if (cropAspect < fullAspect) fx = (x - 0.5f) * fullAspect / cropAspect + 0.5f
            else fy = (y - 0.5f) * cropAspect / fullAspect + 0.5f
        }
        return if (fx in 0f..1f && fy in 0f..1f) ImagePoint(fx, fy) else null
    }

    /** The cell index of a point ([x], [y]) from 0 to 1 on an n×n grid. */
    fun cellAt(x: Float, y: Float, n: Int): Int =
        (y * n).toInt().coerceIn(0, n - 1) * n + (x * n).toInt().coerceIn(0, n - 1)

    private fun neighbours(x: Int, y: Int, n: Int) = intArrayOf(
        if (x > 0) y * n + x - 1 else -1,
        if (x < n - 1) y * n + x + 1 else -1,
        if (y > 0) (y - 1) * n + x else -1,
        if (y < n - 1) (y + 1) * n + x else -1,
    )

    private fun dilate(src: BooleanArray, n: Int, r: Int): BooleanArray {
        var cur = src
        repeat(r) {
            val next = cur.copyOf()
            for (i in cur.indices) if (cur[i]) for (j in neighbours(i % n, i / n, n)) if (j >= 0) next[j] = true
            cur = next
        }
        return cur
    }

    /** Share of the frame the person covers; too little means there is nobody to keep sharp. */
    fun coverage(probability: FloatArray): Float = probability.count { it > 0.5f }.toFloat() / probability.size

    fun toLinear(c: Int): Float = LINEAR_TABLE[c]

    fun toSrgb(v: Float): Int = (v.coerceIn(0f, 1f).pow(1f / GAMMA) * 255f + 0.5f).toInt()

    /** [toSrgb] by table lookup, close enough for the live viewfinder and far quicker per frame. */
    fun toSrgbFast(v: Float): Int = SRGB_TABLE[(v.coerceIn(0f, 1f) * (SRGB_STEPS - 1) + 0.5f).toInt()]

    private const val GAMMA = 2.2f
    private val LINEAR_TABLE = FloatArray(256) { (it / 255f).pow(GAMMA) }
    private const val SRGB_STEPS = 16384
    private val SRGB_TABLE = IntArray(SRGB_STEPS) { toSrgb(it / (SRGB_STEPS - 1f)) }

    /** Guided filter window, as a fraction of the long side of the working image. */
    private const val GUIDE_RADIUS = 0.008f
    private const val GUIDE_EPS = 1e-3f
    private const val EDGE_LOW = 0.3f
    private const val EDGE_HIGH = 0.7f
    private const val MIN_WEIGHT = 1e-3f
    /** Cells around the kept subject whose soft edge values survive [isolate]. */
    private const val RIM = 2
}

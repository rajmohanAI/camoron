package com.camoron.data.processing

import com.camoron.domain.model.ImagePoint
import kotlin.math.max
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
     * The cell (index on the n×n grid) of the most certain face in the person model's [logits]
     * ([cells] cells of [classes] scores; face skin is class 3), or null unless there clearly is
     * a face. The person model also answers "person" for burgers, fruit, cats and keyboards
     * (tested Dec 2026: a third of a burger photo); a confident face is what it never invents.
     */
    fun faceSeed(logits: FloatArray, cells: Int, classes: Int): Int? {
        var faceCells = 0
        var best = -1
        var bestP = 0f
        for (i in 0 until cells) {
            val base = i * classes
            var top = logits[base]
            var arg = 0
            for (k in 1 until classes) if (logits[base + k] > top) { top = logits[base + k]; arg = k }
            if (arg == FACE_CLASS) faceCells++
            var total = 0f
            for (k in 0 until classes) total += kotlin.math.exp(logits[base + k] - top)
            val face = kotlin.math.exp(logits[base + FACE_CLASS] - top) / total
            if (face > bestP) { bestP = face; best = i }
        }
        return best.takeIf { faceCells >= cells * MIN_FACE_SHARE && bestP >= MIN_FACE_CONFIDENCE }
    }

    /** [grid] (from×from) averaged down to to×to, [from] a multiple of [to]. */
    fun shrinkGrid(grid: FloatArray, from: Int, to: Int): FloatArray {
        val k = from / to
        val norm = 1f / (k * k)
        return FloatArray(to * to) { i ->
            val x0 = (i % to) * k
            val y0 = (i / to) * k
            var sum = 0f
            for (dy in 0 until k) for (dx in 0 until k) sum += grid[(y0 + dy) * from + x0 + dx]
            sum * norm
        }
    }

    /**
     * What to keep sharp (n×n, 0 to 1) or null: the object the tap-to-select model ([touch])
     * found under [seed] (a cell index: the tap, else the face, else the middle), joined with the
     * person under it when the person model is sure there is one ([person], whose hair and
     * clothes edges it draws well). Null when that covers less than [minCoverage] or nearly all
     * of the frame.
     */
    fun chooseKeep(touch: FloatArray, person: FloatArray?, n: Int, seed: Int, minCoverage: Float): FloatArray? {
        var keep = isolate(touch, n, seed)
        if (person != null && person[seed] > 0.5f) {
            val body = isolate(person, n, seed)
            val joined = FloatArray(n * n) { maxOf(keep[it], body[it]) }
            keep = isolate(joined, n, seed)
        }
        val share = coverage(keep)
        return keep.takeIf { share >= minCoverage && share <= MAX_COVERAGE }
    }

    /**
     * One finished Portrait viewfinder frame: [pixels] ([w]×[h] ARGB) with what [keep] (the n×n
     * grid over them) marks kept sharp, its edge snapped to these pixels, and the rest blurred by
     * [strength] (1 about f/1.8), all from these same pixels. Returns the new pixels and how much
     * of the frame the subject covers. The photo is made the same way, larger.
     */
    fun finishFrame(pixels: IntArray, w: Int, h: Int, keep: FloatArray, n: Int, strength: Float): Pair<IntArray, Float> {
        val guide = FloatArray(w * h) { i ->
            val c = pixels[i]
            (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f
        }
        val mask = refineMask(keep, n, guide, w, h)
        // The background is blurred at half size, which a blur doesn't show.
        val hw = (w + 1) / 2
        val hh = (h + 1) / 2
        val planes = Array(3) { FloatArray(hw * hh) }
        val weights = FloatArray(hw * hh)
        for (y in 0 until hh) for (x in 0 until hw) {
            var r = 0f
            var g = 0f
            var b = 0f
            var m = 0f
            var count = 0
            for (dy in 0..1) for (dx in 0..1) {
                val sx = 2 * x + dx
                val sy = 2 * y + dy
                if (sx >= w || sy >= h) continue
                val c = pixels[sy * w + sx]
                r += LINEAR_TABLE[(c shr 16) and 0xFF]
                g += LINEAR_TABLE[(c shr 8) and 0xFF]
                b += LINEAR_TABLE[c and 0xFF]
                m += mask[sy * w + sx]
                count++
            }
            val j = y * hw + x
            planes[0][j] = r / count
            planes[1][j] = g / count
            planes[2][j] = b / count
            weights[j] = m / count
        }
        val radius = max(1, (max(hw, hh) * BLUR_RADIUS * strength).roundToInt())
        val blurred = blurBackground(planes, weights, hw, hh, radius)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val fy = (y + 0.5f) / 2f - 0.5f
            for (x in 0 until w) {
                val i = y * w + x
                val c = pixels[i]
                val m = mask[i]
                if (m >= KEEP) {
                    out[i] = c
                    continue
                }
                val keepShare = m.coerceAtLeast(0f)
                val fx = (x + 0.5f) / 2f - 0.5f
                val r = LINEAR_TABLE[(c shr 16) and 0xFF] * keepShare + bilinear(blurred[0], hw, hh, fx, fy) * (1 - keepShare)
                val g = LINEAR_TABLE[(c shr 8) and 0xFF] * keepShare + bilinear(blurred[1], hw, hh, fx, fy) * (1 - keepShare)
                val b = LINEAR_TABLE[c and 0xFF] * keepShare + bilinear(blurred[2], hw, hh, fx, fy) * (1 - keepShare)
                out[i] = (c and 0xFF000000.toInt()) or (toSrgb(r) shl 16) or (toSrgb(g) shl 8) or toSrgb(b)
            }
        }
        return out to coverage(mask)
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

    private const val GAMMA = 2.2f
    private val LINEAR_TABLE = FloatArray(256) { (it / 255f).pow(GAMMA) }

    /** Guided filter window, as a fraction of the long side of the working image. */
    private const val GUIDE_RADIUS = 0.008f
    private const val GUIDE_EPS = 1e-3f
    private const val EDGE_LOW = 0.3f
    private const val EDGE_HIGH = 0.7f
    private const val MIN_WEIGHT = 1e-3f
    /** Blur radius as a fraction of the picture's long side, roughly an f/1.8 portrait lens. */
    const val BLUR_RADIUS = 0.012f
    /** Mask values from here up count as fully sharp, and the pixel is left untouched. */
    const val KEEP = 0.998f
    /** A subject filling nearly the whole frame is the scene itself, with nothing behind it to blur. */
    const val MAX_COVERAGE = 0.92f
    /** The person model's face-skin class. */
    private const val FACE_CLASS = 3
    /** Share of the frame that must be face, and how sure of it the model must be, to count as a person. */
    private const val MIN_FACE_SHARE = 0.002f
    private const val MIN_FACE_CONFIDENCE = 0.85f
    /** Cells around the kept subject whose soft edge values survive [isolate]. */
    private const val RIM = 2
}

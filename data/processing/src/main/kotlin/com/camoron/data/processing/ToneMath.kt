package com.camoron.data.processing

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Local tone mapping for a developed RAW merge, in the spirit of HDR+'s finish: the picture keeps
 * its highlights (the burst is exposed for them) and the shadows are opened region by region, so a
 * bright window and a dim room can both look right in one photo. Pure arithmetic, free of Android
 * types, so it is unit-testable and runs on the bench.
 *
 * Brightness is split, in log space, into a smooth base (the lighting) and the detail on top of it,
 * with an edge-aware guided filter ([BaseMap]) so the base follows strong edges and leaves no halos. Only the
 * base is compressed: the range of the lighting shrinks to fit the screen while every texture keeps
 * its contrast (a little more, in fact). Colour rides along by scaling red, green and blue together.
 */
internal object ToneMath {

    /**
     * How the base is moved: `base' = target + (base - mid) * compression`, with [compression] above
     * the middle and [shadowCompression] below it, detail scaled by [detail], and colour saturation
     * scaled by up to [saturation] to make up for the squeezed range.
     */
    class Plan(
        val mid: Float,
        val target: Float,
        val compression: Float,
        val shadowCompression: Float,
        val detail: Float,
        val saturation: Float,
    )

    /**
     * The smooth lighting under a picture, from a small copy of its log2 brightness ([low],
     * [lowWidth]×[lowHeight], each value covering [scale]×[scale] pixels of the full picture). A
     * guided filter works out, on the small copy, how much of each region is lighting; those
     * coefficients are read back per full-size pixel against its own brightness (the "fast guided
     * filter"), so the base still follows sharp edges at full size and leaves no halos, while the
     * work and memory are those of the small copy.
     */
    class BaseMap(low: FloatArray, private val lowWidth: Int, private val lowHeight: Int, private val scale: Int, radius: Int, epsilon: Float) {
        private val a = FloatArray(low.size)
        private val b = FloatArray(low.size)

        init {
            val n = low.size
            val tmp = FloatArray(n)
            val mean = FloatArray(n)
            val meanSq = FloatArray(n)
            DetailMath.boxFilter(low, lowWidth, lowHeight, radius, tmp, mean)
            for (i in 0 until n) a[i] = low[i] * low[i]
            DetailMath.boxFilter(a, lowWidth, lowHeight, radius, tmp, meanSq)
            for (i in 0 until n) {
                val m = mean[i]
                val variance = (meanSq[i] - m * m).coerceAtLeast(0f)
                val k = variance / (variance + epsilon)
                a[i] = k
                b[i] = m * (1f - k)
            }
            DetailMath.boxFilter(a, lowWidth, lowHeight, radius, tmp, mean)
            DetailMath.boxFilter(b, lowWidth, lowHeight, radius, tmp, meanSq)
            mean.copyInto(a)
            meanSq.copyInto(b)
        }

        /** Base (log2) at full-size pixel ([x], [y]) whose own log2 brightness is [log]. */
        fun at(x: Int, y: Int, log: Float): Float {
            val fx = ((x + 0.5f) / scale - 0.5f).coerceIn(0f, (lowWidth - 1).toFloat())
            val fy = ((y + 0.5f) / scale - 0.5f).coerceIn(0f, (lowHeight - 1).toFloat())
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val x1 = min(x0 + 1, lowWidth - 1)
            val y1 = min(y0 + 1, lowHeight - 1)
            val tx = fx - x0
            val ty = fy - y0
            fun lerp(p: FloatArray): Float {
                val top = p[y0 * lowWidth + x0] + (p[y0 * lowWidth + x1] - p[y0 * lowWidth + x0]) * tx
                val bottom = p[y1 * lowWidth + x0] + (p[y1 * lowWidth + x1] - p[y1 * lowWidth + x0]) * tx
                return top + (bottom - top) * ty
            }
            return lerp(a) * log + lerp(b)
        }

        /** The base over the small copy itself, for [plan]. */
        fun lowBase(low: FloatArray): FloatArray = FloatArray(low.size) { a[it] * low[it] + b[it] }
    }

    /** Log2 of a linear brightness, kept finite at and below black. */
    fun logOf(luminance: Float): Float = log2(max(luminance, FLOOR))

    /** Linear-light brightness of white-balanced linear sRGB. */
    fun luminance(r: Float, g: Float, b: Float): Float = LR * r + LG * g + LB * b

    /**
     * Works out the move from the base's own histogram (any sample of it, such as [BaseMap.lowBase]): the middle of the scene goes to a normal
     * photo's midtone, and the range is squeezed only as much as it takes to bring the brightest
     * regions under white and lift the darkest ones out of black. [exposure] is the shot's exposure
     * time in seconds times its ISO over 100, which tells a dim scene (long, high-ISO exposure) from a
     * bright one exposed short for its highlights; null when unknown.
     */
    fun plan(base: FloatArray, exposure: Float? = null): Plan {
        val bins = IntArray(HISTOGRAM_BINS)
        var i = 0
        while (i < base.size) {
            bins[binOf(base[i])]++
            i++
        }
        val total = bins.sum().coerceAtLeast(1)
        fun percentile(p: Float): Float {
            var running = 0
            for (k in bins.indices) {
                running += bins[k]
                if (running >= p * total) return LOG_MIN + (k + 0.5f) * (LOG_MAX - LOG_MIN) / HISTOGRAM_BINS
            }
            return LOG_MAX
        }
        val mid = percentile(0.5f)
        val high = percentile(HIGH_PERCENTILE)
        val low = percentile(LOW_PERCENTILE)
        // A dim scene should still look like evening, not daylight: its midtone lands lower.
        val dimness = exposure?.takeIf { it > 0f }?.let { min(0f, mid - log2(it) - log2(DIM_SCENE)) } ?: 0f
        val target = log2(MID_TARGET) + DARK_KEY * dimness
        // Squeeze the bright side under white; the dark side only as far as it takes to clear the shadow
        // floor, and never as hard, so shadows keep their depth instead of turning into flat grey.
        val highRoom = (log2(WHITE_TARGET) - target) / (high - mid).coerceAtLeast(0.01f)
        val lowRoom = (target - log2(SHADOW_TARGET)) / (mid - low).coerceAtLeast(0.01f)
        val compression = min(1f, highRoom).coerceAtLeast(MIN_COMPRESSION)
        val shadowCompression = min(1f, lowRoom).coerceAtLeast(MIN_SHADOW_COMPRESSION)
        val saturation = 1f + SATURATION_PER_SQUEEZE * (1f - compression)
        return Plan(mid, target, compression, shadowCompression, DETAIL_BOOST, saturation)
    }

    /**
     * Tone-maps one pixel in place in [rgb] (linear, white-balanced sRGB): [log] is its log2
     * brightness and [base] the lighting under it, from [BaseMap.at].
     */
    fun map(rgb: FloatArray, log: Float, base: Float, plan: Plan) {
        val detail = log - base
        val offset = base - plan.mid
        val mapped = plan.target + offset * (if (offset > 0f) plan.compression else plan.shadowCompression) + detail * plan.detail
        val gain = exp2(mapped - log)
        val y = exp2(mapped)
        // Extra colour fades out in deep shadow, where it would only colour the remaining noise.
        val shade = ((y - SATURATION_DARK) / (SATURATION_FULL - SATURATION_DARK)).coerceIn(0f, 1f)
        val saturation = 1f + (plan.saturation - 1f) * shade
        for (c in 0..2) rgb[c] = y + (rgb[c] * gain - y) * saturation
    }

    /**
     * Linear light to 8-bit sRGB with a soft shoulder, so bright colours roll off instead of
     * clipping flat, and a touch of mid-tone contrast like a camera's own photo.
     */
    fun srgbCurve(): IntArray = IntArray(CURVE_STEPS) { k ->
        val x = k.toDouble() / (CURVE_STEPS - 1) * CURVE_MAX
        // Shoulder: identity up to the knee, then eases towards 1 at CURVE_MAX.
        val linear = if (x <= KNEE) x else KNEE + (1 - KNEE) * (1 - exp(-(x - KNEE) / (1 - KNEE) * SHOULDER)) / (1 - exp(-SHOULDER * (CURVE_MAX - KNEE) / (1 - KNEE)))
        val srgb = if (linear <= 0.0031308) 12.92 * linear else 1.055 * Math.pow(linear, 1 / 2.4) - 0.055
        val s = srgb * srgb * (3 - 2 * srgb)
        ((srgb + (s - srgb) * CONTRAST) * 255 + 0.5).toInt().coerceIn(0, 255)
    }

    /** One channel through a curve from [srgbCurve]. */
    fun encode(curve: IntArray, linear: Float): Int =
        curve[(linear.coerceIn(0f, CURVE_MAX.toFloat()) / CURVE_MAX.toFloat() * (CURVE_STEPS - 1) + 0.5f).toInt()]

    private fun binOf(log: Float): Int =
        ((log - LOG_MIN) / (LOG_MAX - LOG_MIN) * HISTOGRAM_BINS).toInt().coerceIn(0, HISTOGRAM_BINS - 1)

    private fun log2(v: Float): Float = (ln(v.toDouble()) / LN2).toFloat()
    private fun exp2(v: Float): Float = exp(v.toDouble() * LN2).toFloat()

    private const val LN2 = 0.6931471805599453
    private const val LR = 0.2126f
    private const val LG = 0.7152f
    private const val LB = 0.0722f
    private const val FLOOR = 1f / 65536

    private const val HISTOGRAM_BINS = 512
    private const val LOG_MIN = -16f
    private const val LOG_MAX = 1f

    /** Where the middle of the scene lands (linear), about a normal photo's midtone. */
    private const val MID_TARGET = 0.16f
    /** The brightest regions (not specular points) land just under white. */
    private const val WHITE_TARGET = 0.6f
    private const val HIGH_PERCENTILE = 0.995f
    /** The darkest regions are lifted to at least this (linear). */
    private const val SHADOW_TARGET = 0.004f
    /**
     * Scenes whose middle, per unit of exposure, is darker than this count as dim (an evening room or
     * a bar); their midtone drops by [DARK_KEY] of each stop below it.
     */
    private const val DIM_SCENE = 0.1f
    private const val DARK_KEY = 0.25f
    /** Extra saturation for each unit of range squeezed out, as squeezing brightness also mutes colour. */
    private const val SATURATION_PER_SQUEEZE = 0.5f
    private const val LOW_PERCENTILE = 0.02f
    private const val MIN_COMPRESSION = 0.3f
    private const val MIN_SHADOW_COMPRESSION = 0.75f
    private const val SATURATION_DARK = 0.01f
    private const val SATURATION_FULL = 0.08f
    /** Local contrast: texture gets a little more contrast than the lighting it sits on. */
    private const val DETAIL_BOOST = 1.2f

    /** The small copy for [BaseMap] is this many times smaller than the picture each way. */
    const val BASE_SCALE = 8
    /** Guided filter window for [BaseMap], as a share of the picture's long side. */
    const val BASE_RADIUS_SHARE = 1f / 48
    /** Brightness variation (log2 units, squared) the base smooths over; stronger edges are kept. */
    const val BASE_EPSILON = 0.3f

    private const val CURVE_STEPS = 8192
    private const val CURVE_MAX = 2.0
    private const val KNEE = 0.8
    private const val SHOULDER = 1.0
    private const val CONTRAST = 0.3
}

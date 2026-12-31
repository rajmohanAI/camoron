package com.camoron.data.processing

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.math.sqrt
import kotlin.random.Random

/** The new finish for Detail mode: the noise-aware frame check, RAW noise reduction, tone mapping, sharpening. */
class RawFinishTest {

    @Test
    fun `a dim but steady frame lines up although noise is far over a quarter of the brightness`() {
        // Bench numbers from a real ISO 1143 burst: mean block 69, best-shift error 0.37 of it.
        assertThat(RawMath.linesUp(meanError = 0.37f * 69f, referenceMean = 69f, range = 959f, noiseScale = 0.0041f, noiseOffset = 2.5e-5f)).isTrue()
    }

    @Test
    fun `a frame of another scene still doesn't line up`() {
        assertThat(RawMath.linesUp(meanError = 0.9f * 600f, referenceMean = 600f, range = 959f, noiseScale = 3e-4f, noiseOffset = 1e-6f)).isFalse()
        // Bright, clean light: the old quarter-of-brightness rule still applies.
        assertThat(RawMath.linesUp(meanError = 0.3f * 2000f, referenceMean = 2000f, range = 959f, noiseScale = 3e-4f, noiseOffset = 1e-6f)).isFalse()
    }

    @Test
    fun `raw noise reduction removes grain from a flat patch and keeps its level`() {
        val width = 128
        val height = 96
        val range = 959f
        val scale = 0.004f
        val offset = 2.5e-5f
        val level = 60f
        val sigma = range * sqrt(scale * level / range + offset)
        val random = Random(5)
        val raw = FloatArray(width * height) { level + gaussian(random) * sigma }
        val before = deviation(raw)
        RawDenoise.apply(raw, width, height, range, scale, offset, frames = 1)
        assertThat(deviation(raw)).isLessThan(before * 0.6)
        assertThat(raw.average()).isWithin(level * 0.08).of(level.toDouble())
    }

    @Test
    fun `raw noise reduction keeps a strong edge`() {
        val width = 64
        val height = 64
        val raw = FloatArray(width * height) { i -> if (i % width < 32) 20f else 600f }
        RawDenoise.apply(raw, width, height, 959f, 0.001f, 1e-5f, frames = 8)
        assertThat(raw[10 * width + 28]).isWithin(5f).of(20f)
        assertThat(raw[10 * width + 36]).isWithin(20f).of(600f)
    }

    @Test
    fun `a scene with a bright window gets its highlights squeezed and its middle brought up`() {
        // Most of the picture dim (2^-7), a tenth very bright (2^-0.5).
        val base = FloatArray(1000) { if (it < 900) -7f else -0.5f }
        val plan = ToneMath.plan(base)
        assertThat(plan.compression).isLessThan(0.6f)
        assertThat(plan.target).isGreaterThan(plan.mid)
    }

    @Test
    fun `an evenly lit scene is left uncompressed`() {
        val random = Random(2)
        val plan = ToneMath.plan(FloatArray(1000) { -2.6f + random.nextFloat() - 0.5f })
        assertThat(plan.compression).isEqualTo(1f)
        assertThat(plan.shadowCompression).isEqualTo(1f)
    }

    @Test
    fun `a dim scene keeps a darker midtone than a bright one at the same raw level`() {
        val base = FloatArray(1000) { -5.5f }
        val dim = ToneMath.plan(base, exposure = 0.79f) // 1/15 s at ISO 1143
        val bright = ToneMath.plan(base, exposure = 0.0013f) // 1/300 s at ISO 40
        assertThat(dim.target).isLessThan(bright.target)
    }

    @Test
    fun `the base map follows a sharp edge at full size`() {
        val scale = ToneMath.BASE_SCALE
        val lw = 16
        val lh = 8
        val low = FloatArray(lw * lh) { if (it % lw < lw / 2) -6f else -1f }
        val map = ToneMath.BaseMap(low, lw, lh, scale, radius = 2, epsilon = ToneMath.BASE_EPSILON)
        // Either side of the edge, a pixel's base stays near its own side's level.
        assertThat(map.at(lw / 2 * scale - 2, 30, -6f)).isWithin(0.5f).of(-6f)
        assertThat(map.at(lw / 2 * scale + 1, 30, -1f)).isWithin(0.5f).of(-1f)
    }

    @Test
    fun `tone mapping keeps grey grey`() {
        val plan = ToneMath.Plan(mid = -5f, target = -2.6f, compression = 0.5f, shadowCompression = 1f, detail = 1.2f, saturation = 1.25f)
        val rgb = floatArrayOf(0.03f, 0.03f, 0.03f)
        val log = ToneMath.logOf(ToneMath.luminance(rgb[0], rgb[1], rgb[2]))
        ToneMath.map(rgb, log, log, plan)
        assertThat(rgb[0]).isWithin(1e-4f).of(rgb[1])
        assertThat(rgb[2]).isWithin(1e-4f).of(rgb[1])
        assertThat(rgb[1]).isGreaterThan(0.03f)
    }

    @Test
    fun `sharpening leaves flat areas and faint noise alone and crispens an edge`() {
        val width = 8
        val rows = 5
        val grey = (0xFF shl 24) or (100 shl 16) or (100 shl 8) or 100
        val flat = IntArray(width * rows) { grey }
        val out = IntArray(width * (rows - 2))
        RawMath.sharpenRows(flat, width, rows, out)
        assertThat(out.toSet()).containsExactly(grey)

        val white = (0xFF shl 24) or (200 shl 16) or (200 shl 8) or 200
        val edge = IntArray(width * rows) { if (it % width >= 4) white else grey }
        RawMath.sharpenRows(edge, width, rows, out)
        assertThat(out[width + 3] and 0xFF).isLessThan(100)
        assertThat(out[width + 4] and 0xFF).isGreaterThan(200)
    }

    private fun gaussian(random: Random): Float {
        var s = 0f
        repeat(12) { s += random.nextFloat() }
        return s - 6f
    }

    private fun deviation(values: FloatArray): Double {
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }
}

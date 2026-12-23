package com.camoron.data.processing

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PortraitMathTest {

    @Test
    fun `box blur keeps a flat image flat and spreads an edge`() {
        val flat = FloatArray(20 * 10) { 0.4f }
        assertThat(PortraitMath.boxBlur(flat, 20, 10, 3).all { kotlin.math.abs(it - 0.4f) < 1e-5f }).isTrue()

        val edge = FloatArray(20 * 10) { if (it % 20 < 10) 0f else 1f }
        val blurred = PortraitMath.boxBlur(edge, 20, 10, 2)
        assertThat(blurred[5 * 20 + 9]).isWithin(1e-5f).of(0.4f)
        assertThat(blurred[5 * 20 + 2]).isEqualTo(0f)
        assertThat(blurred[5 * 20 + 17]).isWithin(1e-5f).of(1f)
    }

    @Test
    fun `rotating a square grid four quarter turns gives it back`() {
        val grid = FloatArray(9) { it.toFloat() }
        // 0 1 2 / 3 4 5 / 6 7 8 turned clockwise is 6 3 0 / 7 4 1 / 8 5 2.
        assertThat(PortraitMath.rotateSquare(grid, 3, 90).toList()).containsExactly(6f, 3f, 0f, 7f, 4f, 1f, 8f, 5f, 2f).inOrder()
        assertThat(PortraitMath.rotateSquare(PortraitMath.rotateSquare(grid, 3, 90), 3, -90).toList()).isEqualTo(grid.toList())
        assertThat(PortraitMath.rotateSquare(grid, 3, 180).toList()).isEqualTo(grid.reversed().toList())
    }

    @Test
    fun `person probability is one minus the background share`() {
        // Background scores high in the first cell and low in the second.
        val logits = floatArrayOf(5f, 0f, 0f, 0f, 0f, 0f, -5f, 0f, 0f, 3f, 0f, 0f)
        val p = PortraitMath.personProbability(logits, 2, 6)
        assertThat(p[0]).isLessThan(0.1f)
        assertThat(p[1]).isGreaterThan(0.95f)
    }

    @Test
    fun `refined mask is sharp and sits on the photo's edge`() {
        // The person fills the left half of the photo; the model's grid is soft about the edge.
        val w = 512
        val h = 32
        val guide = FloatArray(w * h) { if (it % w < 256) 0.9f else 0.1f }
        val size = 128
        val probability = FloatArray(size * size) { val x = it % size; (0.5f - (x - 63.5f) / 6f).coerceIn(0f, 1f) }
        val mask = PortraitMath.refineMask(probability, size, guide, w, h)
        assertThat(mask[16 * w + 100]).isGreaterThan(0.99f)
        assertThat(mask[16 * w + 400]).isLessThan(0.01f)
        assertThat(mask[16 * w + 250]).isGreaterThan(0.9f)
        assertThat(mask[16 * w + 262]).isLessThan(0.1f)
    }

    @Test
    fun `background blur does not pull the person's colour into the background`() {
        val w = 40
        val h = 10
        // A bright person on the left, a dark background on the right.
        val plane = FloatArray(w * h) { if (it % w < 20) 1f else 0.1f }
        val mask = FloatArray(w * h) { if (it % w < 20) 1f else 0f }
        val blurred = PortraitMath.blurBackground(arrayOf(plane), mask, w, h, 6)[0]
        assertThat(blurred[5 * w + 21]).isWithin(1e-4f).of(0.1f)
        assertThat(blurred[5 * w + 35]).isWithin(1e-4f).of(0.1f)
    }

    /** An n×n mask with solid squares at the given (x0, y0, x1, y1) cells, x1 and y1 exclusive. */
    private fun squares(n: Int, vararg boxes: IntArray): FloatArray = FloatArray(n * n) { i ->
        val x = i % n
        val y = i / n
        if (boxes.any { x >= it[0] && y >= it[1] && x < it[2] && y < it[3] }) 1f else 0f
    }

    @Test
    fun `isolate keeps only the tapped region and drops stray patches`() {
        val n = 20
        val mask = squares(n, intArrayOf(2, 2, 8, 8), intArrayOf(12, 12, 18, 18))
        val tapped = PortraitMath.isolate(mask, n, seed = PortraitMath.cellAt(0.75f, 0.75f, n))
        assertThat(tapped[15 * n + 15]).isEqualTo(1f)
        assertThat(tapped[5 * n + 5]).isEqualTo(0f)

        // Without a tap the larger region wins.
        val big = squares(n, intArrayOf(1, 1, 10, 10), intArrayOf(14, 14, 17, 17))
        val kept = PortraitMath.isolate(big, n)
        assertThat(kept[5 * n + 5]).isEqualTo(1f)
        assertThat(kept[15 * n + 15]).isEqualTo(0f)
    }

    @Test
    fun `isolate fills holes inside the subject`() {
        val n = 20
        val mask = squares(n, intArrayOf(3, 3, 17, 17))
        for (y in 8 until 12) for (x in 8 until 12) mask[y * n + x] = 0f
        val kept = PortraitMath.isolate(mask, n)
        assertThat(kept[10 * n + 10]).isEqualTo(1f)
        assertThat(kept[0]).isEqualTo(0f)
    }

    @Test
    fun `a tap maps into the centre crop of a taller photo shape`() {
        // A 3:4 frame cropped to 9:16 keeps the middle 75% of its width.
        val inside = PortraitMath.focusInCrop(0.5f, 0.3f, 3f / 4, 9f / 16)!!
        assertThat(inside.x).isWithin(1e-4f).of(0.5f)
        assertThat(inside.y).isWithin(1e-4f).of(0.3f)
        val right = PortraitMath.focusInCrop(0.8f, 0.5f, 3f / 4, 9f / 16)!!
        assertThat(right.x).isWithin(1e-4f).of(0.9f)
        assertThat(PortraitMath.focusInCrop(0.95f, 0.5f, 3f / 4, 9f / 16)).isNull()
        assertThat(PortraitMath.focusInCrop(0.2f, 0.7f, 3f / 4, null)).isEqualTo(com.camoron.domain.model.ImagePoint(0.2f, 0.7f))
    }

    /** Class scores (6 a cell) making every cell [cls], certain. */
    private fun logits(n: Int, cls: (Int) -> Int) = FloatArray(n * n * 6) { i -> if (i % 6 == cls(i / 6)) 8f else 0f }

    @Test
    fun `a clear face counts as a person, a few unsure "person" cells don't`() {
        val n = 20
        // A face block in the middle.
        val face = logits(n) { c -> if (c % n in 8..11 && c / n in 8..11) 3 else 0 }
        val seed = PortraitMath.faceSeed(face, n * n, 6)!!
        assertThat(seed % n).isIn(8..11)
        // The person model's mistake on food: "clothes" and "others", no face.
        val burger = logits(n) { c -> if (c / n in 5..14) 4 else 0 }
        assertThat(PortraitMath.faceSeed(burger, n * n, 6)).isNull()
    }

    @Test
    fun `the kept subject is the object under the point, with the person there`() {
        val n = 10
        val touch = FloatArray(n * n) { i -> if (i % n in 3..6 && i / n in 2..8) 0.9f else 0f }
        val elsewhere = FloatArray(n * n) { i -> if (i % n == 0 && i / n in 0..2) 1f else 0f }
        val objects = FloatArray(n * n) { maxOf(touch[it], elsewhere[it]) }
        val seed = 5 * n + 4
        val keep = PortraitMath.chooseKeep(objects, null, n, seed, 0.01f)!!
        assertThat(keep[seed]).isEqualTo(0.9f)
        // A separate patch elsewhere is never kept.
        assertThat(keep[0]).isEqualTo(0f)
        // The person's hair above the object outline comes along.
        val person = FloatArray(n * n) { i -> if (i % n in 3..6 && i / n in 1..8) 0.95f else 0f }
        val withPerson = PortraitMath.chooseKeep(objects, person, n, seed, 0.01f)!!
        assertThat(withPerson[1 * n + 4]).isEqualTo(0.95f)
        // Too small, or nearly the whole frame: nothing to blur round.
        assertThat(PortraitMath.chooseKeep(objects, null, n, seed, 0.5f)).isNull()
        assertThat(PortraitMath.chooseKeep(FloatArray(n * n) { 1f }, null, n, seed, 0.01f)).isNull()
    }

    @Test
    fun `shrinking a grid averages its blocks`() {
        val grid = FloatArray(16) { if (it % 4 < 2 && it / 4 < 2) 1f else 0f }
        assertThat(PortraitMath.shrinkGrid(grid, 4, 2).toList()).containsExactly(1f, 0f, 0f, 0f).inOrder()
    }

    @Test
    fun `a finished frame keeps the subject's own pixels and blurs only the background`() {
        val w = 40
        val h = 30
        // Stripes everywhere; the subject is the middle block.
        val pixels = IntArray(w * h) { i -> if ((i % w) % 2 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        val n = 10
        val keep = FloatArray(n * n) { i -> if (i % n in 3..6 && i / n in 3..6) 1f else 0f }
        val (out, coverage) = PortraitMath.finishFrame(pixels, w, h, keep, n, 1f)
        assertThat(out).hasLength(w * h)
        // Inside the subject the stripes are untouched.
        assertThat(out[15 * w + 20]).isEqualTo(pixels[15 * w + 20])
        assertThat(out[15 * w + 21]).isEqualTo(pixels[15 * w + 21])
        // In the corner they are blurred to grey.
        val corner = (out[2 * w + 2] shr 16) and 0xFF
        assertThat(corner).isIn(60..230)
        assertThat(coverage).isWithin(0.08f).of(0.16f)
    }
}

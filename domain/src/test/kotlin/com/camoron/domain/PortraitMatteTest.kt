package com.camoron.domain

import com.camoron.domain.portrait.PortraitMatte
import com.camoron.domain.portrait.PortraitMotionCheck
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PortraitMatteTest {

    @Test
    fun `a still subject gets a clean edge, far tighter than the stretched mask`() {
        // Raja's samples (22 Dec 2026): a statue on a table, sharp blocks of table round it.
        val r = PortraitMotionCheck.run()
        assertThat(r.croppedSubject).isLessThan(0.01f)
        assertThat(r.sharpBackground).isLessThan(0.004f)
        assertThat(r.croppedSubject + r.sharpBackground).isLessThan((r.croppedStretched + r.sharpStretched) * 0.5f)
    }

    @Test
    fun `grain and a shaking hand don't tear the edge`() {
        val r = PortraitMotionCheck.run(noise = 0.03f, shake = 2f)
        assertThat(r.croppedSubject).isLessThan(0.03f)
        assertThat(r.sharpBackground).isLessThan(0.01f)
    }

    @Test
    fun `a subject that moved a little since its mask still lines up`() {
        val r = PortraitMotionCheck.run(speed = 2f)
        assertThat(r.croppedSubject).isLessThan(r.croppedStretched)
        assertThat(r.croppedSubject).isLessThan(0.06f)
        assertThat(r.sharpBackground).isLessThan(0.02f)
    }

    @Test
    fun `the matte never leaves a sharp block in the background`() {
        val w = 120
        val h = 160
        val truth = PortraitMotionCheck.subject(w, h, w * 0.5f, h * 0.42f)
        val rgb = PortraitMotionCheck.frame(w, h, truth, w * 0.5f, h * 0.42f)
        // A mask off by a whole cell, as a late mask is.
        val mask = PortraitMotionCheck.modelMask(PortraitMotionCheck.subject(w, h, w * 0.5f + 4, h * 0.42f), w, h, 4)
        val guide = PortraitMotionCheck.shrink(rgb, w, h, 4)
        val matte = PortraitMatte.upsample(mask, guide, w / 4, h / 4, rgb, w, h)
        // Every sharp pixel is the subject's or right against it (within a mask cell).
        for (y in 0 until h) for (x in 0 until w) {
            if (matte[y * w + x] < 0.5f || truth[y * w + x] >= 0.5f) continue
            var near = false
            for (dy in -4..4) for (dx in -4..4) {
                val xx = (x + dx).coerceIn(0, w - 1)
                val yy = (y + dy).coerceIn(0, h - 1)
                if (truth[yy * w + xx] >= 0.5f) near = true
            }
            assertThat(near).isTrue()
        }
    }

    @Test
    fun `firm makes the subject fully sharp and the background fully blurred`() {
        assertThat(PortraitMatte.firm(0.1f)).isEqualTo(0f)
        assertThat(PortraitMatte.firm(0.9f)).isEqualTo(1f)
        assertThat(PortraitMatte.firm(0.5f)).isWithin(1e-4f).of(0.5f)
    }

    @Test
    fun `the subject's centre moves with it`() {
        val w = 40
        val h = 40
        val left = FloatArray(w * h) { if (it % w < 10) 1f else 0f }
        val (x, y) = PortraitMatte.centre(left, w, h)!!
        assertThat(x).isWithin(0.01f).of(0.125f)
        assertThat(y).isWithin(0.01f).of(0.5f)
        assertThat(PortraitMatte.centre(FloatArray(w * h), w, h)).isNull()
    }
}

package com.camoron.domain

import com.camoron.domain.model.PhotoAdjustments
import com.camoron.domain.model.ZoomPreset
import com.camoron.domain.portrait.PortraitAutoBlur
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PortraitAutoBlurTest {

    private fun mask(coverage: Float, size: Int = 1000) = FloatArray(size) { if (it < size * coverage) 1f else 0f }

    @Test
    fun `a closer subject gets a softer background`() {
        val far = PortraitAutoBlur.apertureFor(0.03f)
        val half = PortraitAutoBlur.apertureFor(0.12f)
        val close = PortraitAutoBlur.apertureFor(0.3f)
        assertThat(far).isGreaterThan(half)
        assertThat(half).isGreaterThan(close)
        assertThat(PortraitAutoBlur.apertureFor(0f)).isEqualTo(4.0f)
        assertThat(PortraitAutoBlur.apertureFor(0.2f)).isWithin(0.01f).of(1.8f)
        assertThat(PortraitAutoBlur.apertureFor(0.9f)).isEqualTo(1.4f)
    }

    @Test
    fun `coverage is the share of the frame the subject fills`() {
        assertThat(PortraitAutoBlur.coverage(mask(0.25f))).isWithin(0.001f).of(0.25f)
        assertThat(PortraitAutoBlur.coverage(FloatArray(0))).isEqualTo(0f)
    }

    @Test
    fun `the blur eases to a new subject instead of jumping`() {
        val blur = PortraitAutoBlur()
        assertThat(blur.step(1_000_000_000L)).isEqualTo(PhotoAdjustments.DEFAULT_APERTURE)
        blur.onSubject(mask(0.5f))
        val frame = 33_000_000L
        val first = blur.step(1_000_000_000L + frame)
        assertThat(first).isLessThan(PhotoAdjustments.DEFAULT_APERTURE)
        assertThat(first).isGreaterThan(1.6f)
        var f = first
        for (i in 2..30) f = blur.step(1_000_000_000L + frame * i)
        assertThat(f).isWithin(0.02f).of(1.4f)
        assertThat(blur.aperture).isEqualTo(f)
    }

    @Test
    fun `reset goes back to the starting blur`() {
        val blur = PortraitAutoBlur()
        blur.onSubject(mask(0.01f))
        blur.step(1L)
        blur.step(2_000_000_000L)
        assertThat(blur.aperture).isGreaterThan(3f)
        blur.reset()
        assertThat(blur.aperture).isEqualTo(PhotoAdjustments.DEFAULT_APERTURE)
    }

    @Test
    fun `portrait offers three zoom buttons from 1x up`() {
        val all = listOf(0.6f, 1f, 2f, 3f, 5f, 10f).map { ZoomPreset(it, "0", it) }
        assertThat(PortraitAutoBlur.zoomPresets(all).map { it.label }).containsExactly(1f, 2f, 3f).inOrder()
        val small = listOf(0.5f, 1f, 2f).map { ZoomPreset(it, "0", it) }
        assertThat(PortraitAutoBlur.zoomPresets(small).map { it.label }).containsExactly(1f, 2f).inOrder()
    }
}

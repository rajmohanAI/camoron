package com.camoron.feature.camera

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MoreWheelTest {

    @Test
    fun `turning to an entry puts it in the slot, for long and short wheels`() {
        for (count in listOf(2, 4, 9, 11, 14)) {
            var rotation = 0f
            for (index in (0 until count) + (count - 1 downTo 0)) {
                rotation = MoreWheel.rotationToFocus(index, count, rotation)
                assertThat(MoreWheel.focusedIndex(count, rotation)).isEqualTo(index)
                assertThat(MoreWheel.angleOf(index, count, rotation)).isWithin(0.01f).of(0f)
                assertThat(MoreWheel.isVisible(index, count, rotation)).isTrue()
            }
        }
    }

    @Test
    fun `a full wheel turns the short way round past the last entry`() {
        val count = 11
        val step = MoreWheel.step(count)
        val atLast = MoreWheel.rotationToFocus(count - 1, count, 0f)
        assertThat(atLast).isWithin(0.01f).of(-step)
        assertThat(MoreWheel.focusedIndex(count, atLast)).isEqualTo(count - 1)
        assertThat(MoreWheel.focusedIndex(count, 360f * 3 + step * 2)).isEqualTo(2)
    }

    @Test
    fun `a short wheel stops at its ends`() {
        val count = 4
        val step = MoreWheel.step(count)
        assertThat(MoreWheel.wraps(count)).isFalse()
        assertThat(MoreWheel.clamp(count, -50f)).isEqualTo(0f)
        assertThat(MoreWheel.clamp(count, 1000f)).isEqualTo(3 * step)
        assertThat(MoreWheel.focusedIndex(count, 1000f)).isEqualTo(3)
    }

    @Test
    fun `snapping lands on the nearest entry`() {
        val count = 11
        val step = MoreWheel.step(count)
        assertThat(MoreWheel.snap(count, step * 2.4f)).isWithin(0.01f).of(step * 2)
        assertThat(MoreWheel.snap(count, step * 2.6f)).isWithin(0.01f).of(step * 3)
    }

    @Test
    fun `about half the entries show at once and spacing never gets cramped`() {
        assertThat(MoreWheel.step(3)).isEqualTo(36f)
        val count = 11
        val visible = (0 until count).count { MoreWheel.isVisible(it, count, 0f) }
        assertThat(visible).isIn(5..6)
    }

    @Test
    fun `wheel offers only the More modes this phone can do`() {
        val available = CaptureMode.entries.toSet() - CaptureMode.SKY - CaptureMode.DUAL
        assertThat(MoreWheel.modes(available)).containsNoneOf(CaptureMode.SKY, CaptureMode.DUAL, CaptureMode.PHOTO)
        assertThat(MoreWheel.modes(available)).contains(CaptureMode.PANORAMA)
    }

    @Test
    fun `angles fold into a half turn either way`() {
        assertThat(MoreWheel.normalise(190f)).isEqualTo(-170f)
        assertThat(MoreWheel.normalise(-190f)).isEqualTo(170f)
        assertThat(MoreWheel.normalise(720f)).isEqualTo(0f)
    }
}

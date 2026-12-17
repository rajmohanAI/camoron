package com.camoron.feature.camera

import com.camoron.domain.model.Histogram
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DialScalesTest {

    @Test
    fun `iso dial clicks in third stops between the camera limits`() {
        val scale = DialScales.iso(100..3200)
        assertThat(scale.stops.map { it.value }).containsExactly(
            100L, 125L, 160L, 200L, 250L, 320L, 400L, 500L, 640L, 800L, 1000L, 1250L, 1600L, 2000L, 2500L, 3200L,
        ).inOrder()
        assertThat(scale.stops.filter { it.major }.map { it.label }).containsExactly("100", "200", "400", "800", "1600", "3200").inOrder()
    }

    @Test
    fun `odd camera limits become the dial ends`() {
        val scale = DialScales.iso(55..7000)
        assertThat(scale.stops.first().value).isEqualTo(55L)
        assertThat(scale.stops.last().value).isEqualTo(7000L)
        assertThat(scale.stops.map { it.value }).isInOrder()
    }

    @Test
    fun `shutter dial reads like a camera and keeps whole stops marked`() {
        val scale = DialScales.shutter(125_000L..1_000_000_000L) // 1/8000 to 1 s
        assertThat(scale.stops.first().label).isEqualTo("1/8000")
        assertThat(scale.stops.last().label).isEqualTo("1s")
        assertThat(scale.stops.filter { it.major }.map { it.label }).containsAtLeast("1/1000", "1/125", "1/60", "1/8", "0.5s").inOrder()
        assertThat(scale.stops.map { it.value }).containsNoDuplicates()
    }

    @Test
    fun `nearest click is found by ratio`() {
        val scale = DialScales.iso(100..3200)
        assertThat(scale[scale.indexOf(390)].value).isEqualTo(400L)
        assertThat(scale[scale.indexOf(10_000)].value).isEqualTo(3200L)
        assertThat(scale[99].value).isEqualTo(3200L)
    }

    @Test
    fun `ev dial uses the camera steps and marks whole stops`() {
        val scale = DialScales.ev(-6..6, 1f / 3)
        assertThat(scale.stops).hasSize(13)
        assertThat(scale.stops.filter { it.major }.map { it.label }).containsExactly("-2.0", "-1.0", "0.0", "+1.0", "+2.0").inOrder()
        assertThat(scale.indexOf(0)).isEqualTo(6)
    }

    @Test
    fun `kelvin dial covers the white balance range in 100 K clicks`() {
        val scale = DialScales.kelvin()
        assertThat(scale.stops.first().value).isEqualTo(2000L)
        assertThat(scale.stops.last().value).isEqualTo(10000L)
        assertThat(scale[scale.indexOf(5530)].value).isEqualTo(5500L)
    }

    @Test
    fun `meter reads middle grey as zero, dark as minus and bright as plus`() {
        fun at(bin: Int) = Histogram(IntArray(64).also { it[bin] = 1000 })
        assertThat(ExposureMeter.offsetEv(at(29))!!).isWithin(0.3f).of(0f)
        assertThat(ExposureMeter.offsetEv(at(10))!!).isLessThan(-1.5f)
        assertThat(ExposureMeter.offsetEv(at(63))!!).isGreaterThan(1.5f)
        assertThat(ExposureMeter.offsetEv(Histogram(IntArray(64)))).isNull()
    }

    @Test
    fun `meter reading rounds to thirds`() {
        assertThat(ExposureMeter.format(0.7f)).isEqualTo("+0.7")
        assertThat(ExposureMeter.format(-1.25f)).isEqualTo("−1.3")
        assertThat(ExposureMeter.format(0.05f)).isEqualTo("0.0")
    }
}

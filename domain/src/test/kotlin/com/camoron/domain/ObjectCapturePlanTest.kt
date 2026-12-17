package com.camoron.domain

import com.camoron.domain.model.ObjectCapturePlan
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.math.PI

class ObjectCapturePlanTest {

    private fun deg(d: Float) = (d * PI / 180).toFloat()

    @Test
    fun `the first photo is due straight away`() {
        assertThat(ObjectCapturePlan.due(0f, emptySet())).isEqualTo(0)
    }

    @Test
    fun `a taken slot is not taken again`() {
        assertThat(ObjectCapturePlan.due(deg(1f), setOf(0))).isNull()
    }

    @Test
    fun `between two angles nothing is due`() {
        // Halfway between 0° and 15°.
        assertThat(ObjectCapturePlan.due(deg(7.5f), setOf(0))).isNull()
    }

    @Test
    fun `each 15 degrees is the next slot, either way round`() {
        assertThat(ObjectCapturePlan.due(deg(15f), setOf(0))).isEqualTo(1)
        assertThat(ObjectCapturePlan.due(deg(-15f), setOf(0))).isEqualTo(23)
        assertThat(ObjectCapturePlan.due(deg(359f), setOf(0))).isNull()
        assertThat(ObjectCapturePlan.due(deg(346f), setOf(0))).isEqualTo(23)
    }

    @Test
    fun `a full circle fills every slot`() {
        val taken = mutableSetOf<Int>()
        var angle = 0f
        while (angle < 360f) {
            ObjectCapturePlan.due(deg(angle), taken)?.let { taken += it }
            angle += 1f
        }
        assertThat(ObjectCapturePlan.complete(taken)).isTrue()
        assertThat(taken).hasSize(ObjectCapturePlan.SHOTS)
    }

    @Test
    fun `slot angles name the files`() {
        assertThat(ObjectCapturePlan.degrees(0)).isEqualTo(0)
        assertThat(ObjectCapturePlan.degrees(1)).isEqualTo(15)
        assertThat(ObjectCapturePlan.degrees(23)).isEqualTo(345)
    }
}

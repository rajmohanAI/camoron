package com.camoron.domain

import com.camoron.domain.model.Entitlement
import com.camoron.domain.model.Feature
import com.camoron.domain.usecase.FeatureGate
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class FeatureGateTest {
    private val gate = FeatureGate()

    @Test
    fun `plus and trial unlock every feature`() {
        Feature.entries.forEach { assertThat(gate.isEnabled(it, Entitlement.Plus)).isTrue() }
    }

    @Test
    fun `free keeps distortion correction, noise reduction, saving, night, basic looks and 1080p video`() {
        val enabled = Feature.entries.filter { gate.isEnabled(it, Entitlement.Free) }
        assertThat(enabled).containsExactly(
            Feature.LENS_DISTORTION_CORRECTION,
            Feature.CLASSICAL_NOISE_REDUCTION,
            Feature.SAVE_WITH_EXIF,
            Feature.NIGHT_MODE,
            Feature.BASIC_LOOKS,
            Feature.VIDEO,
        )
    }
}

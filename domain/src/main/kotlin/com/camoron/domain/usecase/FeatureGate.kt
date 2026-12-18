package com.camoron.domain.usecase

import com.camoron.domain.model.Entitlement
import com.camoron.domain.model.Feature
import javax.inject.Inject

/** Single source of truth for which features stay open once the free trial has ended. */
class FeatureGate @Inject constructor() {

    fun isEnabled(feature: Feature, entitlement: Entitlement): Boolean = when (entitlement) {
        Entitlement.Plus -> true
        Entitlement.Free -> feature in FREE_FEATURES
    }

    companion object {
        /**
         * The Free tier: what keeps working after the 90-day trial without Camoron Plus. Every
         * other [Feature] is Plus. This is the one list to edit when the Free/Plus split changes.
         */
        val FREE_FEATURES: Set<Feature> = setOf(
            Feature.LENS_DISTORTION_CORRECTION,
            Feature.CLASSICAL_NOISE_REDUCTION,
            Feature.SAVE_WITH_EXIF,
            Feature.NIGHT_MODE,
            Feature.BASIC_LOOKS,
            Feature.VIDEO,
        )
    }
}

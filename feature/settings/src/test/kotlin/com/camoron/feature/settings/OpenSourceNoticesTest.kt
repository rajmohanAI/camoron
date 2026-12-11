package com.camoron.feature.settings

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OpenSourceNoticesTest {
    private val sample = """
        {"libraries":[
          {"uniqueId":"androidx.core:core","artifactVersion":"1.15.0","name":"Core","website":"https://developer.android.com/jetpack/androidx/releases/core","licenses":["Apache-2.0"]},
          {"uniqueId":"androidx.core:core-ktx","artifactVersion":"1.15.0","name":"Core","licenses":["Apache-2.0"]},
          {"uniqueId":"camoron.notices:real-esrgan","artifactVersion":"","name":"Real-ESRGAN","description":"AI zoom model.","website":"https://github.com/xinntao/Real-ESRGAN","licenses":["BSD-3-Clause-Real-ESRGAN"]},
          {"uniqueId":"com.example:mystery","name":"","licenses":["Unknown-1"]},
          {"uniqueId":"camoron.notices:d3-celestial","name":"d3-celestial star data","licenses":["BSD-3-Clause-d3-celestial"]}
        ],
        "licenses":{
          "Apache-2.0":{"name":"Apache License 2.0","url":"https://spdx.org/licenses/Apache-2.0.html","content":"Apache License\nVersion 2.0"},
          "BSD-3-Clause-Real-ESRGAN":{"name":"BSD 3-Clause License","content":"Copyright (c) 2021, Xintao Wang"},
          "BSD-3-Clause-d3-celestial":{"name":"BSD 3-Clause License","url":"https://github.com/ofrohn/d3-celestial/blob/master/LICENSE","content":"  "}
        }}
    """.trimIndent()

    @Test
    fun modelsAndDataComeFirstThenLibrariesByName() {
        val names = OpenSourceNotices.parse(sample).map { it.name }
        assertThat(names).containsExactly("d3-celestial star data", "Real-ESRGAN", "Core", "mystery").inOrder()
    }

    @Test
    fun licenceTextIsAttachedAndBlankTextFallsBackToTheLink() {
        val notices = OpenSourceNotices.parse(sample).associateBy { it.id }
        assertThat(notices.getValue("camoron.notices:real-esrgan").licences.single().text).contains("Xintao Wang")
        val d3 = notices.getValue("camoron.notices:d3-celestial").licences.single()
        assertThat(d3.text).isNull()
        assertThat(d3.url).isEqualTo("https://github.com/ofrohn/d3-celestial/blob/master/LICENSE")
    }

    @Test
    fun unknownLicencesStillShowTheirName() {
        val mystery = OpenSourceNotices.parse(sample).single { it.id == "com.example:mystery" }
        assertThat(mystery.licences.single().name).isEqualTo("Unknown-1")
        assertThat(mystery.isModelOrData).isFalse()
    }

    @Test
    fun brokenInputGivesAnEmptyList() {
        assertThat(OpenSourceNotices.parse("[]")).isEmpty()
    }
}

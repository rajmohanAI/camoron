package com.camoron.domain

import com.camoron.domain.model.Entitlement
import com.camoron.domain.model.TrialStatus
import com.camoron.domain.model.TrialStatus.Companion.DAY_MILLIS
import com.camoron.domain.repository.TrialRepository
import com.camoron.domain.usecase.ObserveTrial
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class TrialTest {
    private val start = 1_000_000_000_000L

    @Test
    fun `the trial lasts 90 days`() {
        assertThat(TrialStatus.TRIAL_DAYS).isEqualTo(90)
        assertThat(TrialStatus.at(start, start).daysLeft).isEqualTo(90)
        assertThat(TrialStatus.at(start, start).endsAtMillis).isEqualTo(start + 90 * DAY_MILLIS)
    }

    @Test
    fun `days left count down and the last hours still count as a day`() {
        assertThat(TrialStatus.at(start, start + 1).daysLeft).isEqualTo(90)
        assertThat(TrialStatus.at(start, start + DAY_MILLIS).daysLeft).isEqualTo(89)
        assertThat(TrialStatus.at(start, start + 90 * DAY_MILLIS - 1).daysLeft).isEqualTo(1)
    }

    @Test
    fun `every feature is open during the trial and only free ones after`() {
        assertThat(TrialStatus.at(start, start + 89 * DAY_MILLIS).entitlement).isEqualTo(Entitlement.Plus)
        val ended = TrialStatus.at(start, start + 90 * DAY_MILLIS)
        assertThat(ended.active).isFalse()
        assertThat(ended.daysLeft).isEqualTo(0)
        assertThat(ended.entitlement).isEqualTo(Entitlement.Free)
    }

    @Test
    fun `buying plus keeps everything open after the trial`() {
        assertThat(TrialStatus.at(start, start + 400 * DAY_MILLIS, purchased = true).entitlement).isEqualTo(Entitlement.Plus)
    }

    @Test
    fun `a clock set before the start can't stretch the trial`() {
        assertThat(TrialStatus.at(start, start - 30 * DAY_MILLIS).daysLeft).isEqualTo(90)
    }

    @Test
    fun `observe trial reports the stored start`() = runTest {
        val repo = object : TrialRepository {
            override val trialStartedAtMillis = flowOf(start)
        }
        val status = ObserveTrial(repo, now = { start + 100 * DAY_MILLIS })().first()
        assertThat(status.entitlement).isEqualTo(Entitlement.Free)
    }

    @Test
    fun `observe trial unlocks everything once plus is bought after the trial`() = runTest {
        val repo = object : TrialRepository {
            override val trialStartedAtMillis = flowOf(start)
        }
        val owned = kotlinx.coroutines.flow.MutableStateFlow(false)
        val observe = ObserveTrial(repo, { start + 100 * DAY_MILLIS }, owned)
        assertThat(observe().first().entitlement).isEqualTo(Entitlement.Free)
        owned.value = true
        val status = observe().first()
        assertThat(status.purchased).isTrue()
        assertThat(status.entitlement).isEqualTo(Entitlement.Plus)
    }
}

package com.camoron.domain.repository

import kotlinx.coroutines.flow.Flow

/**
 * When the free trial started. For MVP0 this is kept on the phone only (it starts on first launch
 * and starts again if the app's data is cleared); Play Billing will replace it.
 */
interface TrialRepository {
    /** The trial's start, in epoch milliseconds; reading it the first time starts the trial. */
    val trialStartedAtMillis: Flow<Long>
}

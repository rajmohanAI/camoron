package com.camoron.domain.usecase

import com.camoron.domain.model.TrialStatus
import com.camoron.domain.repository.TrialRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import javax.inject.Inject

/**
 * The trial's status, updated as days pass (also while the app stays open), so the Profile countdown
 * and the lock at the end follow the clock.
 */
open class ObserveTrial(
    private val trial: TrialRepository,
    private val now: () -> Long,
) {
    @Inject constructor(trial: TrialRepository) : this(trial, System::currentTimeMillis)

    @OptIn(ExperimentalCoroutinesApi::class)
    open operator fun invoke(): Flow<TrialStatus> = trial.trialStartedAtMillis
        .distinctUntilChanged()
        .flatMapLatest { start ->
            flow {
                while (true) {
                    val status = TrialStatus.at(start, now())
                    emit(status)
                    if (!status.active) break
                    delay(RECHECK_MILLIS)
                }
            }
        }
        .distinctUntilChanged()

    private companion object {
        /** Days are counted to the hour; a recheck now and then is plenty. */
        const val RECHECK_MILLIS = 60L * 60 * 1000
    }
}

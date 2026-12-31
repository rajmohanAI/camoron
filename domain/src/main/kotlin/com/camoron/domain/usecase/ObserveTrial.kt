package com.camoron.domain.usecase

import com.camoron.domain.model.PlusOwnership
import com.camoron.domain.model.TrialStatus
import com.camoron.domain.repository.PurchaseRepository
import com.camoron.domain.repository.TrialRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * The trial's status, updated as days pass (also while the app stays open), so the Profile countdown
 * and the lock at the end follow the clock. Buying Camoron Plus (from Play) keeps everything open.
 */
open class ObserveTrial(
    private val trial: TrialRepository,
    private val now: () -> Long,
    private val plusOwned: Flow<Boolean> = flowOf(false),
) {
    @Inject constructor(trial: TrialRepository, purchases: PurchaseRepository) :
        this(trial, System::currentTimeMillis, purchases.ownership.map { it == PlusOwnership.OWNED })

    @OptIn(ExperimentalCoroutinesApi::class)
    open operator fun invoke(): Flow<TrialStatus> = combine(
        trial.trialStartedAtMillis.distinctUntilChanged(),
        plusOwned.distinctUntilChanged(),
    ) { start, owned -> start to owned }
        .flatMapLatest { (start, owned) ->
            flow {
                while (true) {
                    val status = TrialStatus.at(start, now(), purchased = owned)
                    emit(status)
                    if (!status.active || owned) break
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

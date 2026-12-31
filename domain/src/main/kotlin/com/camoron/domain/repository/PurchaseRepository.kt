package com.camoron.domain.repository

import com.camoron.domain.model.BuyResult
import com.camoron.domain.model.PlusOffer
import com.camoron.domain.model.PlusOwnership
import com.camoron.domain.model.RestoreResult
import kotlinx.coroutines.flow.Flow

/** Buying Camoron Plus through Google Play, and remembering that it was bought. */
interface PurchaseRepository {
    /** Whether Plus is owned. Remembered on the phone, so it holds offline, and rechecked with Play. */
    val ownership: Flow<PlusOwnership>

    /** Plus's price, or why it can't be bought now. */
    val offer: Flow<PlusOffer>

    /** Asks Google Play again what is owned and what Plus costs. Also the Restore purchase button. */
    suspend fun refresh(): RestoreResult

    /** Opens Google Play's purchase sheet over the screen in front, and waits for how it ends. */
    suspend fun buyPlus(): BuyResult
}

package com.camoron.feature.plus

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camoron.domain.model.BuyResult
import com.camoron.domain.model.PlusOffer
import com.camoron.domain.model.PlusOwnership
import com.camoron.domain.model.RestoreResult
import com.camoron.domain.repository.PurchaseRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A line under the buy button saying how the last Buy or Restore went. */
enum class PlusMessage { BOUGHT, PENDING, RESTORED, NOTHING_TO_RESTORE, UNAVAILABLE, FAILED }

data class PlusUiState(
    val offer: PlusOffer = PlusOffer.Loading,
    val ownership: PlusOwnership = PlusOwnership.NOT_OWNED,
    /** Play's sheet is open, or Restore is asking Play. */
    val busy: Boolean = false,
    val message: PlusMessage? = null,
) {
    val canBuy: Boolean get() = offer is PlusOffer.Available && ownership == PlusOwnership.NOT_OWNED && !busy
}

/** Buying and restoring Camoron Plus, for the lock dialog and Profile. */
@HiltViewModel
class PlusViewModel @Inject constructor(
    private val purchases: PurchaseRepository,
) : ViewModel() {

    private data class Local(val busy: Boolean = false, val message: PlusMessage? = null)

    private val local = MutableStateFlow(Local())

    val uiState: StateFlow<PlusUiState> = combine(purchases.offer, purchases.ownership, local) { offer, ownership, l ->
        PlusUiState(offer, ownership, l.busy, l.message)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlusUiState())

    /** When the price couldn't be had last time (offline, say), asks Play again as the dialog opens. */
    fun onShown() {
        if (uiState.value.offer !is PlusOffer.Available) viewModelScope.launch { purchases.refresh() }
    }

    fun buy() {
        if (local.value.busy) return
        local.value = Local(busy = true)
        viewModelScope.launch {
            val message = when (purchases.buyPlus()) {
                BuyResult.BOUGHT -> PlusMessage.BOUGHT
                BuyResult.PENDING -> PlusMessage.PENDING
                BuyResult.CANCELLED -> null
                BuyResult.UNAVAILABLE -> PlusMessage.UNAVAILABLE
                BuyResult.FAILED -> PlusMessage.FAILED
            }
            local.value = Local(message = message)
        }
    }

    fun restore() {
        if (local.value.busy) return
        local.update { Local(busy = true) }
        viewModelScope.launch {
            val message = when (purchases.refresh()) {
                RestoreResult.OWNED -> PlusMessage.RESTORED
                RestoreResult.PENDING -> PlusMessage.PENDING
                RestoreResult.NOT_OWNED -> PlusMessage.NOTHING_TO_RESTORE
                RestoreResult.FAILED -> PlusMessage.FAILED
            }
            local.value = Local(message = message)
        }
    }
}

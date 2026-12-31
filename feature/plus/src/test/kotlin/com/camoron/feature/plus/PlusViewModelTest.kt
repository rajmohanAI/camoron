package com.camoron.feature.plus

import com.camoron.domain.model.BuyResult
import com.camoron.domain.model.PlusOffer
import com.camoron.domain.model.PlusOwnership
import com.camoron.domain.model.RestoreResult
import com.camoron.domain.repository.PurchaseRepository
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlusViewModelTest {

    private val repo = object : PurchaseRepository {
        override val ownership = MutableStateFlow(PlusOwnership.NOT_OWNED)
        override val offer = MutableStateFlow<PlusOffer>(PlusOffer.Available("₹299.00"))
        var buyResult = BuyResult.BOUGHT
        var restoreResult = RestoreResult.NOT_OWNED

        override suspend fun refresh() = restoreResult

        override suspend fun buyPlus(): BuyResult {
            if (buyResult == BuyResult.BOUGHT) ownership.value = PlusOwnership.OWNED
            return buyResult
        }
    }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `buying unlocks plus and says so`() = runTest(UnconfinedTestDispatcher()) {
        val viewModel = PlusViewModel(repo)
        backgroundScope.launch { viewModel.uiState.collect {} }
        assertThat(viewModel.uiState.value.canBuy).isTrue()

        viewModel.buy()

        assertThat(viewModel.uiState.value.ownership).isEqualTo(PlusOwnership.OWNED)
        assertThat(viewModel.uiState.value.message).isEqualTo(PlusMessage.BOUGHT)
        assertThat(viewModel.uiState.value.canBuy).isFalse()
    }

    @Test
    fun `cancelling the purchase sheet says nothing`() = runTest(UnconfinedTestDispatcher()) {
        repo.buyResult = BuyResult.CANCELLED
        val viewModel = PlusViewModel(repo)
        backgroundScope.launch { viewModel.uiState.collect {} }

        viewModel.buy()

        assertThat(viewModel.uiState.value.message).isNull()
        assertThat(viewModel.uiState.value.busy).isFalse()
    }

    @Test
    fun `restore with nothing bought says so`() = runTest(UnconfinedTestDispatcher()) {
        val viewModel = PlusViewModel(repo)
        backgroundScope.launch { viewModel.uiState.collect {} }

        viewModel.restore()

        assertThat(viewModel.uiState.value.message).isEqualTo(PlusMessage.NOTHING_TO_RESTORE)
    }

    @Test
    fun `no buy button while plus isn't listed on play`() = runTest(UnconfinedTestDispatcher()) {
        repo.offer.value = PlusOffer.Unavailable(PlusOffer.Reason.NOT_LISTED)
        val viewModel = PlusViewModel(repo)
        backgroundScope.launch { viewModel.uiState.collect {} }

        assertThat(viewModel.uiState.value.canBuy).isFalse()
    }
}

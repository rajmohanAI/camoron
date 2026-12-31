package com.camoron.data.billing

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.camoron.core.common.DiagnosticLog
import com.camoron.domain.model.BuyResult
import com.camoron.domain.model.PlusOffer
import com.camoron.domain.model.PlusOwnership
import com.camoron.domain.model.RestoreResult
import com.camoron.domain.repository.PurchaseRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Camoron Plus through Google Play Billing: one non-consumable in-app product, [PLUS_PRODUCT_ID].
 *
 * Ownership is asked of Play on start and every time the app comes back to the front, and remembered on
 * the phone (purchase.json) so Plus stays unlocked offline. New purchases are acknowledged straight away,
 * as Play refunds any purchase left unacknowledged for three days. There is no server: a refund or
 * revoked purchase disappears from Play's answer and Plus locks again on the next check.
 */
@Singleton
internal class PlayBillingRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: DataStore<StoredPurchase>,
) : PurchaseRepository, PurchasesUpdatedListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val activities = ResumedActivityTracker(onResumed = { scope.launch { refresh() } })

    private val client: BillingClient = BillingClient.newBuilder(context)
        .setListener(this)
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    private val connectLock = Mutex()
    private val refreshLock = Mutex()
    private val offerState = MutableStateFlow<PlusOffer>(PlusOffer.Loading)
    private var plusDetails: ProductDetails? = null
    private var buying: CompletableDeferred<BuyResult>? = null

    override val ownership: Flow<PlusOwnership> = store.data.map { it.ownership }.distinctUntilChanged()

    override val offer: StateFlow<PlusOffer> = offerState.asStateFlow()

    init {
        (context.applicationContext as Application).registerActivityLifecycleCallbacks(activities)
        scope.launch { refresh() }
    }

    override suspend fun refresh(): RestoreResult = refreshLock.withLock {
        val setup = connect()
        if (setup.responseCode != BillingResponseCode.OK) {
            offerState.value = PlusOffer.Unavailable(unavailableReason(setup.responseCode))
            return RestoreResult.FAILED
        }
        if (plusDetails == null) loadOffer()
        val (result, purchases) = queryPurchases()
        if (result.responseCode != BillingResponseCode.OK) {
            DiagnosticLog.info(TAG, "Purchases query failed: ${result.responseCode} ${result.debugMessage}")
            return RestoreResult.FAILED
        }
        when (record(purchases, fullQuery = true)) {
            PlusOwnership.OWNED -> RestoreResult.OWNED
            PlusOwnership.PENDING -> RestoreResult.PENDING
            PlusOwnership.NOT_OWNED -> RestoreResult.NOT_OWNED
        }
    }

    override suspend fun buyPlus(): BuyResult {
        val setup = connect()
        if (setup.responseCode != BillingResponseCode.OK) {
            offerState.value = PlusOffer.Unavailable(unavailableReason(setup.responseCode))
            return BuyResult.UNAVAILABLE
        }
        val details = plusDetails ?: loadOffer() ?: return BuyResult.UNAVAILABLE
        val activity = activities.current ?: return BuyResult.FAILED
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(
                listOf(BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details).build()),
            )
            .build()
        val outcome = CompletableDeferred<BuyResult>()
        buying?.cancel()
        buying = outcome
        val launch = withContext(Dispatchers.Main) { client.launchBillingFlow(activity, params) }
        if (launch.responseCode != BillingResponseCode.OK) {
            buying = null
            return when (launch.responseCode) {
                BillingResponseCode.USER_CANCELED -> BuyResult.CANCELLED
                BillingResponseCode.ITEM_ALREADY_OWNED -> afterAlreadyOwned()
                BillingResponseCode.BILLING_UNAVAILABLE, BillingResponseCode.ITEM_UNAVAILABLE,
                BillingResponseCode.FEATURE_NOT_SUPPORTED -> BuyResult.UNAVAILABLE
                else -> {
                    DiagnosticLog.info(TAG, "Purchase sheet didn't open: ${launch.responseCode} ${launch.debugMessage}")
                    BuyResult.FAILED
                }
            }
        }
        return outcome.await()
    }

    /** Play's answer to the purchase sheet, and purchases made outside the app (a pending payment clearing). */
    override fun onPurchasesUpdated(result: BillingResult, purchases: MutableList<Purchase>?) {
        val list = purchases.orEmpty().toList()
        scope.launch {
            val outcome = when (result.responseCode) {
                BillingResponseCode.OK -> when (record(list, fullQuery = false)) {
                    PlusOwnership.OWNED -> BuyResult.BOUGHT
                    PlusOwnership.PENDING -> BuyResult.PENDING
                    PlusOwnership.NOT_OWNED -> BuyResult.FAILED
                }
                BillingResponseCode.USER_CANCELED -> BuyResult.CANCELLED
                BillingResponseCode.ITEM_ALREADY_OWNED -> afterAlreadyOwned()
                else -> {
                    DiagnosticLog.info(TAG, "Purchase failed: ${result.responseCode} ${result.debugMessage}")
                    BuyResult.FAILED
                }
            }
            buying?.complete(outcome)
            buying = null
        }
    }

    private suspend fun afterAlreadyOwned(): BuyResult = when (refresh()) {
        RestoreResult.PENDING -> BuyResult.PENDING
        RestoreResult.FAILED, RestoreResult.NOT_OWNED, RestoreResult.OWNED -> {
            // Play says it's owned even if the query lagged; trust it until the next full check.
            store.updateData { it.copy(ownership = PlusOwnership.OWNED) }
            BuyResult.BOUGHT
        }
    }

    /** Works out Plus's ownership from Play's purchases, acknowledges a new purchase, and remembers it. */
    private suspend fun record(purchases: List<Purchase>, fullQuery: Boolean): PlusOwnership {
        val licenseKey = BuildConfig.PLAY_LICENSE_KEY
        val reported = plusOwnership(purchases.map { it.facts() }, licenseKey)
        purchases
            .filter {
                PLUS_PRODUCT_ID in it.products &&
                    it.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    !it.isAcknowledged &&
                    PurchaseSignature.isValid(licenseKey, it.originalJson, it.signature)
            }
            .forEach { acknowledge(it) }
        return store.updateData { it.copy(ownership = nextOwnership(it.ownership, reported, fullQuery)) }.ownership
    }

    private suspend fun acknowledge(purchase: Purchase) {
        val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build()
        val result = suspendCancellableCoroutine { cont ->
            client.acknowledgePurchase(params) { if (cont.isActive) cont.resume(it) }
        }
        if (result.responseCode != BillingResponseCode.OK) {
            // Retried on the next check; Play allows three days.
            DiagnosticLog.info(TAG, "Acknowledge failed: ${result.responseCode} ${result.debugMessage}")
        }
    }

    /** Connects to Play if not connected yet; later drops are reconnected by the library itself. */
    private suspend fun connect(): BillingResult = connectLock.withLock {
        if (client.isReady) return BillingResult.newBuilder().setResponseCode(BillingResponseCode.OK).build()
        withTimeoutOrNull(CONNECT_TIMEOUT_MILLIS) {
            suspendCancellableCoroutine { cont ->
                client.startConnection(object : BillingClientStateListener {
                    override fun onBillingSetupFinished(result: BillingResult) {
                        if (cont.isActive) cont.resume(result)
                    }

                    override fun onBillingServiceDisconnected() = Unit
                })
            }
        } ?: BillingResult.newBuilder().setResponseCode(BillingResponseCode.SERVICE_UNAVAILABLE).build()
    }

    /** Asks Play for Plus's price. Null (and an Unavailable offer) when Play doesn't list it. */
    private suspend fun loadOffer(): ProductDetails? {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                listOf(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(PLUS_PRODUCT_ID)
                        .setProductType(BillingClient.ProductType.INAPP)
                        .build(),
                ),
            )
            .build()
        val (result, details) = suspendCancellableCoroutine { cont ->
            client.queryProductDetailsAsync(params) { result, query ->
                if (cont.isActive) cont.resume(result to query.productDetailsList.firstOrNull { it.productId == PLUS_PRODUCT_ID })
            }
        }
        val price = details?.oneTimePurchaseOfferDetails?.formattedPrice
        offerState.value = when {
            result.responseCode != BillingResponseCode.OK -> PlusOffer.Unavailable(unavailableReason(result.responseCode))
            details == null || price == null -> PlusOffer.Unavailable(PlusOffer.Reason.NOT_LISTED)
            else -> PlusOffer.Available(price)
        }
        plusDetails = details?.takeIf { price != null }
        return plusDetails
    }

    private suspend fun queryPurchases(): Pair<BillingResult, List<Purchase>> {
        val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()
        return suspendCancellableCoroutine { cont ->
            client.queryPurchasesAsync(params) { result, purchases -> if (cont.isActive) cont.resume(result to purchases.toList()) }
        }
    }

    private fun unavailableReason(code: Int): PlusOffer.Reason = when (code) {
        BillingResponseCode.BILLING_UNAVAILABLE, BillingResponseCode.FEATURE_NOT_SUPPORTED -> PlusOffer.Reason.NO_PLAY_STORE
        BillingResponseCode.ITEM_UNAVAILABLE -> PlusOffer.Reason.NOT_LISTED
        else -> PlusOffer.Reason.ERROR
    }

    private fun Purchase.facts() = PurchaseFacts(
        products = products,
        state = when (purchaseState) {
            Purchase.PurchaseState.PURCHASED -> PurchaseFacts.State.PURCHASED
            Purchase.PurchaseState.PENDING -> PurchaseFacts.State.PENDING
            else -> PurchaseFacts.State.OTHER
        },
        originalJson = originalJson,
        signature = signature,
    )

    private companion object {
        const val TAG = "Billing"
        const val CONNECT_TIMEOUT_MILLIS = 10_000L
    }
}

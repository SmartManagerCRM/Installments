package com.smartmanager.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.smartmanager.installments.core.subscription.IsoPeriod
import com.smartmanager.installments.core.subscription.OfferPhase
import com.smartmanager.installments.core.subscription.SubscriptionOffer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** What came back from the native Google Play purchase screen. */
sealed interface PurchaseFlowEvent {
    data class Purchased(val purchases: List<Purchase>) : PurchaseFlowEvent
    data object Canceled : PurchaseFlowEvent
    data object AlreadyOwned : PurchaseFlowEvent
    data class Failed(val responseCode: Int, val message: String) : PurchaseFlowEvent
}

/** Result of asking Play for products / purchases. [ok] false = Play could not be reached (service unavailable, no Play Store ...). */
data class PlayResult<T>(val ok: Boolean, val value: T, val responseCode: Int, val info: String = "")

/** Thin coroutine wrapper over Google Play Billing Library 8 (subscriptions only). All business decisions live in :core. */
class PlayBilling(context: Context) {
    private val events = MutableSharedFlow<PurchaseFlowEvent>(extraBufferCapacity = 8)
    val purchaseEvents: SharedFlow<PurchaseFlowEvent> = events

    private val listener = PurchasesUpdatedListener { result, purchases ->
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> events.tryEmit(PurchaseFlowEvent.Purchased(purchases.orEmpty()))
            BillingClient.BillingResponseCode.USER_CANCELED -> events.tryEmit(PurchaseFlowEvent.Canceled)
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> events.tryEmit(PurchaseFlowEvent.AlreadyOwned)
            else -> events.tryEmit(PurchaseFlowEvent.Failed(result.responseCode, result.debugMessage))
        }
    }

    private val client: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener(listener)
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .build()
    private val connectLock = Mutex()
    private val detailsCache = HashMap<String, ProductDetails>()

    /** Connects to the Play Store app. Gives up after 15 s (no Play Store on the device, airplane mode ...) instead of hanging. */
    private suspend fun connected(): Boolean = connectLock.withLock {
        if (client.isReady) return true
        withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<Boolean> { cont ->
                client.startConnection(object : BillingClientStateListener {
                    override fun onBillingSetupFinished(result: BillingResult) { resumeOnce(cont, result.responseCode == BillingClient.BillingResponseCode.OK) }
                    override fun onBillingServiceDisconnected() { resumeOnce(cont, false) }
                })
            }
        } ?: false
    }
    private fun <T> resumeOnce(cont: CancellableContinuation<T>, value: T) { if (cont.isActive) cont.resume(value) }

    /** The subscription offers Google Play lists for this customer (a free-trial offer only appears for customers who are eligible for it). */
    suspend fun queryOffers(productId: String): PlayResult<List<SubscriptionOffer>> {
        if (!connected()) return PlayResult(false, emptyList(), BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "Google Play Store did not connect (is it installed, signed in and up to date?)")
        val params = QueryProductDetailsParams.newBuilder().setProductList(
            listOf(QueryProductDetailsParams.Product.newBuilder().setProductId(productId).setProductType(BillingClient.ProductType.SUBS).build()),
        ).build()
        return suspendCancellableCoroutine { cont ->
            client.queryProductDetailsAsync(params) { result, queryResult ->
                val details = queryResult.productDetailsList
                details.forEach { detailsCache[it.productId] = it }
                val offers = details.firstOrNull { it.productId == productId }?.let { toOffers(it) }.orEmpty()
                // Plain diagnostic text (no personal data) shown under the "details could not be loaded" message so a Play Console setup problem is identifiable at once.
                val missing = queryResult.unfetchedProductList.joinToString { it.productId + ":" + it.statusCode }
                val info = "Play response ${result.responseCode}; product ${if (details.isEmpty()) "not returned" else "returned"} ($productId)" + (if (missing.isNotEmpty()) "; unfetched $missing" else "") + (if (details.isNotEmpty() && offers.isEmpty()) "; no active offers for this account" else "")
                resumeOnce(cont, PlayResult(result.responseCode == BillingClient.BillingResponseCode.OK, offers, result.responseCode, info))
            }
        }
    }

    private fun toOffers(d: ProductDetails): List<SubscriptionOffer> = d.subscriptionOfferDetails.orEmpty().mapNotNull { o ->
        val phases = o.pricingPhases.pricingPhaseList.map { ph ->
            OfferPhase(
                formattedPrice = ph.formattedPrice, priceMicros = ph.priceAmountMicros, currency = ph.priceCurrencyCode,
                period = IsoPeriod.parse(ph.billingPeriod) ?: IsoPeriod(), cycles = ph.billingCycleCount,
                recurring = ph.recurrenceMode == ProductDetails.RecurrenceMode.INFINITE_RECURRING,
            )
        }
        if (phases.isEmpty()) null else SubscriptionOffer(d.productId, o.basePlanId, o.offerId, o.offerToken, phases)
    }

    /** Active subscriptions the signed-in Google account owns (also the "Restore purchases" source: works after reinstall / new phone). */
    suspend fun queryPurchases(): PlayResult<List<Purchase>> {
        if (!connected()) return PlayResult(false, emptyList(), BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE)
        val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()
        return suspendCancellableCoroutine { cont ->
            client.queryPurchasesAsync(params) { result, purchases ->
                resumeOnce(cont, PlayResult(result.responseCode == BillingClient.BillingResponseCode.OK, purchases, result.responseCode))
            }
        }
    }

    /** Opens the native Google Play purchase sheet. The outcome arrives on [purchaseEvents]. Returns false if it could not be launched. */
    suspend fun launchPurchase(activity: Activity, offer: SubscriptionOffer, obfuscatedAccountId: String?): Boolean {
        if (!connected()) return false
        val details = detailsCache[offer.productId] ?: return false
        val product = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details).setOfferToken(offer.offerToken).build()
        val params = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(product)).apply {
            if (!obfuscatedAccountId.isNullOrBlank()) setObfuscatedAccountId(obfuscatedAccountId)
        }.build()
        return client.launchBillingFlow(activity, params).responseCode == BillingClient.BillingResponseCode.OK
    }

    /** Google requires every PURCHASED purchase to be acknowledged within 3 days or it is refunded. Never call this for a PENDING purchase. */
    suspend fun acknowledge(purchaseToken: String): Boolean {
        if (!connected()) return false
        return suspendCancellableCoroutine { cont ->
            client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build()) { r ->
                resumeOnce(cont, r.responseCode == BillingClient.BillingResponseCode.OK)
            }
        }
    }
}

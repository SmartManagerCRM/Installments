package com.smartmanager.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.Purchase
import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.core.subscription.Access
import com.smartmanager.installments.core.subscription.AccessReason
import com.smartmanager.installments.core.subscription.Entitlement
import com.smartmanager.installments.core.subscription.EntitlementCodec
import com.smartmanager.installments.core.subscription.EntitlementPolicy
import com.smartmanager.installments.core.subscription.OfferSelector
import com.smartmanager.installments.core.subscription.PlayPurchase
import com.smartmanager.installments.core.subscription.PlayPurchaseSignature
import com.smartmanager.installments.core.subscription.PlayPurchaseState
import com.smartmanager.installments.core.subscription.PlayQuery
import com.smartmanager.installments.core.subscription.SubscriptionOffer
import com.smartmanager.installments.core.subscription.SubscriptionResolver
import com.smartmanager.installments.core.subscription.VerifyOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.security.SecureRandom

data class SubscriptionConfig(
    val packageName: String,
    /** Subscription product id created in Play Console (Monetize -> Subscriptions). */
    val productId: String,
    /** Verification backend (https). Null/blank = no backend: the weaker on-device check is used. */
    val backendUrl: String?,
    /** Optional: "Base64-encoded RSA public key" from Play Console, to check Google's signature on purchases on the device. */
    val playPublicKeyBase64: String?,
    /** Public key(s) of the backend's entitlement signing key. */
    val entitlementKeys: PublicKeyRing,
)

/** One-shot notices for the UI. */
enum class SubscriptionMessage { PURCHASE_PENDING, PURCHASE_CANCELED, PURCHASE_FAILED, RESTORED, NOTHING_TO_RESTORE, PLAY_UNAVAILABLE }

data class SubscriptionUiState(
    /** False only until the cached entitlement has been read (milliseconds). */
    val ready: Boolean = false,
    val access: Access = Access(false, AccessReason.NO_SUBSCRIPTION),
    val entitlement: Entitlement? = null,
    /** The offer to sell (trial offer first when the customer is eligible). Null until loaded or when Play lists none. */
    val offer: SubscriptionOffer? = null,
    /** Every plan Play lists for this customer (e.g. monthly and annual), best offer of each, shortest period first. [offer] is the selected one. */
    val offers: List<SubscriptionOffer> = emptyList(),
    val offersLoaded: Boolean = false,
    /** Why the offers could not be listed (diagnostic text from the Play query); empty when fine. */
    val offersInfo: String = "",
    val busy: Boolean = false,
    val message: SubscriptionMessage? = null,
)

/**
 * Owns the whole subscription life cycle for the Play edition: product/offer query, purchase flow, purchase verification,
 * acknowledgement, restore, cached entitlement, refresh on launch/resume. Business rules are in :core (unit-tested); this class is glue.
 */
class SubscriptionManager(
    context: Context,
    private val config: SubscriptionConfig,
    private val billing: PlayBilling = PlayBilling(context),
    private val store: SecureStore = KeystoreSecureStore(context),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Optional SmartManager account: lets the subscription follow the person to another phone or Google account. */
    private val account: AccountBridge? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val products = setOf(config.productId)
    private val backend = BackendClient(config.backendUrl, config.packageName, products, config.entitlementKeys)
    private val refreshLock = Mutex()
    private val _state = MutableStateFlow(SubscriptionUiState())
    val state: StateFlow<SubscriptionUiState> = _state

    init {
        recompute()
        scope.launch { billing.purchaseEvents.collect { onPurchaseEvent(it) } }
        scope.launch { while (true) { delay(15 * 60_000L); recompute() } } // a paid period can end while the app stays open
    }

    /** Pseudonymous id sent to Google Play with the purchase (`obfuscatedAccountId`): random, no personal data, max 64 chars. */
    fun obfuscatedAccountId(): String {
        // Signed in: a hash of the (already random, non-personal) account id, so the purchase is tied to the account on every phone.
        account?.accountId?.let { return sha256Hex(it) }
        return store.get(K_ACCT) ?: sha256Hex(ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { b -> "%02x".format(b) }).also { store.put(K_ACCT, it) }
    }
    private fun sha256Hex(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    // ---------------------------------------------------------------- decision
    private fun cached(): Entitlement? = EntitlementCodec.decode(store.get(K_ENT))?.takeIf { it.productId == config.productId }

    /** Re-evaluates the stored evidence against the clock. Also advances the "greatest time ever seen" used against clock rollback. */
    private fun recompute() {
        val now = clock()
        val lastSeen = store.get(K_SEEN)?.toLongOrNull()
        if (lastSeen == null || now > lastSeen) store.put(K_SEEN, now.toString())
        val e = cached()
        val access = EntitlementPolicy.decide(e, now, lastSeen)
        _state.update { it.copy(ready = true, entitlement = e, access = access) }
    }

    // ---------------------------------------------------------------- refresh (launch, resume, restore, after purchase)
    /** Asks Google Play what the customer owns, verifies each purchase, acknowledges paid ones, and stores the resulting entitlement. Idempotent. */
    suspend fun refresh(): Boolean = refreshLock.withLock {
        _state.update { it.copy(busy = true) }
        try {
            val now = clock()
            val result = billing.queryPurchases()
            val purchases = result.value
            val byHash = purchases.associateBy { token(it) }
            val play = PlayQuery(result.ok, purchases.map { toPlayPurchase(it) })

            val outcomes = HashMap<String, VerifyOutcome>()
            if (backend.configured && result.ok) {
                for (p in play.purchases) {
                    if (p.state == PlayPurchaseState.PURCHASED && p.productIds.any { it in products }) {
                        outcomes[p.tokenHash] = backend.verify(byHash.getValue(p.tokenHash).purchaseToken)
                    }
                }
            }
            val signatures = HashMap<String, Boolean>()
            config.playPublicKeyBase64?.takeIf { it.isNotBlank() }?.let { key ->
                purchases.forEach { signatures[token(it)] = PlayPurchaseSignature.verify(it.originalJson, it.signature, key) }
            }

            // Signed-in account: link new purchases to it (once) and ask the backend what the account's subscription is. This is what
            // restores access on a phone where this Google account owns nothing.
            var accountOutcome: VerifyOutcome? = null
            val acct = account
            if (acct != null && acct.accountId != null) {
                if (result.ok) for (p in play.purchases) {
                    if (p.state == PlayPurchaseState.PURCHASED && p.productIds.any { it in products }) {
                        val key = "linked_${acct.accountId}_${p.tokenHash}"
                        if (store.get(key) == null && acct.linkPurchase(byHash.getValue(p.tokenHash).purchaseToken)) store.put(key, "1")
                    }
                }
                accountOutcome = acct.entitlement()
            }

            val resolution = SubscriptionResolver.resolve(play, products, backend.configured, outcomes, signatures, cached(), now, accountOutcome)
            if (!resolution.keptCache) {
                val e = resolution.entitlement
                if (e == null) store.remove(K_ENT) else store.put(K_ENT, EntitlementCodec.encode(e))
            }
            // Google refunds a purchase that is not acknowledged within 3 days: acknowledge every verified, paid purchase.
            for (hash in resolution.acknowledge) byHash[hash]?.let { billing.acknowledge(it.purchaseToken) }

            recompute()
            if (!result.ok) _state.update { it.copy(message = SubscriptionMessage.PLAY_UNAVAILABLE) }
            _state.value.access.granted
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    /** "Restore purchases": Play already knows the customer's subscriptions on this Google account, so this is a forced refresh with feedback. */
    suspend fun restore() {
        val granted = refresh()
        if (_state.value.message == null) _state.update { it.copy(message = if (granted) SubscriptionMessage.RESTORED else SubscriptionMessage.NOTHING_TO_RESTORE) }
    }

    // ---------------------------------------------------------------- offers + purchase
    /** Loads the price / trial that Google Play shows this customer (eligibility for the free trial is decided by Google). */
    suspend fun loadOffers() {
        val r = billing.queryOffers(config.productId)
        // offersLoaded = the attempt finished; a null offer then means Google Play could not list the product (shown with a Retry button)
        val perPlan = OfferSelector.choosePerPlan(r.value)
        _state.update { st -> st.copy(offers = perPlan, offer = perPlan.firstOrNull { it.basePlanId == st.offer?.basePlanId } ?: perPlan.firstOrNull(), offersLoaded = true, offersInfo = if (perPlan.isEmpty()) r.info else "") }
    }

    /** The customer picked another plan (monthly / annual) on the subscribe screen. */
    fun selectPlan(basePlanId: String) { _state.update { st -> st.offers.firstOrNull { it.basePlanId == basePlanId }?.let { st.copy(offer = it) } ?: st } }

    /** Opens the native Google Play purchase sheet. The result is handled in [onPurchaseEvent]. */
    fun purchase(activity: Activity) {
        val offer = _state.value.offer ?: return
        scope.launch {
            val launched = billing.launchPurchase(activity, offer, obfuscatedAccountId())
            if (!launched) _state.update { it.copy(message = SubscriptionMessage.PLAY_UNAVAILABLE) }
        }
    }

    private suspend fun onPurchaseEvent(e: PurchaseFlowEvent) {
        when (e) {
            is PurchaseFlowEvent.Purchased -> {
                if (e.purchases.any { it.purchaseState == Purchase.PurchaseState.PENDING }) _state.update { it.copy(message = SubscriptionMessage.PURCHASE_PENDING) }
                refresh() // never grant from the callback alone: always go through verification
            }
            PurchaseFlowEvent.Canceled -> _state.update { it.copy(message = SubscriptionMessage.PURCHASE_CANCELED) }
            PurchaseFlowEvent.AlreadyOwned -> restore()
            is PurchaseFlowEvent.Failed -> _state.update { it.copy(message = SubscriptionMessage.PURCHASE_FAILED) }
        }
    }

    fun consumeMessage() { _state.update { it.copy(message = null) } }

    // ---------------------------------------------------------------- helpers
    private fun token(p: Purchase) = PlayPurchaseSignature.tokenHash(p.purchaseToken)

    private fun toPlayPurchase(p: Purchase) = PlayPurchase(
        tokenHash = token(p),
        productIds = p.products,
        state = when (p.purchaseState) {
            Purchase.PurchaseState.PURCHASED -> PlayPurchaseState.PURCHASED
            Purchase.PurchaseState.PENDING -> PlayPurchaseState.PENDING
            else -> PlayPurchaseState.UNSPECIFIED
        },
        acknowledged = p.isAcknowledged,
        autoRenewing = p.isAutoRenewing,
    )

    companion object {
        private const val K_ENT = "entitlement"
        private const val K_SEEN = "last_seen"
        private const val K_ACCT = "obfuscated_account_id"

        /** Link that opens this subscription in the Google Play subscription center (cancel, change payment method, resubscribe). */
        fun manageUrl(packageName: String, productId: String) =
            "https://play.google.com/store/account/subscriptions?sku=$productId&package=$packageName"
    }
}

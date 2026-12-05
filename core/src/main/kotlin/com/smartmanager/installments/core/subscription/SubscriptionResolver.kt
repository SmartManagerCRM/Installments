package com.smartmanager.installments.core.subscription

/** Result of asking the Play Store app which purchases the customer owns. */
data class PlayQuery(val ok: Boolean, val purchases: List<PlayPurchase>)

/** Outcome of verifying one purchase token. */
sealed interface VerifyOutcome {
    data class Verified(val entitlement: Entitlement) : VerifyOutcome
    /** The authority said this token is not a valid subscription for this app (unknown token, wrong product). */
    data object Rejected : VerifyOutcome
    /** The authority could not be reached or failed (network, server error): says nothing about the purchase. */
    data object Unavailable : VerifyOutcome
}

data class Resolution(
    /** The entitlement to remember and decide on; null = the customer has no subscription. */
    val entitlement: Entitlement?,
    /** Token hashes to acknowledge with Google Play now (only paid, verified, still unacknowledged purchases). */
    val acknowledge: List<String>,
    /** True when the Play Store could not be asked and the cached evidence was kept unchanged. */
    val keptCache: Boolean,
)

/**
 * Combines "what Play says the customer owns" with "what the verifier said about each token" into the entitlement to use.
 * Every network failure keeps the customer unlocked (using the cached evidence); only a definite answer locks.
 *
 * @param verifierConfigured false = no backend: purchases are trusted locally (signature checked when [localSignatureOk] has an entry).
 * @param localSignatureOk  tokenHash -> did Google's signature on this purchase verify with the app's Play public key (absent = not checkable).
 */
object SubscriptionResolver {
    fun resolve(
        query: PlayQuery,
        ourProducts: Set<String>,
        verifierConfigured: Boolean,
        outcomes: Map<String, VerifyOutcome>,
        localSignatureOk: Map<String, Boolean>,
        cached: Entitlement?,
        nowMs: Long,
        /** What the signed-in SmartManager account's linked subscription says (null = not signed in / no accounts). Works even when this phone's Google account owns nothing. */
        account: VerifyOutcome? = null,
    ): Resolution {
        if (!query.ok) {
            // Play Store unreachable: keep what we had; but a confirmed account subscription still counts (it needs no Play Store on this phone).
            if (account is VerifyOutcome.Verified) return Resolution(PurchasePlanner.best(listOfNotNull(cached, account.entitlement), nowMs), emptyList(), keptCache = false)
            return Resolution(cached, emptyList(), keptCache = true)
        }
        val candidates = ArrayList<Entitlement>()
        val acks = ArrayList<String>()
        for (planned in PurchasePlanner.plan(query.purchases, ourProducts)) {
            val p = planned.purchase
            when (planned.action) {
                PurchaseAction.IGNORE -> Unit
                PurchaseAction.WAIT_FOR_PAYMENT ->
                    candidates += Entitlement(p.productIds.first { it in ourProducts }, SubState.PENDING, null, null, false, false, nowMs, EvidenceSource.PLAY_LOCAL, p.tokenHash)
                PurchaseAction.VERIFY -> {
                    val sigOk = localSignatureOk[p.tokenHash]
                    val e: Entitlement? = when {
                        sigOk == false -> null // Google's signature does not match: forged purchase data
                        verifierConfigured -> when (val o = outcomes[p.tokenHash] ?: VerifyOutcome.Unavailable) {
                            is VerifyOutcome.Verified -> o.entitlement
                            VerifyOutcome.Rejected -> null
                            VerifyOutcome.Unavailable ->
                                if (cached != null && cached.tokenHash == p.tokenHash) cached     // keep what we last confirmed
                                else if (sigOk == true) localEntitlement(p, ourProducts, nowMs)       // new purchase while offline: signed by Google, short trust
                                else null
                        }
                        else -> localEntitlement(p, ourProducts, nowMs)
                    }
                    if (e != null) {
                        candidates += e
                        if (planned.acknowledgeAfterVerify && EntitlementPolicy.decide(e, nowMs).granted) acks += p.tokenHash
                    }
                }
            }
        }
        when (account) {
            is VerifyOutcome.Verified -> candidates += account.entitlement
            // Account answer unavailable (offline): do not lock a customer whose last confirmed evidence came from the server.
            VerifyOutcome.Unavailable -> if (cached != null && cached.source == EvidenceSource.SERVER && candidates.none { it.tokenHash == cached.tokenHash }) candidates += cached
            VerifyOutcome.Rejected, null -> Unit
        }
        return Resolution(PurchasePlanner.best(candidates, nowMs), acks.distinct(), keptCache = false)
    }

    /** Evidence built from the Play Store's own report (no expiry date is available on the device). */
    fun localEntitlement(p: PlayPurchase, ourProducts: Set<String>, nowMs: Long) = Entitlement(
        productId = p.productIds.first { it in ourProducts },
        state = if (p.autoRenewing) SubState.ACTIVE else SubState.CANCELED,
        expiryMs = null, graceEndMs = null, trial = false, autoRenew = p.autoRenewing,
        verifiedAtMs = nowMs, source = EvidenceSource.PLAY_LOCAL, tokenHash = p.tokenHash,
    )
}

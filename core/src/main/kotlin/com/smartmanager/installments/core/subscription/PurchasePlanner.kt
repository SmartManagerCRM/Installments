package com.smartmanager.installments.core.subscription

enum class PlayPurchaseState { PURCHASED, PENDING, UNSPECIFIED }

/** What the Play Store reports for one purchase (token already hashed). */
data class PlayPurchase(
    val tokenHash: String,
    val productIds: List<String>,
    val state: PlayPurchaseState,
    val acknowledged: Boolean,
    /** Play's `isAutoRenewing`: false means the user cancelled (access continues until the paid period ends). */
    val autoRenewing: Boolean = true,
)

enum class PurchaseAction {
    /** Paid and unknown or unverified so far: verify it (backend or local signature), then acknowledge if needed. */
    VERIFY,
    /** Not paid yet. Never verified for access, never acknowledged (Google: only acknowledge PURCHASED). */
    WAIT_FOR_PAYMENT,
    IGNORE,
}

data class PlannedPurchase(val purchase: PlayPurchase, val action: PurchaseAction, val acknowledgeAfterVerify: Boolean)

/**
 * Decides what to do with the purchases the Play Store returned. Pure and idempotent: running it twice on the same input gives
 * the same plan, and a token that is already acknowledged never produces a second acknowledgement.
 */
object PurchasePlanner {
    fun plan(purchases: List<PlayPurchase>, ourProducts: Set<String>): List<PlannedPurchase> =
        purchases.distinctBy { it.tokenHash }.map { p ->
            when {
                p.productIds.none { it in ourProducts } -> PlannedPurchase(p, PurchaseAction.IGNORE, false)
                p.state == PlayPurchaseState.PENDING -> PlannedPurchase(p, PurchaseAction.WAIT_FOR_PAYMENT, false)
                p.state == PlayPurchaseState.PURCHASED -> PlannedPurchase(p, PurchaseAction.VERIFY, acknowledgeAfterVerify = !p.acknowledged)
                else -> PlannedPurchase(p, PurchaseAction.IGNORE, false)
            }
        }

    /** The best evidence among several verified entitlements: entitled beats not entitled, then the latest expiry. */
    fun best(candidates: List<Entitlement>, nowMs: Long): Entitlement? =
        candidates.maxWithOrNull(
            compareBy<Entitlement>({ EntitlementPolicy.decide(it, nowMs).granted }, { it.expiryMs ?: 0L }, { it.verifiedAtMs }),
        )
}

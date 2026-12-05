package com.smartmanager.billing

import com.smartmanager.installments.core.subscription.VerifyOutcome

/**
 * What the subscription logic needs from an optional SmartManager account (implemented by the :accounts module, so :billing does not depend on it).
 * Accounts never unlock the app by themselves: they only point to a subscription that Google Play confirms.
 */
interface AccountBridge {
    /** Opaque, non-personal id of the signed-in account (random on the server), or null when nobody is signed in. */
    val accountId: String?

    /** Associates a Google Play purchase token with the signed-in account (idempotent). True = linked (or already linked to this account). */
    suspend fun linkPurchase(purchaseToken: String): Boolean

    /** The backend's signed answer for the subscription linked to the signed-in account. */
    suspend fun entitlement(): VerifyOutcome
}

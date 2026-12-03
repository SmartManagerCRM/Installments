package com.smartmanager.installments.core.subscription

/**
 * Subscription entitlement model for the Google Play edition. Pure Kotlin (no Android types) so every rule is unit-tested on the JVM.
 * Nothing here knows about the offline lifetime-license system: the two are completely separate.
 */

/** Subscription lifecycle as reported by Google Play (server: subscriptionsv2 `subscriptionState`; mapped by the backend). */
enum class SubState {
    /** Paid or in a free trial / introductory phase, auto-renewing. */
    ACTIVE,
    /** Cancelled by the user (or Google) but paid until [Entitlement.expiryMs]. */
    CANCELED,
    /** Payment failed, Google is retrying; access continues during the grace period configured in Play Console. */
    IN_GRACE_PERIOD,
    /** Payment still failing after the grace period: NO access (the customer can fix the payment method in Google Play). */
    ON_HOLD,
    PAUSED,
    EXPIRED,
    /** Purchase started but not paid yet (cash, delayed payment methods). NEVER grants access. */
    PENDING,
    /** Refunded / revoked. */
    REVOKED,
    UNKNOWN;

    companion object {
        fun parse(s: String?): SubState = values().firstOrNull { it.name == s } ?: UNKNOWN
    }
}

enum class EvidenceSource {
    /** Signed by the verification backend after it checked the purchase token with the Google Play Developer API. */
    SERVER,
    /** Reported by the Play Store app on this device (purchase signature checked locally). Weaker: used only when no backend is configured. */
    PLAY_LOCAL,
}

data class Entitlement(
    val productId: String,
    val state: SubState,
    /** End of the paid period (UTC epoch millis), null when unknown. */
    val expiryMs: Long?,
    /** Upper bound of the grace period (UTC epoch millis), only for [SubState.IN_GRACE_PERIOD]. */
    val graceEndMs: Long?,
    val trial: Boolean,
    val autoRenew: Boolean,
    /** When this evidence was last confirmed (UTC epoch millis). */
    val verifiedAtMs: Long,
    val source: EvidenceSource,
    /** SHA-256 (hex) of the purchase token: identifies the purchase without ever storing the token in clear in logs. */
    val tokenHash: String,
)

enum class AccessReason {
    TRIAL, SUBSCRIBED, CANCELED_ACTIVE_UNTIL_EXPIRY, GRACE_PERIOD,
    PENDING_PAYMENT, ACCOUNT_HOLD, PAUSED, EXPIRED, REVOKED, NO_SUBSCRIPTION, UNVERIFIED,
}

data class Access(
    val granted: Boolean,
    val reason: AccessReason,
    /** Until when this decision holds without new verification (UTC epoch millis), if granted. */
    val validUntilMs: Long? = null,
    val trial: Boolean = false,
    val willRenew: Boolean = false,
    val expiryMs: Long? = null,
)

/**
 * The single place that decides "is the app unlocked?".
 *
 *  * ACTIVE / CANCELED: unlocked until the end of the paid period (+ a short lag for renewal processing).
 *  * IN_GRACE_PERIOD: unlocked until the grace end.
 *  * PENDING, ON_HOLD, PAUSED, EXPIRED, REVOKED, UNKNOWN or nothing at all: locked.
 *  * Network trouble never locks anybody: the last confirmed evidence keeps working until it runs out by itself.
 *  * Winding the phone's clock back does not extend access ([lastSeenMs] is the greatest time the app has ever observed).
 */
object EntitlementPolicy {
    /** Renewal is processed by Google a little after the period end; tolerate that instead of flashing a lock screen. */
    const val RENEWAL_LAG_MS = 6L * 3600_000
    /** Without a backend the Play app reports no expiry date: trust the last local confirmation for this long. */
    const val LOCAL_TTL_MS = 3L * 24 * 3600_000
    /** Grace period used when the evidence names no end (Google configures 3-30 days; stay conservative). */
    const val DEFAULT_GRACE_MS = 7L * 24 * 3600_000

    fun decide(e: Entitlement?, nowMs: Long, lastSeenMs: Long? = null): Access {
        if (e == null) return Access(false, AccessReason.NO_SUBSCRIPTION)
        val now = maxOf(nowMs, lastSeenMs ?: Long.MIN_VALUE)
        return when (e.state) {
            SubState.PENDING -> Access(false, AccessReason.PENDING_PAYMENT)
            SubState.ON_HOLD -> Access(false, AccessReason.ACCOUNT_HOLD)
            SubState.PAUSED -> Access(false, AccessReason.PAUSED)
            SubState.EXPIRED -> Access(false, AccessReason.EXPIRED, expiryMs = e.expiryMs)
            SubState.REVOKED -> Access(false, AccessReason.REVOKED)
            SubState.UNKNOWN -> Access(false, AccessReason.UNVERIFIED)
            SubState.IN_GRACE_PERIOD -> {
                val until = e.graceEndMs ?: (e.verifiedAtMs + DEFAULT_GRACE_MS)
                if (now <= until) Access(true, AccessReason.GRACE_PERIOD, until, e.trial, willRenew = true, expiryMs = e.expiryMs)
                else Access(false, AccessReason.ACCOUNT_HOLD, expiryMs = e.expiryMs)
            }
            SubState.ACTIVE, SubState.CANCELED -> {
                val until = when {
                    e.source == EvidenceSource.PLAY_LOCAL && e.expiryMs == null -> e.verifiedAtMs + LOCAL_TTL_MS
                    e.expiryMs != null -> e.expiryMs + RENEWAL_LAG_MS
                    else -> e.verifiedAtMs + LOCAL_TTL_MS
                }
                if (now > until) Access(false, AccessReason.EXPIRED, expiryMs = e.expiryMs)
                else {
                    val reason = when {
                        e.state == SubState.CANCELED -> AccessReason.CANCELED_ACTIVE_UNTIL_EXPIRY
                        e.trial -> AccessReason.TRIAL
                        else -> AccessReason.SUBSCRIBED
                    }
                    Access(true, reason, until, e.trial, willRenew = e.state == SubState.ACTIVE && e.autoRenew, expiryMs = e.expiryMs)
                }
            }
        }
    }
}

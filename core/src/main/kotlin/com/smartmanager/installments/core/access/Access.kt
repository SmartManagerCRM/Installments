package com.smartmanager.installments.core.access

import com.smartmanager.installments.core.accounts.HttpTransport
import com.smartmanager.installments.core.accounts.UrlConnectionTransport
import com.smartmanager.installments.core.licensing.LicenseCodec
import com.smartmanager.installments.core.licensing.PublicKeyRing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.Signature

const val ACCESS_FORMAT = "SMI-ENT2"
private const val DAY_MS = 86_400_000L

/** Signed entitlement issued by the activation backend (entitlement ≠ business backup: it never contains business data). */
data class AccessEntitlement(
    val entitlementId: String?,
    val productId: String,
    val installationId: String,
    val customerId: String?,
    /** trial | lifetime | fixed | monthly | annual | manual | none */
    val type: String,
    /** active | expired | suspended | revoked */
    val status: String,
    val startsAtMs: Long,
    /** null = never expires (lifetime). */
    val expiresAtMs: Long?,
    val graceDays: Int,
    val source: String,
    /** Server clock at issue time: also acts as a floor so setting the phone clock back cannot revive an expired entitlement. */
    val serverTimeMs: Long,
)

enum class AccessError { MALFORMED, UNKNOWN_KEY, INVALID_SIGNATURE, UNSUPPORTED_VERSION, WRONG_PRODUCT, WRONG_INSTALLATION }

sealed interface AccessVerify {
    data class Ok(val entitlement: AccessEntitlement) : AccessVerify
    data class Failed(val error: AccessError) : AccessVerify
}

/** Verifies `{alg:ES256, fmt:SMI-ENT2, kid, payload, sig, v:2}` against the public key compiled into the app. */
object AccessEnvelope {
    fun verify(text: String, keyRing: PublicKeyRing, productId: String, installationId: String): AccessVerify {
        val (kid, payloadBytes, sig) = try {
            val o = Json.parseToJsonElement(text.trim()).jsonObject
            require(o["fmt"]?.jsonPrimitive?.contentOrNull == ACCESS_FORMAT && o["alg"]?.jsonPrimitive?.contentOrNull == "ES256")
            Triple(o.getValue("kid").jsonPrimitive.content, LicenseCodec.b64uDecode(o.getValue("payload").jsonPrimitive.content), LicenseCodec.b64uDecode(o.getValue("sig").jsonPrimitive.content))
        } catch (e: Exception) {
            return AccessVerify.Failed(AccessError.MALFORMED)
        }
        val key = keyRing.find(kid) ?: return AccessVerify.Failed(AccessError.UNKNOWN_KEY)
        val ok = try { Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(payloadBytes); verify(sig) } } catch (e: Exception) { false }
        if (!ok) return AccessVerify.Failed(AccessError.INVALID_SIGNATURE)
        val p: JsonObject = try { Json.parseToJsonElement(String(payloadBytes, Charsets.UTF_8)).jsonObject } catch (e: Exception) { return AccessVerify.Failed(AccessError.MALFORMED) }
        fun str(k: String) = (p[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
        fun lng(k: String) = (p[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull
        if (lng("v") != 2L) return AccessVerify.Failed(AccessError.UNSUPPORTED_VERSION)
        if (str("productId") != productId) return AccessVerify.Failed(AccessError.WRONG_PRODUCT)
        // A signed entitlement is bound to ONE installation: copying it to another phone does nothing.
        if (str("installationId") != installationId) return AccessVerify.Failed(AccessError.WRONG_INSTALLATION)
        return AccessVerify.Ok(
            AccessEntitlement(
                entitlementId = str("entitlementId"), productId = productId, installationId = installationId, customerId = str("customerId"),
                type = str("type") ?: return AccessVerify.Failed(AccessError.MALFORMED), status = str("status") ?: return AccessVerify.Failed(AccessError.MALFORMED),
                startsAtMs = lng("startsAt") ?: 0L, expiresAtMs = lng("expiresAt"), graceDays = (p["graceDays"] as? JsonPrimitive)?.intOrNull ?: 0,
                source = str("source") ?: "", serverTimeMs = lng("serverTime") ?: return AccessVerify.Failed(AccessError.MALFORMED),
            ),
        )
    }
}

enum class AccessState { FULL, TRIAL, GRACE, EXPIRED, SUSPENDED, REVOKED, NONE }
enum class Reminder { NONE, THREE_DAYS, ONE_DAY, EXPIRED }

data class AccessDecision(val granted: Boolean, val state: AccessState, val expiresAtMs: Long?, val daysLeft: Int?, val reminder: Reminder)

/**
 * Offline decision. Lifetime = indefinitely valid; fixed duration = signed expiry; subscriptions = expiry + grace (default 7 days);
 * trial = signed expiry. NEVER decides to hide or delete data: a "not granted" result only makes the app read-only / shows Upgrade.
 */
object AccessPolicy {
    fun decide(e: AccessEntitlement?, nowMs: Long, lastSeenMs: Long?): AccessDecision {
        if (e == null) return AccessDecision(false, AccessState.NONE, null, null, Reminder.NONE)
        // Clock rollback defence: time never goes backwards below the last time we saw or the server told us.
        val now = maxOf(nowMs, lastSeenMs ?: 0L, e.serverTimeMs)
        when (e.status) {
            "suspended" -> return AccessDecision(false, AccessState.SUSPENDED, e.expiresAtMs, null, Reminder.NONE)
            "revoked" -> return AccessDecision(false, AccessState.REVOKED, e.expiresAtMs, null, Reminder.NONE)
            "active" -> {}
            else -> return AccessDecision(false, AccessState.EXPIRED, e.expiresAtMs, null, if (e.type == "trial") Reminder.EXPIRED else Reminder.NONE)
        }
        val exp = e.expiresAtMs ?: return AccessDecision(true, AccessState.FULL, null, null, Reminder.NONE)
        val subscription = e.type == "monthly" || e.type == "annual"
        val grace = if (subscription) e.graceDays * DAY_MS else 0L
        val left = Math.floorDiv(exp - now + DAY_MS - 1, DAY_MS).toInt()
        return when {
            now <= exp -> {
                val trial = e.type == "trial"
                AccessDecision(true, if (trial) AccessState.TRIAL else AccessState.FULL, exp, left,
                    if (!trial) Reminder.NONE else if (left <= 1) Reminder.ONE_DAY else if (left <= 3) Reminder.THREE_DAYS else Reminder.NONE)
            }
            now <= exp + grace -> AccessDecision(true, AccessState.GRACE, exp, 0, Reminder.NONE)
            else -> AccessDecision(false, AccessState.EXPIRED, exp, 0, if (e.type == "trial") Reminder.EXPIRED else Reminder.NONE)
        }
    }
}

enum class AccessApiError { NOT_CONFIGURED, NETWORK, UNAUTHORIZED, INVALID_CODE, BAD_EMAIL, RATE_LIMITED, TOO_SOON, VERIFY_FAILED, PAYMENTS_NOT_CONFIGURED, EMAIL_NOT_CONFIGURED, SERVER, UNKNOWN }

sealed interface AccessResult<out T> {
    data class Ok<T>(val value: T) : AccessResult<T>
    data class Err(val error: AccessApiError, val httpStatus: Int = 0) : AccessResult<Nothing>
}

data class AccessSession(val token: String, val email: String, val accountId: String, val entitlement: AccessEntitlement?)
data class PlanInfo(val id: String, val name: String, val type: String, val priceMinor: Long, val currency: String)
data class CheckoutInfo(val paymentRef: String, val checkoutUrl: String)

/** Client for sm-backend. HTTPS only (http allowed for localhost in tests). Sends no business data, ever. */
class AccessApi(
    baseUrl: String,
    private val productId: String,
    private val keyRing: PublicKeyRing,
    private val http: HttpTransport = UrlConnectionTransport(),
) {
    private val base = baseUrl.trimEnd('/')
    val configured: Boolean = base.startsWith("https://") || base.startsWith("http://localhost") || base.startsWith("http://127.0.0.1")

    private fun call(method: String, path: String, body: JsonObject?, token: String? = null): AccessResult<JsonObject> {
        if (!configured) return AccessResult.Err(AccessApiError.NOT_CONFIGURED)
        return try {
            val headers = HashMap<String, String>().apply { put("content-type", "application/json"); if (token != null) put("authorization", "Bearer $token") }
            val r = http.send(method, base + path, headers, body?.toString())
            val json = runCatching { Json.parseToJsonElement(r.body).jsonObject }.getOrNull()
            if (r.status in 200..299 && json != null) AccessResult.Ok(json)
            else AccessResult.Err(errorOf(json?.get("error")?.jsonPrimitive?.contentOrNull, r.status), r.status)
        } catch (e: Exception) {
            AccessResult.Err(AccessApiError.NETWORK)
        }
    }

    private fun errorOf(code: String?, status: Int) = when (code) {
        "unauthorized" -> AccessApiError.UNAUTHORIZED
        "invalid_code" -> AccessApiError.INVALID_CODE
        "bad_email" -> AccessApiError.BAD_EMAIL
        "rate_limited" -> AccessApiError.RATE_LIMITED
        "too_soon" -> AccessApiError.TOO_SOON
        "payments_not_configured" -> AccessApiError.PAYMENTS_NOT_CONFIGURED
        "email_not_configured" -> AccessApiError.EMAIL_NOT_CONFIGURED
        "checkout_failed" -> AccessApiError.PAYMENTS_NOT_CONFIGURED
        else -> if (status >= 500) AccessApiError.SERVER else AccessApiError.UNKNOWN
    }

    private fun entitlementFrom(o: JsonObject, installationId: String): AccessEntitlement? {
        val text = o["entitlement"]?.jsonPrimitive?.contentOrNull ?: return null
        return (AccessEnvelope.verify(text, keyRing, productId, installationId) as? AccessVerify.Ok)?.entitlement
    }

    /** First call starts the server-side trial. [entitlementText] is also returned raw so the app can cache the signed original. */
    fun register(installationId: String, deviceKey: String, appVersion: String): AccessResult<Pair<AccessEntitlement, String>> =
        entitlementCall("/v1/installations/register", buildJsonObject { put("installationId", installationId); put("deviceKey", deviceKey); put("appVersion", appVersion); put("platform", "android"); put("productId", productId) }, installationId)

    fun refresh(installationId: String, deviceKey: String): AccessResult<Pair<AccessEntitlement, String>> =
        entitlementCall("/v1/entitlement/refresh", buildJsonObject { put("installationId", installationId); put("deviceKey", deviceKey) }, installationId)

    fun restorePurchase(token: String, installationId: String): AccessResult<Pair<AccessEntitlement, String>> =
        entitlementCall("/v1/purchases/restore", buildJsonObject { put("installationId", installationId) }, installationId, token)

    private fun entitlementCall(path: String, body: JsonObject, installationId: String, token: String? = null): AccessResult<Pair<AccessEntitlement, String>> =
        when (val r = call("POST", path, body, token)) {
            is AccessResult.Err -> r
            is AccessResult.Ok -> {
                val e = entitlementFrom(r.value, installationId)
                if (e == null) AccessResult.Err(AccessApiError.VERIFY_FAILED) else AccessResult.Ok(e to r.value.getValue("entitlement").jsonPrimitive.content)
            }
        }

    fun requestCode(email: String): AccessResult<Unit> = unit(call("POST", "/v1/auth/otp/request", buildJsonObject { put("email", email) }))

    fun verifyCode(email: String, code: String, installationId: String, deviceKey: String): AccessResult<AccessSession> =
        when (val r = call("POST", "/v1/auth/otp/verify", buildJsonObject { put("email", email); put("code", code); put("installationId", installationId); put("deviceKey", deviceKey) })) {
            is AccessResult.Err -> r
            is AccessResult.Ok -> runCatching {
                val acct = r.value.getValue("account").jsonObject
                AccessResult.Ok(AccessSession(r.value.getValue("sessionToken").jsonPrimitive.content, acct.getValue("email").jsonPrimitive.content, acct.getValue("id").jsonPrimitive.content, entitlementFrom(r.value, installationId)))
            }.getOrElse { AccessResult.Err(AccessApiError.SERVER) }
        }

    fun signOut(token: String): AccessResult<Unit> = unit(call("POST", "/v1/auth/signout", buildJsonObject { }, token))

    fun plans(): AccessResult<List<PlanInfo>> = when (val r = call("GET", "/v1/plans?productId=$productId", null)) {
        is AccessResult.Err -> r
        is AccessResult.Ok -> runCatching<AccessResult<List<PlanInfo>>> {
            AccessResult.Ok(r.value.getValue("plans").jsonArray.map { it.jsonObject }.map { PlanInfo(it.getValue("id").jsonPrimitive.content, it.getValue("name").jsonPrimitive.content, it.getValue("type").jsonPrimitive.content, it.getValue("priceMinor").jsonPrimitive.longOrNull ?: 0, it.getValue("currency").jsonPrimitive.content) })
        }.getOrElse { AccessResult.Err(AccessApiError.SERVER) }
    }

    /** Creates a hosted checkout. The app opens [CheckoutInfo.checkoutUrl] in the EXTERNAL browser; nothing is activated by returning from it. */
    fun checkout(token: String, planId: String): AccessResult<CheckoutInfo> = when (val r = call("POST", "/v1/checkout", buildJsonObject { put("planId", planId) }, token)) {
        is AccessResult.Err -> r
        is AccessResult.Ok -> runCatching<AccessResult<CheckoutInfo>> {
            val url = r.value.getValue("checkoutUrl").jsonPrimitive.content
            if (!url.startsWith("https://")) AccessResult.Err(AccessApiError.SERVER) else AccessResult.Ok(CheckoutInfo(r.value.getValue("paymentRef").jsonPrimitive.content, url))
        }.getOrElse { AccessResult.Err(AccessApiError.SERVER) }
    }

    fun paymentStatus(token: String, paymentRef: String): AccessResult<String> = when (val r = call("GET", "/v1/payments/$paymentRef", null, token)) {
        is AccessResult.Err -> r
        is AccessResult.Ok -> AccessResult.Ok(r.value["status"]?.jsonPrimitive?.contentOrNull ?: "unknown")
    }

    private fun unit(r: AccessResult<JsonObject>): AccessResult<Unit> = when (r) { is AccessResult.Err -> r; is AccessResult.Ok -> AccessResult.Ok(Unit) }
}

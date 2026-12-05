package com.smartmanager.installments.core.accounts

import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.core.subscription.EntitlementEnvelope
import com.smartmanager.installments.core.subscription.EnvelopeResult
import com.smartmanager.installments.core.subscription.VerifyOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URL

/** Account data as the backend returns it (never contains a password or token). */
data class AccountInfo(val id: String, val email: String, val emailVerified: Boolean, val hasPassword: Boolean, val google: Boolean)

data class SessionInfo(val token: String, val account: AccountInfo)

/** What went wrong, in terms the UI can explain. */
enum class AccountError {
    INVALID_CREDENTIALS, TOO_MANY_ATTEMPTS, EMAIL_NOT_VERIFIED, INVALID_CODE, BAD_EMAIL, PASSWORD_TOO_SHORT, PASSWORD_WEAK,
    GOOGLE_REJECTED, EMAIL_NOT_CONFIGURED, ACCOUNTS_NOT_CONFIGURED, UNAUTHORIZED, PURCHASE_LINKED_ELSEWHERE, NO_SUBSCRIPTION, NETWORK, SERVER, UNKNOWN;

    companion object {
        fun fromCode(code: String?, httpStatus: Int): AccountError = when (code) {
            "invalid_credentials" -> INVALID_CREDENTIALS
            "too_many_attempts" -> TOO_MANY_ATTEMPTS
            "email_not_verified" -> EMAIL_NOT_VERIFIED
            "invalid_code" -> INVALID_CODE
            "bad_email" -> BAD_EMAIL
            "password_too_short", "password_too_long" -> PASSWORD_TOO_SHORT
            "password_too_weak" -> PASSWORD_WEAK
            "invalid_google_token" -> GOOGLE_REJECTED
            "email_not_configured", "email_failed" -> EMAIL_NOT_CONFIGURED
            "accounts_not_configured" -> ACCOUNTS_NOT_CONFIGURED
            "unauthorized" -> UNAUTHORIZED
            "purchase_linked_to_another_account" -> PURCHASE_LINKED_ELSEWHERE
            "no_subscription" -> NO_SUBSCRIPTION
            else -> when {
                httpStatus == 401 -> UNAUTHORIZED
                httpStatus >= 500 -> SERVER
                else -> UNKNOWN
            }
        }
    }
}

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    data class Err(val error: AccountError, val httpStatus: Int = 0, val retryAfterSeconds: Int? = null) : ApiResult<Nothing>
}

/** The same rules the backend enforces (the backend stays the authority; this only gives instant feedback). */
object AccountValidation {
    private val email = Regex("^[^\\s@]{1,64}@[^\\s@]{1,190}\\.[^\\s@]{2,}$")
    fun normalizeEmail(text: String) = text.trim().lowercase()
    fun emailProblem(text: String): AccountError? = if (email.matches(normalizeEmail(text))) null else AccountError.BAD_EMAIL
    fun passwordProblem(pw: String): AccountError? = when {
        pw.length < 10 -> AccountError.PASSWORD_TOO_SHORT
        pw.length > 128 -> AccountError.PASSWORD_TOO_SHORT
        pw.toSet().size == 1 -> AccountError.PASSWORD_WEAK
        else -> null
    }
}

/** HTTP is behind an interface so the client can be tested on the JVM against a local server. */
fun interface HttpTransport {
    data class Response(val status: Int, val body: String)
    fun send(method: String, url: String, headers: Map<String, String>, body: String?): Response
}

class UrlConnectionTransport(private val connectMs: Int = 10_000, private val readMs: Int = 20_000) : HttpTransport {
    override fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpTransport.Response {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.connectTimeout = connectMs; c.readTimeout = readMs
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) } }
            val status = c.responseCode
            val stream = if (status < 400) c.inputStream else (c.errorStream ?: return HttpTransport.Response(status, ""))
            return HttpTransport.Response(status, stream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }
}

/**
 * Client for the account endpoints of play-backend/worker.js. HTTPS only (plain http is accepted only for localhost, for tests).
 * Never logs or returns passwords or tokens beyond the call that needs them.
 */
class AccountApi(
    baseUrl: String,
    private val deviceId: String,
    private val packageName: String,
    private val products: Set<String>,
    private val keyRing: PublicKeyRing,
    private val http: HttpTransport = UrlConnectionTransport(),
) {
    private val base = baseUrl.trimEnd('/')
    val configured: Boolean = base.startsWith("https://") || base.startsWith("http://localhost") || base.startsWith("http://127.0.0.1")

    private fun call(method: String, path: String, body: JsonObject?, token: String? = null): ApiResult<JsonObject> {
        if (!configured) return ApiResult.Err(AccountError.ACCOUNTS_NOT_CONFIGURED)
        return try {
            val headers = HashMap<String, String>().apply { put("content-type", "application/json"); if (token != null) put("authorization", "Bearer $token") }
            val r = http.send(method, base + path, headers, body?.toString())
            val json = runCatching { Json.parseToJsonElement(r.body).jsonObject }.getOrNull()
            if (r.status in 200..299 && json != null) ApiResult.Ok(json)
            else ApiResult.Err(AccountError.fromCode(json?.get("error")?.jsonPrimitive?.contentOrNull, r.status), r.status, json?.get("retryAfterSeconds")?.jsonPrimitive?.intOrNull)
        } catch (e: Exception) {
            ApiResult.Err(AccountError.NETWORK)
        }
    }

    private fun parseAccount(o: JsonObject) = AccountInfo(
        o.getValue("id").jsonPrimitive.content, o.getValue("email").jsonPrimitive.content, o["emailVerified"]?.jsonPrimitive?.booleanOrNull ?: false,
        o["hasPassword"]?.jsonPrimitive?.booleanOrNull ?: false, o["google"]?.jsonPrimitive?.booleanOrNull ?: false,
    )
    private fun session(r: ApiResult<JsonObject>): ApiResult<SessionInfo> = when (r) {
        is ApiResult.Err -> r
        is ApiResult.Ok -> runCatching { ApiResult.Ok(SessionInfo(r.value.getValue("sessionToken").jsonPrimitive.content, parseAccount(r.value.getValue("account").jsonObject))) }
            .getOrElse { ApiResult.Err(AccountError.SERVER) }
    }
    private fun ok(r: ApiResult<JsonObject>): ApiResult<Unit> = when (r) { is ApiResult.Err -> r; is ApiResult.Ok -> ApiResult.Ok(Unit) }

    fun google(idToken: String, nonce: String?) = session(call("POST", "/v1/auth/google", buildJsonObject { put("idToken", idToken); put("deviceId", deviceId); if (nonce != null) put("nonce", nonce) }))
    fun register(email: String, password: String) = ok(call("POST", "/v1/auth/register", buildJsonObject { put("email", email); put("password", password); put("deviceId", deviceId) }))
    fun verifyEmail(email: String, code: String) = session(call("POST", "/v1/auth/verify-email", buildJsonObject { put("email", email); put("code", code); put("deviceId", deviceId) }))
    fun login(email: String, password: String) = session(call("POST", "/v1/auth/login", buildJsonObject { put("email", email); put("password", password); put("deviceId", deviceId) }))
    fun forgot(email: String) = ok(call("POST", "/v1/auth/forgot", buildJsonObject { put("email", email) }))
    fun reset(email: String, code: String, newPassword: String) = ok(call("POST", "/v1/auth/reset", buildJsonObject { put("email", email); put("code", code); put("newPassword", newPassword) }))
    fun logout(token: String) = ok(call("POST", "/v1/auth/logout", buildJsonObject { }, token))
    fun delete(token: String) = ok(call("DELETE", "/v1/account", null, token))
    fun me(token: String): ApiResult<AccountInfo> = when (val r = call("GET", "/v1/account", null, token)) {
        is ApiResult.Err -> r
        is ApiResult.Ok -> runCatching<ApiResult<AccountInfo>> { ApiResult.Ok(parseAccount(r.value.getValue("account").jsonObject)) }.getOrElse { ApiResult.Err(AccountError.SERVER) }
    }
    fun linkPurchase(token: String, purchaseToken: String) = ok(call("POST", "/v1/account/link-purchase", buildJsonObject { put("purchaseToken", purchaseToken) }, token))

    /** The backend's signed answer for the subscription(s) linked to this account, verified here exactly like the device-purchase answer. */
    fun entitlement(token: String): VerifyOutcome {
        if (!configured) return VerifyOutcome.Unavailable
        return try {
            val r = http.send("POST", "$base/v1/account/entitlement", mapOf("content-type" to "application/json", "authorization" to "Bearer $token"), "{}")
            when {
                r.status == 200 -> when (val e = EntitlementEnvelope.verify(r.body, keyRing, packageName, products)) {
                    is EnvelopeResult.Ok -> VerifyOutcome.Verified(e.entitlement)
                    is EnvelopeResult.Failed -> VerifyOutcome.Unavailable
                }
                r.status == 404 || r.status == 403 -> VerifyOutcome.Rejected   // nothing linked / not our product: a definite answer
                else -> VerifyOutcome.Unavailable                            // 401 (session ended), 5xx, ...: no statement about the subscription
            }
        } catch (e: Exception) {
            VerifyOutcome.Unavailable
        }
    }
}


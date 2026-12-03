package com.smartmanager.billing

import com.smartmanager.installments.core.subscription.EntitlementEnvelope
import com.smartmanager.installments.core.subscription.EnvelopeResult
import com.smartmanager.installments.core.subscription.VerifyOutcome
import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.core.subscription.PlayPurchaseSignature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** Asks the verification backend (play-backend/worker.js) about one purchase token. HTTPS only; every failure is "Unavailable", never "locked". */
class BackendClient(
    private val baseUrl: String?,
    private val packageName: String,
    private val products: Set<String>,
    private val keyRing: PublicKeyRing,
) {
    val configured: Boolean get() = !baseUrl.isNullOrBlank() && baseUrl.startsWith("https://")

    suspend fun verify(purchaseToken: String): VerifyOutcome = withContext(Dispatchers.IO) {
        if (!configured) return@withContext VerifyOutcome.Unavailable
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(baseUrl!!.trimEnd('/') + "/v1/entitlement").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 10_000; readTimeout = 15_000; doOutput = true
                setRequestProperty("content-type", "application/json")
            }
            val body = """{"packageName":${q(packageName)},"purchaseToken":${q(purchaseToken)}}"""
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            when {
                code == 200 -> {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    when (val r = EntitlementEnvelope.verify(text, keyRing, packageName, products, PlayPurchaseSignature.tokenHash(purchaseToken))) {
                        is EnvelopeResult.Ok -> VerifyOutcome.Verified(r.entitlement)
                        // A response we cannot trust (wrong key, wrong package ...) is treated like "no answer": it must never unlock or lock.
                        is EnvelopeResult.Failed -> VerifyOutcome.Unavailable
                    }
                }
                code == 404 || code == 403 -> VerifyOutcome.Rejected // unknown token / not our product: definite answers from our backend
                else -> VerifyOutcome.Unavailable
            }
        } catch (e: Exception) {
            VerifyOutcome.Unavailable
        } finally {
            conn?.disconnect()
        }
    }

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

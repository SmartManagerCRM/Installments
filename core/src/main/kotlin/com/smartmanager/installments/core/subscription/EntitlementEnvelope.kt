package com.smartmanager.installments.core.subscription

import com.smartmanager.installments.core.licensing.LicenseCodec
import com.smartmanager.installments.core.licensing.PublicKeyRing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.Signature

const val ENTITLEMENT_FORMAT = "SMI-ENT"
const val ENTITLEMENT_SCHEMA_VERSION = 1

enum class EnvelopeError { MALFORMED, UNKNOWN_KEY, INVALID_SIGNATURE, WRONG_PACKAGE, UNSUPPORTED_VERSION, WRONG_PRODUCT, WRONG_PURCHASE }

sealed interface EnvelopeResult {
    data class Ok(val entitlement: Entitlement) : EnvelopeResult
    data class Failed(val error: EnvelopeError) : EnvelopeResult
}

/**
 * The verification backend answers with a SIGNED entitlement (same wire shape as the offline licenses: `{alg, fmt, kid, payload, sig, v}`,
 * ES256 over the canonical payload bytes). The app trusts it only if the signature checks against the public key compiled into the app,
 * so a proxy, a captive portal or a patched hosts file cannot unlock the app by faking the HTTP response.
 */
object EntitlementEnvelope {
    fun verify(
        text: String,
        keyRing: PublicKeyRing,
        expectedPackage: String,
        allowedProducts: Set<String>,
        expectedTokenHash: String? = null,
    ): EnvelopeResult {
        val parsed = try {
            val o = Json.parseToJsonElement(text.trim()).jsonObject
            require(o["fmt"]?.jsonPrimitive?.contentOrNull == ENTITLEMENT_FORMAT)
            require(o["alg"]?.jsonPrimitive?.contentOrNull == "ES256")
            Triple(
                o.getValue("kid").jsonPrimitive.content,
                LicenseCodec.b64uDecode(o.getValue("payload").jsonPrimitive.content),
                LicenseCodec.b64uDecode(o.getValue("sig").jsonPrimitive.content),
            )
        } catch (e: Exception) {
            return EnvelopeResult.Failed(EnvelopeError.MALFORMED)
        }
        val key = keyRing.find(parsed.first) ?: return EnvelopeResult.Failed(EnvelopeError.UNKNOWN_KEY)
        val sigOk = try {
            Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(parsed.second); verify(parsed.third) }
        } catch (e: Exception) {
            false
        }
        if (!sigOk) return EnvelopeResult.Failed(EnvelopeError.INVALID_SIGNATURE)

        val p: JsonObject = try {
            Json.parseToJsonElement(String(parsed.second, Charsets.UTF_8)).jsonObject
        } catch (e: Exception) {
            return EnvelopeResult.Failed(EnvelopeError.MALFORMED)
        }
        fun str(k: String) = p[k]?.jsonPrimitive?.contentOrNull
        fun lng(k: String) = (p[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull
        fun bool(k: String) = p[k]?.jsonPrimitive?.booleanOrNull ?: false
        val version = lng("v") ?: return EnvelopeResult.Failed(EnvelopeError.MALFORMED)
        if (version != ENTITLEMENT_SCHEMA_VERSION.toLong()) return EnvelopeResult.Failed(EnvelopeError.UNSUPPORTED_VERSION)
        if (str("pkg") != expectedPackage) return EnvelopeResult.Failed(EnvelopeError.WRONG_PACKAGE)
        val product = str("productId") ?: return EnvelopeResult.Failed(EnvelopeError.MALFORMED)
        if (product !in allowedProducts) return EnvelopeResult.Failed(EnvelopeError.WRONG_PRODUCT)
        val tokenHash = str("tokenHash") ?: return EnvelopeResult.Failed(EnvelopeError.MALFORMED)
        if (expectedTokenHash != null && !tokenHash.equals(expectedTokenHash, ignoreCase = true)) return EnvelopeResult.Failed(EnvelopeError.WRONG_PURCHASE)
        val issued = lng("issuedMs") ?: return EnvelopeResult.Failed(EnvelopeError.MALFORMED)
        return EnvelopeResult.Ok(
            Entitlement(
                productId = product,
                state = SubState.parse(str("state")),
                expiryMs = lng("expiryMs")?.takeIf { it > 0 },
                graceEndMs = lng("graceEndMs")?.takeIf { it > 0 },
                trial = bool("trial"),
                autoRenew = bool("autoRenew"),
                verifiedAtMs = issued,
                source = EvidenceSource.SERVER,
                tokenHash = tokenHash,
            ),
        )
    }
}

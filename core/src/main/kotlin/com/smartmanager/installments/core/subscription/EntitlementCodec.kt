package com.smartmanager.installments.core.subscription

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Serialises the cached entitlement (kept in an encrypted store). An unreadable cache simply counts as "nothing cached". */
object EntitlementCodec {
    fun encode(e: Entitlement): String = buildJsonObject {
        put("v", 1); put("productId", e.productId); put("state", e.state.name)
        put("expiryMs", e.expiryMs ?: 0L); put("graceEndMs", e.graceEndMs ?: 0L)
        put("trial", e.trial); put("autoRenew", e.autoRenew); put("verifiedAtMs", e.verifiedAtMs)
        put("source", e.source.name); put("tokenHash", e.tokenHash)
    }.toString()

    fun decode(text: String?): Entitlement? = try {
        if (text.isNullOrBlank()) null else {
            val o = Json.parseToJsonElement(text).jsonObject
            fun lng(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull ?: 0L
            Entitlement(
                productId = o.getValue("productId").jsonPrimitive.content,
                state = SubState.parse(o["state"]?.jsonPrimitive?.contentOrNull),
                expiryMs = lng("expiryMs").takeIf { it > 0 }, graceEndMs = lng("graceEndMs").takeIf { it > 0 },
                trial = o["trial"]?.jsonPrimitive?.booleanOrNull ?: false, autoRenew = o["autoRenew"]?.jsonPrimitive?.booleanOrNull ?: false,
                verifiedAtMs = lng("verifiedAtMs"),
                source = EvidenceSource.values().firstOrNull { it.name == o["source"]?.jsonPrimitive?.contentOrNull } ?: EvidenceSource.PLAY_LOCAL,
                tokenHash = o.getValue("tokenHash").jsonPrimitive.content,
            )
        }
    } catch (e: Exception) {
        null
    }
}

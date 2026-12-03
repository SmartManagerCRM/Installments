package com.smartmanager.installments.core.subscription

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Checks the signature Google attaches to every purchase (`Purchase.getOriginalJson()` + `getSignature()`) with the app's Play licensing public key. */
object PlayPurchaseSignature {
    /** @param publicKeyBase64 "Base64-encoded RSA public key" from Play Console (Monetization setup / Licensing). */
    fun verify(originalJson: String, signatureBase64: String, publicKeyBase64: String): Boolean = try {
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64.trim())))
        Signature.getInstance("SHA1withRSA").run {
            initVerify(key)
            update(originalJson.toByteArray(Charsets.UTF_8))
            verify(Base64.getDecoder().decode(signatureBase64.trim()))
        }
    } catch (e: Exception) {
        false
    }

    fun tokenHash(purchaseToken: String): String =
        MessageDigest.getInstance("SHA-256").digest(purchaseToken.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

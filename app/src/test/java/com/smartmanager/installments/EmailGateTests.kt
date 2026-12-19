package com.smartmanager.installments

import com.smartmanager.installments.core.access.AccessApi
import com.smartmanager.installments.core.accounts.HttpTransport
import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.data.access.AccessKeys
import com.smartmanager.installments.data.access.EmailGate
import com.smartmanager.installments.data.access.GateError
import com.smartmanager.installments.data.repo.InMemorySecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmailGateTests {
    private class Fake : HttpTransport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        var verifyOk = true; var requestError: String? = null
        override fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpTransport.Response {
            calls += Triple(method, url, body)
            return when {
                url.endsWith("/v1/auth/otp/request") -> if (requestError != null) HttpTransport.Response(400, """{"error":"$requestError"}""") else HttpTransport.Response(200, """{"sent":true,"expiresInSeconds":300}""")
                url.endsWith("/v1/auth/otp/verify") -> if (verifyOk) HttpTransport.Response(200, """{"sessionToken":"tok-123456789012345678901","account":{"id":"cus_1","email":"owner@example.com","emailVerified":true}}""") else HttpTransport.Response(401, """{"error":"invalid_code"}""")
                else -> HttpTransport.Response(404, "{}")
            }
        }
    }

    private fun gate(fake: Fake, secrets: InMemorySecretStore, clock: () -> Long = { 0L }) =
        EmailGate(AccessApi("https://act.test", "smartmanager.installments", PublicKeyRing.fromPems(emptyList()), fake), secrets, { "fr" }, clock, CoroutineScope(Dispatchers.Unconfined))

    @Test fun codeFlow_storesTheSessionWhereSignInKeepsIt_andNeverRegistersAnInstallationOrStartsATrial() {
        val fake = Fake(); val secrets = InMemorySecretStore(); val g = gate(fake, secrets)
        assertFalse(g.isVerified())
        g.requestCode("  owner@example.com ")
        assertTrue(g.state.value.codeSent); assertEquals("owner@example.com", g.state.value.email)
        g.verify("123456", marketingOptIn = false)
        assertTrue(g.state.value.verified); assertTrue(g.isVerified())
        assertEquals("tok-123456789012345678901", secrets.get(AccessKeys.TOKEN)); assertEquals("owner@example.com", secrets.get(AccessKeys.EMAIL))
        // only the OTP endpoints were called: no installation, no trial, no business
        assertTrue(fake.calls.all { it.second.contains("/v1/auth/otp/") })
        val verifyBody = fake.calls.last().third!!
        assertTrue(verifyBody.contains("\"marketingOptIn\":false")); assertTrue(verifyBody.contains("\"language\":\"fr\""))
        assertFalse(verifyBody.contains("installationId"))
        // the verification survives an app restart (new gate over the same storage)
        assertTrue(gate(Fake(), secrets).isVerified())
    }

    @Test fun marketingConsentIsSentOnlyWhenTheUserTicksIt() {
        val fake = Fake(); val g = gate(fake, InMemorySecretStore())
        g.requestCode("a@b.co"); g.verify("111111", marketingOptIn = true)
        assertTrue(fake.calls.last().third!!.contains("\"marketingOptIn\":true"))
    }

    @Test fun wrongCodeIsRejectedAndNothingIsStored() {
        val fake = Fake().also { it.verifyOk = false }; val secrets = InMemorySecretStore(); val g = gate(fake, secrets)
        g.requestCode("owner@example.com"); g.verify("000000", false)
        assertEquals(GateError.INVALID_CODE, g.state.value.error); assertFalse(g.state.value.verified); assertNull(secrets.get(AccessKeys.TOKEN))
    }

    @Test fun serverErrorsBecomeClearMessages() {
        for ((code, expected) in listOf("bad_email" to GateError.BAD_EMAIL, "too_soon" to GateError.TOO_SOON, "rate_limited" to GateError.TOO_SOON, "email_not_configured" to GateError.UNAVAILABLE)) {
            val fake = Fake().also { it.requestError = code }; val g = gate(fake, InMemorySecretStore())
            g.requestCode("x@y.zz"); assertEquals(code, expected, g.state.value.error); assertFalse(g.state.value.codeSent)
        }
    }

    @Test fun resendHasACooldown() {
        var now = 1_000L; val g = gate(Fake(), InMemorySecretStore()) { now }
        g.requestCode("x@y.zz"); assertEquals(EmailGate.RESEND_MS, g.resendRemainingMs())
        now += 59_000; assertEquals(1_000L, g.resendRemainingMs()); now += 5_000; assertEquals(0L, g.resendRemainingMs())
    }
}

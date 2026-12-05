package com.smartmanager.installments.core.subscription

import com.smartmanager.installments.core.accounts.AccountApi
import com.smartmanager.installments.core.accounts.AccountError
import com.smartmanager.installments.core.accounts.AccountValidation
import com.smartmanager.installments.core.accounts.ApiResult
import com.smartmanager.installments.core.licensing.PublicKeyRing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountValidationTests {
    @Test fun `email and password rules mirror the backend`() {
        assertNull(AccountValidation.emailProblem("  Ali@Example.com "))
        assertEquals(AccountError.BAD_EMAIL, AccountValidation.emailProblem("nope"))
        assertEquals(AccountError.BAD_EMAIL, AccountValidation.emailProblem("a@b"))
        assertEquals("ali@example.com", AccountValidation.normalizeEmail("  Ali@Example.COM "))
        assertEquals(AccountError.PASSWORD_TOO_SHORT, AccountValidation.passwordProblem("short"))
        assertEquals(AccountError.PASSWORD_WEAK, AccountValidation.passwordProblem("aaaaaaaaaaaa"))
        assertNull(AccountValidation.passwordProblem("correct horse battery"))
    }

    @Test fun `backend error codes map to UI errors`() {
        assertEquals(AccountError.INVALID_CREDENTIALS, AccountError.fromCode("invalid_credentials", 401))
        assertEquals(AccountError.TOO_MANY_ATTEMPTS, AccountError.fromCode("too_many_attempts", 429))
        assertEquals(AccountError.EMAIL_NOT_VERIFIED, AccountError.fromCode("email_not_verified", 403))
        assertEquals(AccountError.PURCHASE_LINKED_ELSEWHERE, AccountError.fromCode("purchase_linked_to_another_account", 409))
        assertEquals(AccountError.UNAUTHORIZED, AccountError.fromCode(null, 401))
        assertEquals(AccountError.SERVER, AccountError.fromCode("internal", 500))
        assertEquals(AccountError.UNKNOWN, AccountError.fromCode("???", 418))
    }
}

class AccountResolverTests {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private val mine = setOf("pro")
    private fun server(token: String, state: SubState = SubState.ACTIVE, expiry: Long = now + 30 * day) = Entitlement("pro", state, expiry, null, false, true, now, EvidenceSource.SERVER, token)
    private fun resolve(purchases: List<PlayPurchase> = emptyList(), account: VerifyOutcome?, cached: Entitlement? = null) =
        SubscriptionResolver.resolve(PlayQuery(true, purchases), mine, true, emptyMap(), emptyMap(), cached, now, account)

    @Test fun `account subscription unlocks a phone whose Google account owns nothing`() {
        val r = resolve(account = VerifyOutcome.Verified(server("acct-token")))
        assertTrue(EntitlementPolicy.decide(r.entitlement, now).granted); assertEquals("acct-token", r.entitlement!!.tokenHash)
    }

    @Test fun `account says expired or on hold means locked`() {
        for (s in listOf(SubState.EXPIRED, SubState.ON_HOLD)) assertFalse(EntitlementPolicy.decide(resolve(account = VerifyOutcome.Verified(server("t", s))).entitlement, now).granted)
        assertNull(resolve(account = VerifyOutcome.Rejected, cached = server("t")).entitlement)
    }

    @Test fun `account unreachable keeps the last server confirmed evidence, never locks on a network error`() {
        val cached = server("t")
        assertEquals(cached, resolve(account = VerifyOutcome.Unavailable, cached = cached).entitlement)
        assertNull(resolve(account = null, cached = cached).entitlement) // not signed in and Play lists nothing: cleared as before
    }

    @Test fun `play store down but account subscription confirmed still unlocks`() {
        val r = SubscriptionResolver.resolve(PlayQuery(false, emptyList()), mine, true, emptyMap(), emptyMap(), null, now, VerifyOutcome.Verified(server("a")))
        assertTrue(EntitlementPolicy.decide(r.entitlement, now).granted)
        val kept = SubscriptionResolver.resolve(PlayQuery(false, emptyList()), mine, true, emptyMap(), emptyMap(), server("c"), now, VerifyOutcome.Unavailable)
        assertTrue(kept.keptCache); assertEquals("c", kept.entitlement!!.tokenHash)
    }

    @Test fun `entitled evidence from either source wins over an expired one`() {
        val play = PlayPurchase("p", listOf("pro"), PlayPurchaseState.PURCHASED, true)
        val r = SubscriptionResolver.resolve(PlayQuery(true, listOf(play)), mine, true, mapOf("p" to VerifyOutcome.Verified(server("p", SubState.EXPIRED))), emptyMap(), null, now, VerifyOutcome.Verified(server("a")))
        assertEquals("a", r.entitlement!!.tokenHash)
    }
}

/**
 * Runs the real backend (play-backend/tools/dev-server.js: worker code + in-memory store + fake Google/mail) and drives it with the Kotlin
 * client the app uses: proves both sides speak the same protocol. Needs `node` on the PATH.
 */
class AccountInteropTests {
    private var proc: Process? = null
    private val haveNode = try { ProcessBuilder("node", "--version").redirectErrorStream(true).start().waitFor() == 0 } catch (e: Exception) { false }
    @AfterTest fun stop() { proc?.destroy() }

    private fun http(method: String, url: String, body: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body.toByteArray()) } }
        return (if (c.responseCode < 400) c.inputStream else c.errorStream).bufferedReader().readText()
    }

    @Test fun `kotlin client and real backend agree on every account flow`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(haveNode, "node not installed")
        proc = ProcessBuilder("node", File("../play-backend/tools/dev-server.js").absolutePath).redirectErrorStream(true).start()
        val info = Json.parseToJsonElement(proc!!.inputStream.bufferedReader().readLine()).jsonObject
        val base = "http://127.0.0.1:${info.getValue("port").jsonPrimitive.content}"
        val ring = PublicKeyRing.fromPems(listOf(info.getValue("publicKeyPem").jsonPrimitive.content))
        val api = AccountApi(base, "device-kotlin-0001", info.getValue("package").jsonPrimitive.content, setOf(info.getValue("product").jsonPrimitive.content), ring)
        assertTrue(api.configured)
        fun lastCode(email: String) = Json.parseToJsonElement(http("GET", "$base/__test/mails")).jsonArray.last { it.jsonObject["to"]?.jsonPrimitive?.content == email }.jsonObject.getValue("code").jsonPrimitive.content

        // e-mail account: register -> verify -> me -> logout
        assertIs<ApiResult.Ok<Unit>>(api.register("Kotlin@Example.com", "correct horse battery"))
        assertEquals(AccountError.EMAIL_NOT_VERIFIED, (api.login("kotlin@example.com", "correct horse battery") as ApiResult.Err).error)
        assertEquals(AccountError.INVALID_CODE, (api.verifyEmail("kotlin@example.com", "000000") as ApiResult.Err).error)
        val s = (api.verifyEmail("kotlin@example.com", lastCode("kotlin@example.com")) as ApiResult.Ok).value
        assertEquals("kotlin@example.com", s.account.email); assertTrue(s.account.emailVerified); assertTrue(s.account.hasPassword)
        assertEquals(s.account.id, (api.me(s.token) as ApiResult.Ok).value.id)
        assertEquals(AccountError.INVALID_CREDENTIALS, (api.login("kotlin@example.com", "wrong password!!") as ApiResult.Err).error)

        // subscription linked to the account, entitlement signed by the backend and accepted by the app's verifier
        assertEquals(AccountError.NO_SUBSCRIPTION.let { VerifyOutcome.Rejected }, api.entitlement(s.token))
        http("POST", "$base/__test/subscription", """{"token":"purchase-token-kotlin-12345","state":"ACTIVE"}""")
        assertIs<ApiResult.Ok<Unit>>(api.linkPurchase(s.token, "purchase-token-kotlin-12345"))
        val v = assertIs<VerifyOutcome.Verified>(api.entitlement(s.token)).entitlement
        assertEquals(SubState.ACTIVE, v.state); assertEquals(EvidenceSource.SERVER, v.source)
        assertTrue(EntitlementPolicy.decide(v, System.currentTimeMillis()).granted)
        http("POST", "$base/__test/subscription", """{"token":"purchase-token-kotlin-12345","state":"EXPIRED"}""")
        assertFalse(EntitlementPolicy.decide(assertIs<VerifyOutcome.Verified>(api.entitlement(s.token)).entitlement, System.currentTimeMillis()).granted)

        // a second account cannot take over a linked subscription
        val other = AccountApi(base, "device-kotlin-0002", info.getValue("package").jsonPrimitive.content, setOf("pro"), ring)
        other.register("second@example.com", "another long password"); val s2 = (other.verifyEmail("second@example.com", lastCode("second@example.com")) as ApiResult.Ok).value
        http("POST", "$base/__test/subscription", """{"token":"purchase-token-kotlin-12345","state":"ACTIVE"}""")
        assertEquals(AccountError.PURCHASE_LINKED_ELSEWHERE, (other.linkPurchase(s2.token, "purchase-token-kotlin-12345") as ApiResult.Err).error)

        // Google sign-in with a token the fake Google signed
        val idToken = http("GET", "$base/__test/id-token?sub=777&email=Google.User@Example.com&nonce=n-1")
        assertEquals(AccountError.GOOGLE_REJECTED, (api.google(idToken, "other-nonce") as ApiResult.Err).error)
        val g = (api.google(idToken, "n-1") as ApiResult.Ok).value
        assertEquals("google.user@example.com", g.account.email); assertTrue(g.account.google); assertFalse(g.account.hasPassword)
        assertNotEquals(g.account.id, s.account.id)

        // logout and delete
        assertIs<ApiResult.Ok<Unit>>(api.logout(s.token))
        assertEquals(AccountError.UNAUTHORIZED, (api.me(s.token) as ApiResult.Err).error)
        assertIs<ApiResult.Ok<Unit>>(api.delete(g.token))
        assertEquals(AccountError.UNAUTHORIZED, (api.me(g.token) as ApiResult.Err).error)
        assertNotNull(info)
    }

    @Test fun `unreachable server is a network error, not a crash`() {
        val api = AccountApi("http://127.0.0.1:1", "device-kotlin-0003", "com.x", setOf("pro"), PublicKeyRing(emptyMap()))
        assertEquals(AccountError.NETWORK, (api.login("a@b.co", "correct horse battery") as ApiResult.Err).error)
        assertEquals(VerifyOutcome.Unavailable, api.entitlement("sm_x"))
        assertEquals(AccountError.ACCOUNTS_NOT_CONFIGURED, (AccountApi("", "d", "p", setOf(), PublicKeyRing(emptyMap())).login("a@b.co", "correct horse battery") as ApiResult.Err).error)
    }
}

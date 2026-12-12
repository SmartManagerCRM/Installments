package com.smartmanager.installments.core

import com.smartmanager.installments.core.access.*
import com.smartmanager.installments.core.licensing.PublicKeyRing
import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.*

private const val DAY = 86_400_000L
private const val T0 = 1_800_000_000_000L

private fun ent(type: String = "trial", status: String = "active", expires: Long? = T0 + 7 * DAY, grace: Int = 0, server: Long = T0) =
    AccessEntitlement("e1", "p", "i1", null, type, status, T0, expires, grace, "x", server)

class AccessPolicyTests {
    @Test fun trialRemindersAtThreeOneAndExpired() {
        assertEquals(Reminder.NONE, AccessPolicy.decide(ent(), T0 + 2 * DAY, null).reminder)
        val d3 = AccessPolicy.decide(ent(), T0 + 4 * DAY + 1000, null); assertEquals(Reminder.THREE_DAYS, d3.reminder); assertTrue(d3.granted); assertEquals(AccessState.TRIAL, d3.state)
        assertEquals(Reminder.ONE_DAY, AccessPolicy.decide(ent(), T0 + 6 * DAY + 1000, null).reminder)
        val x = AccessPolicy.decide(ent(), T0 + 7 * DAY + 1, null); assertFalse(x.granted); assertEquals(Reminder.EXPIRED, x.reminder); assertEquals(AccessState.EXPIRED, x.state)
    }

    @Test fun lifetimeIsValidForever_fixedUsesSignedExpiry_subscriptionGetsGrace() {
        assertTrue(AccessPolicy.decide(ent("lifetime", expires = null), T0 + 4000 * DAY, null).granted)
        assertTrue(AccessPolicy.decide(ent("fixed", expires = T0 + 90 * DAY), T0 + 89 * DAY, null).granted)
        assertFalse(AccessPolicy.decide(ent("fixed", expires = T0 + 90 * DAY), T0 + 91 * DAY, null).granted)
        val sub = ent("monthly", expires = T0 + 30 * DAY, grace = 7)
        assertEquals(AccessState.FULL, AccessPolicy.decide(sub, T0 + 29 * DAY, null).state)
        assertEquals(AccessState.GRACE, AccessPolicy.decide(sub, T0 + 35 * DAY, null).state); assertTrue(AccessPolicy.decide(sub, T0 + 35 * DAY, null).granted)
        assertFalse(AccessPolicy.decide(sub, T0 + 38 * DAY, null).granted)
    }

    @Test fun suspendedRevokedExpiredStatusesNeverGrant_andNothingElseIsDecided() {
        assertEquals(AccessState.SUSPENDED, AccessPolicy.decide(ent("lifetime", "suspended", null), T0, null).state)
        assertEquals(AccessState.REVOKED, AccessPolicy.decide(ent("lifetime", "revoked", null), T0, null).state)
        assertFalse(AccessPolicy.decide(ent("lifetime", "expired", null), T0, null).granted)
        assertEquals(AccessState.NONE, AccessPolicy.decide(null, T0, null).state)
    }

    @Test fun movingTheClockBackDoesNotReviveAnExpiredTrial() {
        val e = ent(server = T0 + 8 * DAY) // server issued this after expiry
        assertFalse(AccessPolicy.decide(e, T0 + 1 * DAY, null).granted)           // phone clock set back
        assertFalse(AccessPolicy.decide(ent(), T0 + 1 * DAY, T0 + 9 * DAY).granted) // last seen later than "now"
    }
}

class AccessEnvelopeTests {
    private val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val ring = PublicKeyRing(mapOf(PublicKeyRing.keyIdOf(kp.public.encoded) to kp.public))
    private fun b64u(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun envelope(payload: String, signWith: java.security.PrivateKey = kp.private, kid: String = PublicKeyRing.keyIdOf(kp.public.encoded)): String {
        val bytes = payload.toByteArray()
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(signWith); update(bytes); sign() }
        return """{"alg":"ES256","fmt":"SMI-ENT2","kid":"$kid","payload":"${b64u(bytes)}","sig":"${b64u(sig)}","v":2}"""
    }
    private val payload = """{"entitlementId":"e1","expiresAt":null,"graceDays":0,"installationId":"inst-1","productId":"p","serverTime":5,"source":"manual","startsAt":1,"status":"active","type":"lifetime","v":2}"""

    @Test fun acceptsGenuineRejectsForgedWrongProductWrongInstallation() {
        val ok = assertIs<AccessVerify.Ok>(AccessEnvelope.verify(envelope(payload), ring, "p", "inst-1")).entitlement
        assertEquals("lifetime", ok.type); assertNull(ok.expiresAtMs)
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertEquals(AccessError.INVALID_SIGNATURE, assertIs<AccessVerify.Failed>(AccessEnvelope.verify(envelope(payload, other.private), ring, "p", "inst-1")).error)
        assertEquals(AccessError.UNKNOWN_KEY, assertIs<AccessVerify.Failed>(AccessEnvelope.verify(envelope(payload, kid = "deadbeef"), ring, "p", "inst-1")).error)
        assertEquals(AccessError.WRONG_PRODUCT, assertIs<AccessVerify.Failed>(AccessEnvelope.verify(envelope(payload), ring, "other", "inst-1")).error)
        assertEquals(AccessError.WRONG_INSTALLATION, assertIs<AccessVerify.Failed>(AccessEnvelope.verify(envelope(payload), ring, "p", "inst-2")).error)
        assertEquals(AccessError.MALFORMED, assertIs<AccessVerify.Failed>(AccessEnvelope.verify("nonsense", ring, "p", "inst-1")).error)
        val tampered = envelope(payload).replace(Regex("\"payload\":\"[^\"]+\""), "\"payload\":\"${b64u(payload.replace("\"lifetime\"", "\"lifetime \"").toByteArray())}\"")
        assertIs<AccessVerify.Failed>(AccessEnvelope.verify(tampered, ring, "p", "inst-1"))
    }
}

/** Runs the REAL backend (sm-backend/tools/dev-server.js) and drives it with the Kotlin client the app uses. Needs node 22+. */
class AccessInteropTests {
    private var proc: Process? = null
    private val node22 = try {
        val p = ProcessBuilder("node", "-p", "process.versions.node.split('.')[0]").redirectErrorStream(true).start()
        (p.inputStream.bufferedReader().readText().trim().toIntOrNull() ?: 0) >= 22
    } catch (e: Exception) { false }
    @AfterTest fun stop() { proc?.destroy() }

    private fun http(method: String, url: String, body: String? = null, auth: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        if (auth != null) c.setRequestProperty("authorization", "Bearer $auth")
        if (body != null) { c.doOutput = true; c.setRequestProperty("content-type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
        return (if (c.responseCode < 400) c.inputStream else c.errorStream).bufferedReader().readText()
    }

    @Test fun `kotlin client and real backend agree on trial, sign-in, checkout, payment, restore and admin activation`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(node22, "node >= 22 not installed")
        proc = ProcessBuilder("node", "--no-warnings", File("../sm-backend/tools/dev-server.js").absolutePath).redirectErrorStream(true).start()
        val info = Json.parseToJsonElement(proc!!.inputStream.bufferedReader().readLine()).jsonObject
        val base = "http://127.0.0.1:${info.getValue("port").jsonPrimitive.content}"
        val admin = info.getValue("adminToken").jsonPrimitive.content
        val product = info.getValue("productId").jsonPrimitive.content
        val api = AccessApi(base, product, PublicKeyRing.fromPems(listOf(info.getValue("publicKeyPem").jsonPrimitive.content)))
        assertTrue(api.configured)
        fun lastCode(email: String) = Json.parseToJsonElement(http("GET", "$base/__test/mails")).jsonArray.last { it.jsonObject["to"]?.jsonPrimitive?.content == email }.jsonObject.getValue("code").jsonPrimitive.content

        // trial starts at first registration (no account), is signed, 7 days
        val (trial, _) = (api.register("kotlin-inst-0001", "kotlin-devkey-0001", "1.0") as AccessResult.Ok).value
        assertEquals("trial", trial.type); assertEquals(7 * DAY, trial.expiresAtMs!! - trial.startsAtMs)
        assertTrue(AccessPolicy.decide(trial, System.currentTimeMillis(), null).granted)
        // reinstall with a new installation id keeps the same end date
        val (again, _) = (api.register("kotlin-inst-0002", "kotlin-devkey-0001", "1.0") as AccessResult.Ok).value
        assertEquals(trial.expiresAtMs, again.expiresAtMs)
        assertEquals(AccessApiError.UNAUTHORIZED, (api.refresh("kotlin-inst-0001", "kotlin-WRONGKEY-0001") as AccessResult.Err).error)

        // passwordless sign-in
        assertEquals(AccessApiError.BAD_EMAIL, (api.requestCode("nope") as AccessResult.Err).error)
        assertIs<AccessResult.Ok<Unit>>(api.requestCode("Buyer@Example.com"))
        assertEquals(AccessApiError.INVALID_CODE, (api.verifyCode("buyer@example.com", "000000", "kotlin-inst-0001", "kotlin-devkey-0001") as AccessResult.Err).error)
        val s = (api.verifyCode("buyer@example.com", lastCode("buyer@example.com"), "kotlin-inst-0001", "kotlin-devkey-0001") as AccessResult.Ok).value
        assertEquals("buyer@example.com", s.email); assertNotNull(s.entitlement); assertEquals(s.accountId, s.entitlement!!.customerId)

        // plans + checkout (external browser URL), redirect alone grants nothing, signed payment webhook does
        val plans = (api.plans() as AccessResult.Ok).value; assertTrue(plans.any { it.id == "lifetime" })
        val co = (api.checkout(s.token, "lifetime") as AccessResult.Ok).value
        assertTrue(co.checkoutUrl.startsWith("https://"))
        assertEquals("pending", (api.paymentStatus(s.token, co.paymentRef) as AccessResult.Ok).value)
        assertEquals("trial", (api.refresh("kotlin-inst-0001", "kotlin-devkey-0001") as AccessResult.Ok).value.first.type)
        http("POST", "$base/__test/pay", """{"paymentRef":"${co.paymentRef}"}""")
        assertEquals("succeeded", (api.paymentStatus(s.token, co.paymentRef) as AccessResult.Ok).value)
        val paid = (api.refresh("kotlin-inst-0001", "kotlin-devkey-0001") as AccessResult.Ok).value.first
        assertEquals("lifetime", paid.type); assertNull(paid.expiresAtMs)
        assertTrue(AccessPolicy.decide(paid, System.currentTimeMillis() + 3650 * DAY, null).granted)

        // restore purchase on a "new phone": fresh installation, verified sign-in, no local data involved
        api.register("kotlin-inst-0003", "kotlin-devkey-0003", "1.0")
        assertIs<AccessResult.Ok<Unit>>(api.requestCode("throttle@example.com"))
        assertEquals(AccessApiError.TOO_SOON, (api.requestCode("throttle@example.com") as AccessResult.Err).error) // 1/min throttle
        assertEquals("lifetime", (api.restorePurchase(s.token, "kotlin-inst-0003") as AccessResult.Ok).value.first.type)

        // admin: suspend -> the app sees it
        val cust = Json.parseToJsonElement(http("GET", "$base/admin/api/search?q=buyer@", auth = admin)).jsonObject.getValue("customers").jsonArray[0].jsonObject.getValue("id").jsonPrimitive.content
        val ent = Json.parseToJsonElement(http("GET", "$base/admin/api/customers/$cust", auth = admin)).jsonObject.getValue("entitlements").jsonArray[0].jsonObject.getValue("id").jsonPrimitive.content
        http("POST", "$base/admin/api/entitlements/$ent/suspend", """{"note":"test"}""", admin)
        val sus = (api.refresh("kotlin-inst-0001", "kotlin-devkey-0001") as AccessResult.Ok).value.first
        assertFalse(AccessPolicy.decide(sus, System.currentTimeMillis(), null).granted); assertEquals(AccessState.SUSPENDED, AccessPolicy.decide(sus, System.currentTimeMillis(), null).state)
        assertIs<AccessResult.Ok<Unit>>(api.signOut(s.token))
        assertEquals(AccessApiError.UNAUTHORIZED, (api.checkout(s.token, "lifetime") as AccessResult.Err).error)
    }
}

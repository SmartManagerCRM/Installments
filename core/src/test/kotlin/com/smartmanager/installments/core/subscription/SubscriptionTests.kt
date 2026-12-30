package com.smartmanager.installments.core.subscription

import com.smartmanager.installments.core.licensing.LicenseCodec
import com.smartmanager.installments.core.licensing.PublicKeyRing
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val HOUR = 3600_000L
private const val DAY = 24 * HOUR

private fun ent(
    state: SubState, expiry: Long? = null, verifiedAt: Long = 0, trial: Boolean = false, grace: Long? = null,
    source: EvidenceSource = EvidenceSource.SERVER, autoRenew: Boolean = true,
) = Entitlement("pro", state, expiry, grace, trial, autoRenew, verifiedAt, source, "h")

class EntitlementPolicyTests {
    private val t0 = 1_800_000_000_000L

    @Test fun `nothing known means locked`() = assertFalse(EntitlementPolicy.decide(null, t0).granted)

    @Test fun `active subscription is unlocked until expiry plus renewal lag`() {
        val e = ent(SubState.ACTIVE, expiry = t0 + 10 * DAY, verifiedAt = t0)
        assertEquals(AccessReason.SUBSCRIBED, EntitlementPolicy.decide(e, t0).reason)
        assertTrue(EntitlementPolicy.decide(e, t0 + 10 * DAY + 5 * HOUR).granted)
        assertFalse(EntitlementPolicy.decide(e, t0 + 10 * DAY + 7 * HOUR).granted)
    }

    @Test fun `trial is reported as trial and unlocked`() {
        val a = EntitlementPolicy.decide(ent(SubState.ACTIVE, expiry = t0 + 7 * DAY, verifiedAt = t0, trial = true), t0 + DAY)
        assertTrue(a.granted); assertTrue(a.trial); assertEquals(AccessReason.TRIAL, a.reason); assertTrue(a.willRenew)
    }

    @Test fun `cancelled subscription keeps access until the paid period ends, then locks`() {
        val e = ent(SubState.CANCELED, expiry = t0 + 3 * DAY, verifiedAt = t0)
        val a = EntitlementPolicy.decide(e, t0 + DAY)
        assertTrue(a.granted); assertEquals(AccessReason.CANCELED_ACTIVE_UNTIL_EXPIRY, a.reason); assertFalse(a.willRenew)
        assertFalse(EntitlementPolicy.decide(e, t0 + 4 * DAY).granted)
    }

    @Test fun `grace period grants access up to its end only`() {
        val e = ent(SubState.IN_GRACE_PERIOD, expiry = t0 - DAY, verifiedAt = t0, grace = t0 + 5 * DAY)
        assertTrue(EntitlementPolicy.decide(e, t0 + 4 * DAY).granted)
        assertEquals(AccessReason.GRACE_PERIOD, EntitlementPolicy.decide(e, t0 + 4 * DAY).reason)
        assertFalse(EntitlementPolicy.decide(e, t0 + 6 * DAY).granted)
        // no end named: conservative default
        val noEnd = ent(SubState.IN_GRACE_PERIOD, verifiedAt = t0)
        assertTrue(EntitlementPolicy.decide(noEnd, t0 + 6 * DAY).granted)
        assertFalse(EntitlementPolicy.decide(noEnd, t0 + 8 * DAY).granted)
    }

    @Test fun `pending hold paused expired revoked unknown never grant access`() {
        for (s in listOf(SubState.PENDING, SubState.ON_HOLD, SubState.PAUSED, SubState.EXPIRED, SubState.REVOKED, SubState.UNKNOWN)) {
            val a = EntitlementPolicy.decide(ent(s, expiry = t0 + 30 * DAY, verifiedAt = t0, grace = t0 + 30 * DAY), t0)
            assertFalse(a.granted, "state $s must not unlock")
        }
        assertEquals(AccessReason.PENDING_PAYMENT, EntitlementPolicy.decide(ent(SubState.PENDING), t0).reason)
        assertEquals(AccessReason.ACCOUNT_HOLD, EntitlementPolicy.decide(ent(SubState.ON_HOLD), t0).reason)
    }

    @Test fun `no network does not lock a paid-up customer`() {
        // verified long ago, still inside the paid period: unlocked even though nothing could be revalidated
        val e = ent(SubState.ACTIVE, expiry = t0 + 300 * DAY, verifiedAt = t0 - 40 * DAY)
        assertTrue(EntitlementPolicy.decide(e, t0).granted)
    }

    @Test fun `winding the clock back does not extend access`() {
        val e = ent(SubState.ACTIVE, expiry = t0 + DAY, verifiedAt = t0)
        val now = t0 + 5 * DAY      // really 5 days later
        val rolledBack = t0         // user sets the phone back
        assertFalse(EntitlementPolicy.decide(e, rolledBack, lastSeenMs = now).granted)
        assertTrue(EntitlementPolicy.decide(e, rolledBack, lastSeenMs = null).granted) // first run: nothing to compare with
    }

    @Test fun `local play evidence without expiry is trusted for a short time only`() {
        val e = ent(SubState.ACTIVE, expiry = null, verifiedAt = t0, source = EvidenceSource.PLAY_LOCAL)
        assertTrue(EntitlementPolicy.decide(e, t0 + 2 * DAY).granted)
        assertFalse(EntitlementPolicy.decide(e, t0 + 4 * DAY).granted)
    }
}

class PurchasePlannerTests {
    private fun p(token: String, state: PlayPurchaseState, ack: Boolean = false, product: String = "pro") = PlayPurchase(token, listOf(product), state, ack)
    private val mine = setOf("pro")

    @Test fun `pending purchase waits and is never acknowledged`() {
        val plan = PurchasePlanner.plan(listOf(p("a", PlayPurchaseState.PENDING)), mine).single()
        assertEquals(PurchaseAction.WAIT_FOR_PAYMENT, plan.action); assertFalse(plan.acknowledgeAfterVerify)
    }

    @Test fun `purchased and unacknowledged is verified then acknowledged once`() {
        val plan = PurchasePlanner.plan(listOf(p("a", PlayPurchaseState.PURCHASED)), mine).single()
        assertEquals(PurchaseAction.VERIFY, plan.action); assertTrue(plan.acknowledgeAfterVerify)
        val acked = PurchasePlanner.plan(listOf(p("a", PlayPurchaseState.PURCHASED, ack = true)), mine).single()
        assertEquals(PurchaseAction.VERIFY, acked.action); assertFalse(acked.acknowledgeAfterVerify)
    }

    @Test fun `duplicates and foreign products are handled idempotently`() {
        val list = listOf(p("a", PlayPurchaseState.PURCHASED), p("a", PlayPurchaseState.PURCHASED), p("b", PlayPurchaseState.PURCHASED, product = "other"))
        val plan = PurchasePlanner.plan(list, mine)
        assertEquals(2, plan.size)
        assertEquals(PurchaseAction.IGNORE, plan.single { it.purchase.tokenHash == "b" }.action)
        assertEquals(plan, PurchasePlanner.plan(list, mine)) // same input, same plan
    }

    @Test fun `best evidence prefers an entitled subscription with the latest expiry`() {
        val t0 = 1_800_000_000_000L
        val old = ent(SubState.EXPIRED, expiry = t0 - DAY, verifiedAt = t0)
        val a = ent(SubState.ACTIVE, expiry = t0 + 5 * DAY, verifiedAt = t0)
        val b = ent(SubState.ACTIVE, expiry = t0 + 9 * DAY, verifiedAt = t0)
        assertEquals(b, PurchasePlanner.best(listOf(old, a, b), t0))
        assertEquals(null, PurchasePlanner.best(emptyList(), t0))
    }
}

class PlaySignatureTests {
    @Test fun `purchase signature verifies and detects tampering`() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val json = """{"orderId":"GPA.1","productId":"pro","purchaseToken":"tok","purchaseState":0}"""
        val sig = Base64.getEncoder().encodeToString(Signature.getInstance("SHA1withRSA").run { initSign(kp.private); update(json.toByteArray()); sign() })
        val pub = Base64.getEncoder().encodeToString(kp.public.encoded)
        assertTrue(PlayPurchaseSignature.verify(json, sig, pub))
        assertFalse(PlayPurchaseSignature.verify(json.replace("pro", "pr0"), sig, pub))
        assertFalse(PlayPurchaseSignature.verify(json, sig, "not a key"))
        assertEquals(64, PlayPurchaseSignature.tokenHash("tok").length)
    }
}

class EntitlementEnvelopeTests {
    private val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val ring = PublicKeyRing.fromPems(listOf("-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(kp.public.encoded) + "\n-----END PUBLIC KEY-----"))
    private val kid = PublicKeyRing.keyIdOf(kp.public.encoded)

    private fun envelope(payload: String, key: java.security.PrivateKey = kp.private, kidOverride: String = kid): String {
        val bytes = payload.toByteArray()
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(key); update(bytes); sign() }
        return """{"alg":"ES256","fmt":"SMI-ENT","kid":"$kidOverride","payload":"${LicenseCodec.b64uEncode(bytes)}","sig":"${LicenseCodec.b64uEncode(sig)}","v":1}"""
    }
    private val payload = """{"autoRenew":true,"expiryMs":1800000000000,"graceEndMs":0,"issuedMs":1799000000000,"pkg":"com.x.app","productId":"pro","state":"ACTIVE","tokenHash":"abc","trial":true,"v":1}"""
    private val products = setOf("pro")

    @Test fun `valid envelope is accepted`() {
        val r = EntitlementEnvelope.verify(envelope(payload), ring, "com.x.app", products, "abc")
        val e = assertIs<EnvelopeResult.Ok>(r).entitlement
        assertEquals(SubState.ACTIVE, e.state); assertTrue(e.trial); assertEquals(1800000000000, e.expiryMs); assertEquals(null, e.graceEndMs)
        assertEquals(EvidenceSource.SERVER, e.source); assertEquals(1799000000000, e.verifiedAtMs)
    }

    @Test fun `tampering and wrong context are rejected`() {
        fun err(text: String, pkg: String = "com.x.app", token: String? = "abc") = assertIs<EnvelopeResult.Failed>(EntitlementEnvelope.verify(text, ring, pkg, products, token)).error
        val good = envelope(payload)
        val forgedPayload = LicenseCodec.b64uEncode(payload.replace("ACTIVE", "EXPIRED").toByteArray())
        val originalPayload = LicenseCodec.b64uEncode(payload.toByteArray())
        assertEquals(EnvelopeError.INVALID_SIGNATURE, err(good.replace(originalPayload, forgedPayload))) // payload edited, signature kept
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertEquals(EnvelopeError.INVALID_SIGNATURE, err(envelope(payload, other.private)))
        assertEquals(EnvelopeError.UNKNOWN_KEY, err(envelope(payload, kidOverride = "deadbeef")))
        assertEquals(EnvelopeError.WRONG_PACKAGE, err(envelope(payload), pkg = "com.other"))
        assertEquals(EnvelopeError.WRONG_PURCHASE, err(envelope(payload), token = "zzz"))
        assertEquals(EnvelopeError.WRONG_PRODUCT, assertIs<EnvelopeResult.Failed>(EntitlementEnvelope.verify(envelope(payload), ring, "com.x.app", setOf("else"))).error)
        assertEquals(EnvelopeError.UNSUPPORTED_VERSION, err(envelope(payload.replace("\"v\":1", "\"v\":2"))))
        assertEquals(EnvelopeError.MALFORMED, err("{not json"))
        assertEquals(EnvelopeError.MALFORMED, err("""{"fmt":"SMI-LIC"}"""))
    }

    @Test fun `unknown state text never unlocks`() {
        val e = assertIs<EnvelopeResult.Ok>(EntitlementEnvelope.verify(envelope(payload.replace("ACTIVE", "WEIRD")), ring, "com.x.app", products)).entitlement
        assertFalse(EntitlementPolicy.decide(e, 1_799_500_000_000).granted)
        assertNotNull(e)
    }
}

/** Entitlements signed by the REAL backend code (play-backend/worker.js) must verify in the Kotlin verifier the app uses. Needs `node` on the PATH. */
class BackendInteropTests {
    private val script = java.io.File("../play-backend/tools/make-sample.js")
    private val dir = java.nio.file.Files.createTempDirectory("ent-samples").toFile()
    private val haveNode = try { ProcessBuilder("node", "--version").redirectErrorStream(true).start().waitFor() == 0 } catch (e: Exception) { false }

    private fun samples(): PublicKeyRing {
        val p = ProcessBuilder("node", script.absolutePath, dir.absolutePath).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(0, p.waitFor(), out)
        return PublicKeyRing.fromPems(listOf(java.io.File(dir, "public.pem").readText()))
    }
    private fun verify(ring: PublicKeyRing, name: String, pkg: String = "com.test.app") =
        EntitlementEnvelope.verify(java.io.File(dir, name).readText(), ring, pkg, setOf("pro"), PlayPurchaseSignature.tokenHash("purchase-token-1234567890"))

    @Test fun `backend signed entitlements verify and decide correctly`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(haveNode, "node not installed")
        val ring = samples()
        val now = 1_800_000_000_000L
        fun access(name: String) = EntitlementPolicy.decide(assertIs<EnvelopeResult.Ok>(verify(ring, name)).entitlement, now + 3600_000)
        assertTrue(access("active.json").granted)
        val trial = access("trial.json"); assertTrue(trial.granted); assertTrue(trial.trial)
        assertEquals(AccessReason.CANCELED_ACTIVE_UNTIL_EXPIRY, access("canceled.json").reason)
        assertEquals(AccessReason.GRACE_PERIOD, access("grace.json").reason)
        assertFalse(access("hold.json").granted)
        assertFalse(access("pending.json").granted)
        assertFalse(access("expired.json").granted)
        assertEquals(EnvelopeError.WRONG_PACKAGE, assertIs<EnvelopeResult.Failed>(verify(ring, "active.json", "com.other.app")).error)
        // a different key ring (another backend / attacker) must not be accepted
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val otherRing = PublicKeyRing.fromPems(listOf("-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(other.public.encoded) + "\n-----END PUBLIC KEY-----"))
        assertIs<EnvelopeResult.Failed>(verify(otherRing, "active.json"))
    }
}

class OfferModelTests {
    private fun phase(price: String, micros: Long, period: String, cycles: Int, rec: Boolean) = OfferPhase(price, micros, "TND", IsoPeriod.parse(period)!!, cycles, rec)
    private val trialOffer = SubscriptionOffer("pro", "monthly", "freetrial7d", "tok-trial", listOf(phase("Free", 0, "P7D", 1, false), phase("TND 29.900", 29_900_000, "P1M", 0, true)))
    private val plain = SubscriptionOffer("pro", "monthly", null, "tok-plain", listOf(phase("TND 29.900", 29_900_000, "P1M", 0, true)))

    @Test fun `iso periods parse`() {
        assertEquals(7, IsoPeriod.parse("P7D")!!.approxDays); assertEquals(7, IsoPeriod.parse("P1W")!!.approxDays)
        assertEquals(30, IsoPeriod.parse("P1M")!!.approxDays); assertEquals(365, IsoPeriod.parse("P1Y")!!.approxDays)
        assertEquals(null, IsoPeriod.parse("garbage")); assertEquals(null, IsoPeriod.parse("P"))
    }

    @Test fun `trial offer is preferred and exposes trial and recurring phases`() {
        val chosen = OfferSelector.choose(listOf(plain, trialOffer))!!
        assertEquals("tok-trial", chosen.offerToken)
        assertEquals(7, chosen.trial!!.period.approxDays); assertEquals("TND 29.900", chosen.recurring!!.formattedPrice)
        assertEquals("tok-plain", OfferSelector.choose(listOf(plain))!!.offerToken)   // returning customer: Play lists no trial offer
        assertEquals(null, OfferSelector.choose(emptyList()))
        assertEquals(null, plain.trial)
    }

    @Test fun `monthly and annual plans are both offered, best offer of each, monthly first`() {
        val annualTrial = SubscriptionOffer("pro", "annual", "freetrial7d", "tok-a-trial", listOf(phase("Free", 0, "P7D", 1, false), phase("$99.99", 99_990_000, "P1Y", 0, true)))
        val annualPlain = SubscriptionOffer("pro", "annual", null, "tok-a-plain", listOf(phase("$99.99", 99_990_000, "P1Y", 0, true)))
        val per = OfferSelector.choosePerPlan(listOf(annualPlain, plain, annualTrial, trialOffer))
        assertEquals(listOf("monthly", "annual"), per.map { it.basePlanId })
        assertEquals(listOf("tok-trial", "tok-a-trial"), per.map { it.offerToken })       // free-trial offer wins within each plan
        assertEquals(listOf("tok-plain"), OfferSelector.choosePerPlan(listOf(plain)).map { it.offerToken })
        assertEquals(emptyList(), OfferSelector.choosePerPlan(emptyList()))
    }
}

class SubscriptionResolverTests {
    private val now = 1_800_000_000_000L
    private val mine = setOf("pro")
    private fun buy(token: String, state: PlayPurchaseState = PlayPurchaseState.PURCHASED, ack: Boolean = false, auto: Boolean = true) = PlayPurchase(token, listOf("pro"), state, ack, auto)
    private fun server(token: String, state: SubState = SubState.ACTIVE, expiry: Long = now + 30 * DAY) = Entitlement("pro", state, expiry, null, false, true, now, EvidenceSource.SERVER, token)
    private fun resolve(
        purchases: List<PlayPurchase>, outcomes: Map<String, VerifyOutcome> = emptyMap(), backend: Boolean = true, ok: Boolean = true,
        sig: Map<String, Boolean> = emptyMap(), cached: Entitlement? = null,
    ) = SubscriptionResolver.resolve(PlayQuery(ok, purchases), mine, backend, outcomes, sig, cached, now)

    @Test fun `verified purchase unlocks and is acknowledged once`() {
        val r = resolve(listOf(buy("a")), mapOf("a" to VerifyOutcome.Verified(server("a"))))
        assertTrue(EntitlementPolicy.decide(r.entitlement, now).granted); assertEquals(listOf("a"), r.acknowledge)
        val again = resolve(listOf(buy("a", ack = true)), mapOf("a" to VerifyOutcome.Verified(server("a"))))
        assertEquals(emptyList(), again.acknowledge)
    }

    @Test fun `pending purchase never unlocks and is never acknowledged`() {
        val r = resolve(listOf(buy("p", PlayPurchaseState.PENDING)))
        assertEquals(SubState.PENDING, r.entitlement!!.state); assertFalse(EntitlementPolicy.decide(r.entitlement, now).granted); assertEquals(emptyList(), r.acknowledge)
    }

    @Test fun `play query failure keeps the cached entitlement (no lock from a service hiccup)`() {
        val cached = server("a")
        val r = resolve(emptyList(), ok = false, cached = cached)
        assertEquals(cached, r.entitlement); assertTrue(r.keptCache)
    }

    @Test fun `empty play answer clears access (expired or refunded subscriptions disappear)`() {
        val r = resolve(emptyList(), cached = server("a"))
        assertEquals(null, r.entitlement); assertFalse(r.keptCache)
        assertFalse(EntitlementPolicy.decide(r.entitlement, now).granted)
    }

    @Test fun `backend unreachable keeps the last confirmed evidence for that purchase`() {
        val cached = server("a")
        val r = resolve(listOf(buy("a", ack = true)), mapOf("a" to VerifyOutcome.Unavailable), cached = cached)
        assertEquals(cached, r.entitlement)
    }

    @Test fun `backend unreachable on a brand new purchase needs Google's signature, then trusts briefly`() {
        val none = resolve(listOf(buy("n")), mapOf("n" to VerifyOutcome.Unavailable))
        assertEquals(null, none.entitlement)
        val signed = resolve(listOf(buy("n")), mapOf("n" to VerifyOutcome.Unavailable), sig = mapOf("n" to true))
        assertTrue(EntitlementPolicy.decide(signed.entitlement, now).granted)
        assertEquals(EvidenceSource.PLAY_LOCAL, signed.entitlement!!.source)
    }

    @Test fun `backend says rejected or the signature is forged means no access`() {
        assertEquals(null, resolve(listOf(buy("x")), mapOf("x" to VerifyOutcome.Rejected)).entitlement)
        assertEquals(null, resolve(listOf(buy("y")), mapOf("y" to VerifyOutcome.Verified(server("y"))), sig = mapOf("y" to false)).entitlement)
    }

    @Test fun `backend verdict ON_HOLD or EXPIRED locks even though Play still lists the purchase`() {
        for (s in listOf(SubState.ON_HOLD, SubState.EXPIRED, SubState.REVOKED)) {
            val r = resolve(listOf(buy("a", ack = true)), mapOf("a" to VerifyOutcome.Verified(server("a", s))))
            assertFalse(EntitlementPolicy.decide(r.entitlement, now).granted, "$s")
            assertEquals(emptyList(), r.acknowledge)
        }
    }

    @Test fun `no backend configured uses Play's report, respecting a cancelled subscription`() {
        val r = resolve(listOf(buy("a", auto = false)), backend = false)
        assertEquals(SubState.CANCELED, r.entitlement!!.state); assertTrue(EntitlementPolicy.decide(r.entitlement, now).granted)
        assertEquals(listOf("a"), r.acknowledge)
        assertEquals(null, resolve(listOf(buy("a")), backend = false, sig = mapOf("a" to false)).entitlement)
    }

    @Test fun `foreign products and duplicates are ignored and the best entitlement wins`() {
        val other = PlayPurchase("z", listOf("other"), PlayPurchaseState.PURCHASED, false)
        val r = resolve(listOf(buy("a"), buy("a"), other, buy("b")), mapOf(
            "a" to VerifyOutcome.Verified(server("a", expiry = now + 5 * DAY)), "b" to VerifyOutcome.Verified(server("b", expiry = now + 90 * DAY))))
        assertEquals("b", r.entitlement!!.tokenHash)
        assertEquals(setOf("a", "b"), r.acknowledge.toSet())
    }
}

class EntitlementCodecTests {
    @Test fun `round trip keeps every field and bad data decodes to null`() {
        val e = Entitlement("pro", SubState.IN_GRACE_PERIOD, 1_800_000_000_000, 1_800_100_000_000, true, false, 1_799_000_000_000, EvidenceSource.SERVER, "abc")
        assertEquals(e, EntitlementCodec.decode(EntitlementCodec.encode(e)))
        val local = Entitlement("pro", SubState.ACTIVE, null, null, false, true, 5, EvidenceSource.PLAY_LOCAL, "t")
        assertEquals(local, EntitlementCodec.decode(EntitlementCodec.encode(local)))
        assertEquals(null, EntitlementCodec.decode("{broken")); assertEquals(null, EntitlementCodec.decode(null)); assertEquals(null, EntitlementCodec.decode(""))
    }
}

package com.smartmanager.installments.core

import com.smartmanager.installments.core.access.PromoCountdown
import com.smartmanager.installments.core.access.PromoStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PromoTests {
    private val offerJson = """{"serverNow":1000000,"firstActivation":true,"promotion":{"entitlementId":"pen_1","promotionId":"prm_1","name":"Welcome Offer","discountType":"percentage","percent":20,"activatedAt":1000000,"expiresAt":260200000,"remainingMs":259200000,
        "plans":[{"planId":"lifetime","name":"Lifetime","type":"lifetime","listPriceMinor":9900,"discountMinor":1980,"finalPriceMinor":7920,"currency":"USD"}]}}"""

    @Test fun parsesServerStatus() {
        val s = PromoStatus.parse(Json.parseToJsonElement(offerJson).jsonObject)
        assertEquals(true, s.firstActivation); val o = assertNotNull(s.offer)
        assertEquals(20.0, o.percent); assertEquals(72, o.durationHours)
        assertEquals(7920L, o.plans.single().finalPriceMinor); assertEquals(9900L, o.plans.single().listPriceMinor)
    }

    @Test fun noOfferIsNull() = assertNull(PromoStatus.parse(Json.parseToJsonElement("""{"serverNow":5,"promotion":null,"last":{"status":"expired","expiredAt":1}}""").jsonObject).offer)

    @Test fun countdownFollowsTheMonotonicClockNotThePhoneDate() {
        val expires = 1_000_000L + 72 * 3_600_000L
        // fetched at server time T, phone has been running for 1 hour (monotonic) -> 71 hours left, whatever the wall clock says
        assertEquals(71 * 3_600_000L, PromoCountdown.remainingMs(expires, 1_000_000L, 500L, 500L + 3_600_000L))
        assertEquals(0L, PromoCountdown.remainingMs(expires, 1_000_000L, 0L, 80 * 3_600_000L))
        assertEquals(72 * 3_600_000L, PromoCountdown.remainingMs(expires, 1_000_000L, 900L, 100L), "a monotonic clock that went backwards (reboot) never extends the offer beyond the server value")
    }

    @Test fun partsForDisplay() {
        val p = PromoCountdown.parts((2 * 24 + 14) * 3_600_000L + 5 * 60_000L)
        assertEquals(Triple(2, 14, 5), Triple(p.days, p.hours, p.minutes))
    }
}

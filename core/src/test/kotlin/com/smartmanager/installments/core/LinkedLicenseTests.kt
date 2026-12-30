package com.smartmanager.installments.core

import com.smartmanager.installments.core.access.AccessEntitlement
import com.smartmanager.installments.core.access.AccessPolicy
import com.smartmanager.installments.core.access.LinkedLicense
import kotlin.test.Test
import kotlin.test.assertEquals

class LinkedLicenseTests {
    private val now = 1_800_000_000_000L
    private fun ent(type: String, status: String = "active", expires: Long? = null, source: String = "payment") =
        AccessEntitlement("e1", "smartmanager.installments", "inst", "c1", type, status, now - 1000, expires, 7, source, now)
    private fun grants(e: AccessEntitlement?) = LinkedLicense.grantsPaidAccess(e, AccessPolicy.decide(e, now, null))

    @Test fun lifetimeAndPaidTermsUnlockThePlayEdition() {
        assertEquals(true, grants(ent("lifetime")))
        assertEquals(true, grants(ent("annual", expires = now + 100 * 86_400_000L)))
        assertEquals(true, grants(ent("monthly", expires = now - 2 * 86_400_000L)))            // inside the 7-day grace
        assertEquals(true, grants(ent("manual", source = "admin")))                              // granted by SmartManager
    }

    @Test fun trialsExpiredRevokedAndMissingNeverUnlockIt() {
        assertEquals(false, grants(ent("trial", expires = now + 86_400_000L)))                   // the direct edition's server trial: Play has its own trial
        assertEquals(false, grants(ent("annual", expires = now - 30 * 86_400_000L)))
        assertEquals(false, grants(ent("lifetime", status = "revoked")))
        assertEquals(false, grants(ent("lifetime", status = "suspended")))
        assertEquals(false, grants(ent("lifetime", source = "provisional")))
        assertEquals(false, grants(null))
    }
}

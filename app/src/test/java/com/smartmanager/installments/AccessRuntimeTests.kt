package com.smartmanager.installments

import com.smartmanager.installments.core.access.AccessApi
import com.smartmanager.installments.core.access.AccessState
import com.smartmanager.installments.core.accounts.HttpTransport
import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.data.access.AccessRuntime
import com.smartmanager.installments.data.access.AccessMessage
import com.smartmanager.installments.data.repo.InMemorySecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccessRuntimeTests {
    private val offline = HttpTransport { _, _, _, _ -> throw java.io.IOException("offline") }
    private fun runtime(clock: FakeClock, secrets: InMemorySecretStore = InMemorySecretStore()) =
        AccessRuntime(AccessApi("https://act.test", "p", PublicKeyRing(emptyMap()), offline), secrets, clock, PublicKeyRing(emptyMap()), "p", "1.0", CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

    @Test fun firstInstallOfflineIsUsableForTheProvisionalWindowThenReadOnlyButNeverLocksData() = runBlocking {
        val clock = FakeClock(); val secrets = InMemorySecretStore()
        val r = runtime(clock, secrets)
        delay(300)
        assertTrue("usable on first install without any account or network", r.state.value.decision.granted)
        assertTrue(r.state.value.provisional)
        clock.advanceDays(8)
        val r2 = runtime(clock, secrets); delay(300)
        assertFalse(r2.state.value.decision.granted)
        assertEquals(AccessState.EXPIRED, r2.state.value.decision.state)
    }

    @Test fun movingTheClockBackDoesNotExtendTheProvisionalTrial() = runBlocking {
        val clock = FakeClock(); val secrets = InMemorySecretStore()
        runtime(clock, secrets); delay(200)
        clock.advanceDays(8)
        runtime(clock, secrets); delay(200)
        clock.now -= 7 * 86_400_000L // user sets the date back
        val r = runtime(clock, secrets); delay(300)
        assertFalse(r.state.value.decision.granted)
    }

    @Test fun purchaseActionsRequireSignInAndOfflineDoesNotCrash() = runBlocking {
        val r = runtime(FakeClock()); delay(200)
        r.restorePurchase().join()
        assertEquals(AccessMessage.NOT_SIGNED_IN, r.state.value.message)
        r.upgrade("lifetime") { error("must not open a browser without a session") }.join()
        assertEquals(AccessMessage.NOT_SIGNED_IN, r.state.value.message)
        r.requestCode("a@example.com").join()
        assertEquals(AccessMessage.NETWORK, r.state.value.message)
    }

    @Test fun refreshStatusOfflineReportsNoConnectionAndKeepsTheCurrentStatus() = runBlocking {
        val r = runtime(FakeClock()); delay(200)
        val before = r.state.value.decision
        r.refreshStatus(showResult = true).join()
        assertEquals(AccessMessage.NETWORK, r.state.value.message)
        assertEquals(before.state, r.state.value.decision.state)
        assertEquals(before.granted, r.state.value.decision.granted)
        assertFalse(r.state.value.busy)
        r.dismissMessage()
        r.refreshStatus(showResult = false).join() // the automatic refresh on screen open is silent
        assertEquals(null, r.state.value.message)
    }
}

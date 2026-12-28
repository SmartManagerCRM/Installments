package com.smartmanager.installments

import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.data.db.PaymentKind
import com.smartmanager.installments.data.db.Status
import com.smartmanager.installments.data.demo.DemoDataset
import com.smartmanager.installments.data.demo.EntryMode
import com.smartmanager.installments.data.repo.CustomerInput
import com.smartmanager.installments.data.repo.InMemorySecretStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DemoModeTests {
    private val env = Env()
    private val ring = PublicKeyRing.fromPems(emptyList())

    @After fun cleanup() { runCatching { env.context.deleteDatabase(com.smartmanager.installments.data.db.AppDatabase.DEMO_NAME) } }

    @Test fun datasetIsComplete_consistent_andAllMathComesFromTheRealLedger() = runBlocking {
        DemoDataset(env.db, env.clock).seed()
        val b = env.db.bulk()
        assertEquals(125, b.customers().size)
        assertTrue(b.products().size >= 30)
        val contracts = b.contracts()
        assertTrue(contracts.size >= 50)
        assertTrue("fully paid contracts", contracts.any { it.status == Status.COMPLETED })
        assertTrue("active contracts", contracts.any { it.status == Status.ACTIVE })
        val today = env.clock.today().toEpochDay()
        val overdue = contracts.filter { c -> env.db.contracts().balances(c.id).any { it.dueDate < today && it.outstandingMinor > 0 } }
        assertTrue("overdue contracts", overdue.size >= 5)
        // partially paid installments exist
        assertTrue(contracts.any { c -> env.db.contracts().balances(c.id).any { it.paidMinor in 1 until it.amountMinor } })
        // every contract: installments add up to the financed amount; payments + remaining add up too
        val payments = b.payments().filter { it.status == Status.POSTED }
        for (c in contracts) {
            val bal = env.db.contracts().balances(c.id)
            assertEquals(c.number, c.financedMinor, bal.sumOf { it.amountMinor })
            val paidInstallments = payments.filter { it.contractId == c.id && it.kind != PaymentKind.DOWN_PAYMENT }.sumOf { it.amountMinor }
            assertEquals(c.number, paidInstallments, bal.sumOf { it.paidMinor })
            assertEquals(c.number, c.financedMinor - paidInstallments, bal.sumOf { it.outstandingMinor })
            assertTrue(c.number, payments.none { it.contractId == c.id && it.paidAt > env.clock.nowMillis() })
        }
        assertEquals(b.payments().size, b.payments().map { it.receiptNumber }.toSet().size)
        assertEquals("Smart Electronics Demo Store", env.db.settings().get("business.name"))
        assertTrue("fictitious phone numbers only", b.customers().all { it.phone.startsWith("00 000") })
    }

    @Test fun datasetIsDeterministic() = runBlocking {
        DemoDataset(env.db, env.clock).seed()
        val first = env.db.bulk().contracts().map { it.originalPriceMinor to it.installmentCount }.sortedBy { it.first * 100 + it.second }
        val env2 = Env(); DemoDataset(env2.db, env2.clock).seed()
        assertEquals(first, env2.db.bulk().contracts().map { it.originalPriceMinor to it.installmentCount }.sortedBy { it.first * 100 + it.second })
    }

    private fun realContainer() = AppContainer(env.context, env.db, env.clock, InMemorySecretStore(), ring)

    @Test fun demoIsIsolatedFromTheRealBusiness_persists_andResets() = runBlocking {
        val real = realContainer()
        val session = real.session!!
        env.customers.save(CustomerInput(null, "Real Customer", "20111222", null, "", null, ""))
        session.chooseDemo()
        session.prepareDemo()
        val demo = session.demo.value
        assertNotNull(demo)
        assertTrue(demo!!.demoMode); assertNotEquals(real.db, demo.db)
        // separate databases: demo has the shop, real still has exactly its own customer
        assertEquals(125, demo.db.bulk().customerCount())
        assertEquals(1, env.db.bulk().customerCount())
        assertTrue(env.db.bulk().contracts().isEmpty())
        // changes in the demo stay in the demo
        demo.customers.save(CustomerInput(null, "Added in demo", "00 000 999", null, "", null, ""))
        assertEquals(126, demo.db.bulk().customerCount()); assertEquals(1, env.db.bulk().customerCount())
        // no account / trial machinery, no backup storage, no updates and always writable inside the demo
        assertNull(demo.access); assertNull(demo.edition); assertNull(demo.updates); assertNull(demo.session)
        assertFalse("the real account/trial machinery was not started", real.accessStarted)
        demo.ledger.createContract(com.smartmanager.installments.data.repo.NewContract(
            demo.db.bulk().customers().first().id, env.clock.today(), "TND", listOf(com.smartmanager.installments.data.repo.NewItem(null, "Test", 1, 100_000)), 0, 0,
            com.smartmanager.installments.core.schedule.Frequency.MONTHLY,
            com.smartmanager.installments.core.schedule.ScheduleGenerator.generate(100_000, 2, com.smartmanager.installments.core.schedule.Frequency.MONTHLY, env.clock.today().plusMonths(1), 1000), "", "", true,
        ))
        // reset restores the original shop and never touches the real database
        session.resetDemo()
        val again = session.demo.value!!
        assertEquals(125, again.db.bulk().customerCount()); assertEquals(58, again.db.bulk().contracts().size)
        assertEquals(listOf("Real Customer"), env.db.bulk().customers().map { it.fullName })
    }

    @Test fun demoStoragePersistsAcrossRestarts() = runBlocking {
        val session = realContainer().session!!
        session.chooseDemo(); session.prepareDemo()
        session.demo.value!!.customers.save(CustomerInput(null, "Kept after restart", "00 000 998", null, "", null, ""))
        session.demo.value!!.db.close()
        // a fresh session (= app restart) opens the same file and does NOT re-seed or lose the change
        val next = realContainer().session!!
        next.resolveInitial()
        assertEquals(EntryMode.DEMO, next.mode.value)
        next.prepareDemo()
        assertEquals(126, next.demo.value!!.db.bulk().customerCount())
    }

    @Test fun freshInstallShowsWelcome_existingUsersDoNot() = runBlocking {
        val fresh = realContainer().session!!
        fresh.resolveInitial()
        assertEquals(EntryMode.WELCOME, fresh.mode.value)
        fresh.chooseReal(); assertEquals(EntryMode.REAL, fresh.mode.value)
        // once the owner chose Sign in, later launches go straight to the business
        val again = realContainer().session!!; again.resolveInitial(); assertEquals(EntryMode.REAL, again.mode.value)
        // a phone that already holds customers is an existing user: no welcome screen
        env.context.getSharedPreferences("smi_entry", 0).edit().clear().commit()
        env.customers.save(CustomerInput(null, "Existing", "20111222", null, "", null, ""))
        val existing = realContainer().session!!; existing.resolveInitial(); assertEquals(EntryMode.REAL, existing.mode.value)
        // exit demo returns to the welcome screen
        existing.chooseDemo(); existing.exitToWelcome(); assertEquals(EntryMode.WELCOME, existing.mode.value)
    }

    private fun session(gate: Boolean, verified: () -> Boolean) =
        com.smartmanager.installments.data.demo.DemoSession(env.context, env.db, env.clock, gateRequired = { gate }, verified = verified) { error("demo container is not needed here") }

    @Test fun newVisitorsMustVerifyAnEmailBeforeDemoOrBusiness_thenChoose() = runBlocking {
        var verified = false
        val s = session(true) { verified }
        s.resolveInitial(); assertEquals(EntryMode.WELCOME, s.mode.value)
        s.startDemo(); assertEquals(EntryMode.VERIFY, s.mode.value)            // Explore demo needs the e-mail too
        s.backToWelcome(); assertEquals(EntryMode.WELCOME, s.mode.value)
        s.startReal(); assertEquals(EntryMode.VERIFY, s.mode.value)             // so does Sign in / Create account
        verified = true; s.emailVerified(); assertEquals(EntryMode.CHOOSE, s.mode.value)
        s.chooseReal(); assertEquals(EntryMode.REAL, s.mode.value)
    }

    @Test fun signingOutLeadsBackToTheFirstScreen_nowAndOnEveryLaterStart_untilTheyEnterAgain() = runBlocking {
        var verified = true
        val s = session(true) { verified }
        s.resolveInitial(); s.chooseReal(); assertEquals(EntryMode.REAL, s.mode.value)
        verified = false; s.signedOut()                                          // the account session was cleared by sign-out
        assertEquals(EntryMode.WELCOME, s.mode.value)
        val restarted = session(true) { verified }; restarted.resolveInitial()    // app killed and reopened
        assertEquals(EntryMode.WELCOME, restarted.mode.value)
        restarted.startReal(); assertEquals(EntryMode.VERIFY, restarted.mode.value)
        verified = true; restarted.emailVerified(); restarted.chooseReal()
        assertEquals(EntryMode.REAL, restarted.mode.value)
        val later = session(true) { verified }; later.resolveInitial()
        assertEquals(EntryMode.REAL, later.mode.value)                           // signed in again: normal start
    }

    @Test fun anAlreadyVerifiedVisitorGoesStraightToWhereTheyTapped_andResumesAtTheChoice() = runBlocking {
        val s = session(true) { true }
        s.resolveInitial(); assertEquals(EntryMode.CHOOSE, s.mode.value)        // verified earlier, never chose
        s.startDemo(); assertEquals(EntryMode.DEMO, s.mode.value)
        val t = session(true) { true }
        t.chooseReal(); t.startDemo()
        assertEquals(EntryMode.DEMO, t.mode.value)
    }

    @Test fun existingUsersAreNeverForcedThroughVerification() = runBlocking {
        env.customers.save(CustomerInput(null, "Existing", "20111222", null, "", null, ""))
        val s = session(true) { false }
        s.resolveInitial(); assertEquals(EntryMode.REAL, s.mode.value)
    }

    @Test fun withoutABackendThereIsNothingToVerifyAgainst() = runBlocking {
        val s = session(false) { false }
        s.resolveInitial(); s.startDemo(); assertEquals(EntryMode.DEMO, s.mode.value)
    }
}

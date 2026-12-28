package com.smartmanager.installments.core

import com.smartmanager.installments.core.risk.CustomerRiskAnalyzer
import com.smartmanager.installments.core.risk.RiskInput
import com.smartmanager.installments.core.risk.RiskInstallment
import com.smartmanager.installments.core.risk.RiskLevel
import com.smartmanager.installments.core.risk.RiskPromise
import com.smartmanager.installments.core.risk.RiskReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CustomerRiskTests {
    private val today = 20_000L
    private fun paid(dueAgo: Int, lateDays: Int = 0, parts: Int = 1) = RiskInstallment(today - dueAgo, 100_000, 100_000, today - dueAgo + lateDays, parts)
    private fun unpaid(dueAgo: Int, paidPart: Long = 0) = RiskInstallment(today - dueAgo, 100_000, paidPart, if (paidPart > 0) today - dueAgo + 1 else null, if (paidPart > 0) 1 else 0)
    private fun future(inDays: Int) = RiskInstallment(today + inDays, 100_000, 0, null, 0)
    private fun run(vararg i: RiskInstallment, promises: List<RiskPromise> = emptyList(), completed: Int = 0) =
        CustomerRiskAnalyzer.analyze(RiskInput(i.toList(), promises, completed, today))

    @Test fun alwaysOnTimeIsLow_withTheGoodRecordShown() {
        val r = run(paid(150), paid(120), paid(90), paid(60), paid(30), paid(2, lateDays = 1), future(28))
        assertEquals(RiskLevel.LOW, r.level); assertEquals(0, r.score)
        assertTrue(r.factors.any { it.reason == RiskReason.ON_TIME_RECORD && it.points < 0 })
        assertEquals(6, r.metrics.paidOnTime); assertEquals(0, r.metrics.paidLate); assertEquals(false, r.limitedHistory)
    }

    @Test fun graceDaysCountAsOnTime() {
        val r = run(paid(90, lateDays = 2), paid(60, lateDays = 2), paid(30, lateDays = 2))
        assertEquals(3, r.metrics.paidOnTime); assertEquals(0, r.metrics.paidLate)
        val r2 = run(paid(90, lateDays = 3), paid(60), paid(30))
        assertEquals(1, r2.metrics.paidLate)
    }

    @Test fun slightlyOverdueWithAGoodRecordIsStillLow_butTwoWeeksOverdueIsMedium() {
        val few = run(paid(90), paid(60), paid(30), unpaid(5))
        assertEquals(RiskLevel.LOW, few.level)
        assertTrue(few.factors.any { it.reason == RiskReason.OVERDUE_NOW && it.a == 5L })
        val r = run(paid(90), paid(60), paid(30), unpaid(12))
        assertEquals(RiskLevel.MEDIUM, r.level)
        val noHistory = run(unpaid(5), paid(40), paid(10, lateDays = 6))
        assertEquals(RiskLevel.MEDIUM, noHistory.level, "a thin record with a late payment and an unpaid installment is medium")
    }

    @Test fun overdueMoreThanThirtyDaysIsAlwaysHigh_evenWithAGoodRecord() {
        val r = run(paid(300), paid(270), paid(240), paid(210), paid(180), paid(150), unpaid(31), completed = 2)
        assertEquals(RiskLevel.HIGH, r.level)
        assertEquals(31, r.metrics.maxDaysOverdue)
    }

    @Test fun repeatedLatePaymentsAreMedium_butAnOccasionalOneIsLow() {
        val often = run(paid(180, lateDays = 12), paid(150), paid(120, lateDays = 9), paid(90), paid(60, lateDays = 15), paid(30))
        assertEquals(RiskLevel.MEDIUM, often.level); assertEquals(3, often.metrics.paidLate); assertTrue(often.metrics.avgDaysLate > 10)
        val once = run(paid(300), paid(270), paid(240), paid(210), paid(180), paid(150), paid(120), paid(90), paid(60), paid(30, lateDays = 4))
        assertEquals(RiskLevel.LOW, once.level)
    }

    @Test fun partialPaymentsAndBrokenPromisesAddRisk() {
        val base = run(paid(60), paid(30), paid(10))
        val parts = run(paid(60, parts = 3), paid(30, parts = 2), unpaid(1, paidPart = 40_000))
        assertTrue(parts.score > base.score); assertTrue(parts.metrics.partialCount >= 2)
        val promises = run(paid(60), paid(30), paid(10), promises = listOf(RiskPromise("BROKEN"), RiskPromise("BROKEN"), RiskPromise("KEPT"), RiskPromise("PENDING")))
        assertEquals(2, promises.metrics.brokenPromises); assertEquals(1, promises.metrics.keptPromises)
        assertEquals(RiskLevel.MEDIUM, promises.level, "two broken promises are never low")
    }

    @Test fun veryOldMultipleOverdueIsHigh_andScoreIsCapped() {
        val r = run(unpaid(90), unpaid(60), unpaid(30), unpaid(10), promises = List(5) { RiskPromise("BROKEN") })
        assertEquals(RiskLevel.HIGH, r.level); assertTrue(r.score >= 90 && r.score <= 100)
    }

    @Test fun newCustomersHaveLimitedHistory_andFutureInstallmentsAreNotCounted() {
        val r = run(future(5), future(35))
        assertEquals(RiskLevel.LOW, r.level); assertEquals(true, r.limitedHistory); assertEquals(0, r.metrics.dueCount)
        assertTrue(r.factors.any { it.reason == RiskReason.NO_HISTORY })
        val first = run(paid(3), future(27))
        assertEquals(true, first.limitedHistory)
    }

    @Test fun cancelledPromisesAndPendingOnesAreNeutral() {
        val r = run(paid(60), paid(30), paid(5), promises = listOf(RiskPromise("CANCELLED"), RiskPromise("PENDING")))
        assertEquals(0, r.metrics.brokenPromises); assertEquals(RiskLevel.LOW, r.level)
    }

    @Test fun completedContractsHelp() {
        val without = run(paid(120, lateDays = 10), paid(90), paid(60), paid(30))
        val with = run(paid(120, lateDays = 10), paid(90), paid(60), paid(30), completed = 2)
        assertTrue(with.score < without.score || without.score == 0)
    }
}

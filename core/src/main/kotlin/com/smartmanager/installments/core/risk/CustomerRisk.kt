package com.smartmanager.installments.core.risk

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class RiskLevel { LOW, MEDIUM, HIGH }

/** One scheduled installment together with what the customer actually paid on it (posted payments only). */
data class RiskInstallment(
    val dueDay: Long,
    val amountMinor: Long,
    val paidMinor: Long,
    /** Day of the payment that last touched this installment; null when nothing was paid on it. */
    val lastPaidDay: Long?,
    /** How many separate payments were applied to it (2 or more = paid in parts). */
    val paymentCount: Int,
)

/** [outcome] is what the retailer recorded: PENDING | KEPT | BROKEN | CANCELLED. */
data class RiskPromise(val outcome: String)

data class RiskInput(
    val installments: List<RiskInstallment>,
    val promises: List<RiskPromise>,
    val completedContracts: Int,
    val todayDay: Long,
)

enum class RiskReason { OVERDUE_NOW, MULTIPLE_OVERDUE, LATE_PAYMENTS, LONG_DELAYS, PARTIAL_PAYMENTS, BROKEN_PROMISES, ON_TIME_RECORD, COMPLETED_CONTRACTS, NO_HISTORY }

/** One line of the explanation. [points] is added to (positive) or taken off (negative) the risk score; [a] / [b] are the numbers to show. */
data class RiskFactor(val reason: RiskReason, val points: Int, val a: Long = 0, val b: Long = 0)

data class RiskMetrics(
    /** Installments whose due date has arrived. */
    val dueCount: Int,
    val paidOnTime: Int,
    val paidLate: Int,
    val avgDaysLate: Double,
    val overdueCount: Int,
    val maxDaysOverdue: Int,
    val partialCount: Int,
    val brokenPromises: Int,
    val keptPromises: Int,
    val completedContracts: Int,
)

data class CustomerRisk(val level: RiskLevel, val score: Int, val factors: List<RiskFactor>, val metrics: RiskMetrics, val limitedHistory: Boolean)

/**
 * Customer risk analysis from payment history: a transparent, rule-based score (0 = safest, 100 = riskiest) and a Low / Medium / High class.
 * Deterministic and explainable on purpose: every point comes from a named factor shown to the retailer, nothing is a black box.
 * (The AI assistant never invents a class: it asks the app, which runs exactly this code, and explains the factors.)
 */
object CustomerRiskAnalyzer {
    /** A payment up to this many days after the due date still counts as on time. */
    const val GRACE_DAYS = 2
    const val MEDIUM_FROM = 15
    const val HIGH_FROM = 45
    /** Fewer settled installments than this = too little history to judge reliably. */
    const val MIN_HISTORY = 3

    fun analyze(input: RiskInput): CustomerRisk {
        val today = input.todayDay
        val due = input.installments.filter { it.dueDay <= today }
        val settled = due.filter { it.paidMinor >= it.amountMinor && it.amountMinor > 0 }
        val onTime = settled.filter { (it.lastPaidDay ?: it.dueDay) <= it.dueDay + GRACE_DAYS }
        val late = settled - onTime.toSet()
        val avgLate = if (late.isEmpty()) 0.0 else late.map { max(0L, (it.lastPaidDay ?: today) - it.dueDay) }.average()
        val overdue = due.filter { it.paidMinor < it.amountMinor && it.dueDay < today }
        val maxOverdue = overdue.maxOfOrNull { (today - it.dueDay).toInt() } ?: 0
        val partial = due.count { it.paymentCount >= 2 || (it.paidMinor in 1 until it.amountMinor) }
        val broken = input.promises.count { it.outcome == "BROKEN" }
        val kept = input.promises.count { it.outcome == "KEPT" }

        val f = mutableListOf<RiskFactor>()
        if (overdue.isNotEmpty()) {
            val p = when { maxOverdue > 60 -> 60; maxOverdue > 30 -> 45; maxOverdue > 7 -> 30; else -> 15 }
            f += RiskFactor(RiskReason.OVERDUE_NOW, p, maxOverdue.toLong(), overdue.size.toLong())
            if (overdue.size > 1) f += RiskFactor(RiskReason.MULTIPLE_OVERDUE, min(15, (overdue.size - 1) * 5), overdue.size.toLong())
        }
        if (late.isNotEmpty()) {
            val ratio = late.size.toDouble() / settled.size
            f += RiskFactor(RiskReason.LATE_PAYMENTS, (ratio * 25).roundToInt().coerceAtLeast(1), late.size.toLong(), settled.size.toLong())
            val delay = min(15, (avgLate / 2).roundToInt())
            if (delay > 0) f += RiskFactor(RiskReason.LONG_DELAYS, delay, avgLate.roundToInt().toLong())
        }
        if (partial > 0) f += RiskFactor(RiskReason.PARTIAL_PAYMENTS, min(10, partial * 3), partial.toLong())
        if (broken > 0) f += RiskFactor(RiskReason.BROKEN_PROMISES, min(20, broken * 8), broken.toLong(), kept.toLong())
        // Good behaviour lowers the score.
        if (settled.size >= 3 && onTime.size.toDouble() / settled.size >= 0.9) f += RiskFactor(RiskReason.ON_TIME_RECORD, if (settled.size >= 6) -20 else -15, onTime.size.toLong(), settled.size.toLong())
        if (input.completedContracts > 0) f += RiskFactor(RiskReason.COMPLETED_CONTRACTS, -min(20, input.completedContracts * 10), input.completedContracts.toLong())

        val limited = settled.size + overdue.size < MIN_HISTORY
        if (due.isEmpty()) f += RiskFactor(RiskReason.NO_HISTORY, 0)
        val score = f.sumOf { it.points }.coerceIn(0, 100)
        var level = when { score >= HIGH_FROM -> RiskLevel.HIGH; score >= MEDIUM_FROM -> RiskLevel.MEDIUM; else -> RiskLevel.LOW }
        // Hard rules: a long unpaid delay or repeatedly broken promises are never "low".
        if (maxOverdue > 30) level = RiskLevel.HIGH
        else if ((maxOverdue > 7 || broken >= 2) && level == RiskLevel.LOW) level = RiskLevel.MEDIUM
        return CustomerRisk(level, score, f, RiskMetrics(due.size, onTime.size, late.size, avgLate, overdue.size, maxOverdue, partial, broken, kept, input.completedContracts), limited)
    }
}

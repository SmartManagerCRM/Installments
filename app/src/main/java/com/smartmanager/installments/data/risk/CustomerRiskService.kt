package com.smartmanager.installments.data.risk

import com.smartmanager.installments.core.risk.CustomerRisk
import com.smartmanager.installments.core.risk.CustomerRiskAnalyzer
import com.smartmanager.installments.core.risk.RiskInput
import com.smartmanager.installments.core.risk.RiskInstallment
import com.smartmanager.installments.core.risk.RiskPromise
import com.smartmanager.installments.data.db.AppDatabase
import com.smartmanager.installments.data.db.Status
import com.smartmanager.installments.util.AppClock
import java.time.Instant

/** A customer's risk class plus the money figures that go with it (per currency, never added across currencies). */
data class RiskResult(
    val customerId: String,
    val risk: CustomerRisk,
    val outstandingMinor: Map<String, Long>,
    val overdueMinor: Map<String, Long>,
)

/**
 * Builds the risk input for every customer from the real records (installment schedule + posted payments + promises) and runs
 * [CustomerRiskAnalyzer] on it. Read-only; nothing is stored, so the class always reflects the data as it is now.
 */
class CustomerRiskService(private val db: AppDatabase, private val clock: AppClock) {

    suspend fun computeAll(): Map<String, RiskResult> {
        val b = db.bulk()
        val zone = clock.zone()
        val today = clock.today().toEpochDay()
        val contracts = b.contracts().filter { it.status == Status.ACTIVE || it.status == Status.COMPLETED }
        if (contracts.isEmpty()) return emptyMap()
        val byId = contracts.associateBy { it.id }
        val postedPaidAt = b.payments().filter { it.status == Status.POSTED }.associate { it.id to Instant.ofEpochMilli(it.paidAt).atZone(zone).toLocalDate().toEpochDay() }
        // payments applied to each installment: how much, when
        val applied = HashMap<String, MutableList<Pair<Long, Long>>>()
        b.allocations().forEach { a -> postedPaidAt[a.paymentId]?.let { day -> applied.getOrPut(a.installmentId) { mutableListOf() } += day to a.amountMinor } }
        val promises = b.promises().groupBy { it.customerId }

        val perCustomer = HashMap<String, MutableList<RiskInstallment>>()
        val outstanding = HashMap<String, HashMap<String, Long>>()
        val overdue = HashMap<String, HashMap<String, Long>>()
        b.installments().forEach { i ->
            val k = byId[i.contractId] ?: return@forEach
            if (i.state != Status.ACTIVE) return@forEach
            val list = applied[i.id].orEmpty()
            val paid = list.sumOf { it.second }
            perCustomer.getOrPut(k.customerId) { mutableListOf() } += RiskInstallment(i.dueDate, i.amountMinor, paid, list.maxOfOrNull { it.first }, list.size)
            val remaining = (i.amountMinor - paid).coerceAtLeast(0)
            if (k.status == Status.ACTIVE && remaining > 0) {
                outstanding.getOrPut(k.customerId) { HashMap() }.merge(k.currency, remaining, Long::plus)
                if (i.dueDate < today) overdue.getOrPut(k.customerId) { HashMap() }.merge(k.currency, remaining, Long::plus)
            }
        }
        val completed = contracts.filter { it.status == Status.COMPLETED }.groupingBy { it.customerId }.eachCount()
        return perCustomer.mapValues { (cid, installments) ->
            val risk = CustomerRiskAnalyzer.analyze(RiskInput(installments, promises[cid].orEmpty().map { RiskPromise(it.outcome) }, completed[cid] ?: 0, today))
            RiskResult(cid, risk, outstanding[cid].orEmpty(), overdue[cid].orEmpty())
        }
    }

    suspend fun compute(customerId: String): RiskResult? = computeAll()[customerId]
}

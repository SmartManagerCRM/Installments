package com.smartmanager.installments.data.assistant

import com.smartmanager.installments.core.assistant.SafeCalculator
import com.smartmanager.installments.core.assistant.ToolExecutor
import com.smartmanager.installments.core.money.Currencies
import com.smartmanager.installments.core.money.MoneyMath
import com.smartmanager.installments.data.db.AppDatabase
import com.smartmanager.installments.data.db.ContractEntity
import com.smartmanager.installments.data.db.CustomerEntity
import com.smartmanager.installments.data.db.InstallmentEntity
import com.smartmanager.installments.data.db.PaymentEntity
import com.smartmanager.installments.data.db.PaymentKind
import com.smartmanager.installments.data.db.Status
import com.smartmanager.installments.util.AppClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate

/**
 * READ-ONLY queries the AI assistant may run on the phone. Each returns a small JSON text (amounts already formatted with their
 * currency, rows capped) - this text is the only business data that is ever sent to the AI. Nothing here writes to the database.
 */
class AssistantTools(private val db: AppDatabase, private val clock: AppClock) : ToolExecutor {

    private class Snap(
        val customers: Map<String, CustomerEntity>, val contracts: List<ContractEntity>, val installments: List<InstallmentEntity>,
        val payments: List<PaymentEntity>, val paidByInstallment: Map<String, Long>, val today: Long,
    ) {
        val contractById = contracts.associateBy { it.id }
        fun outstanding(i: InstallmentEntity) = (i.amountMinor - (paidByInstallment[i.id] ?: 0L)).coerceAtLeast(0)
        /** Installments that still count: active schedule of active contracts. */
        val live = installments.filter { it.state == Status.ACTIVE && contractById[it.contractId]?.status == Status.ACTIVE }
    }

    private suspend fun load(): Snap {
        val b = db.bulk()
        val payments = b.payments()
        val posted = payments.filter { it.status == Status.POSTED }.map { it.id }.toSet()
        val paid = HashMap<String, Long>()
        b.allocations().forEach { if (it.paymentId in posted) paid.merge(it.installmentId, it.amountMinor, Long::plus) }
        return Snap(b.customers().associateBy { it.id }, b.contracts(), b.installments(), payments, paid, clock.today().toEpochDay())
    }

    private fun money(minor: Long, cur: String): String {
        val d = Currencies.of(cur).decimals
        return MoneyMath.format(minor, d) + " " + cur
    }
    private fun date(epochDay: Long) = LocalDate.ofEpochDay(epochDay).toString()
    private fun perCurrency(map: Map<String, Long>): JsonObject = buildJsonObject { map.toSortedMap().forEach { (c, v) -> put(c, money(v, c)) } }

    override fun run(name: String, argumentsJson: String): String = runBlocking {
        val args = runCatching { Json.parseToJsonElement(argumentsJson).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        fun str(k: String) = (args[k] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        fun int(k: String, def: Int, max: Int) = ((args[k] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: def).coerceIn(1, max)
        val out: JsonElement = when (name) {
            "calculate" -> buildJsonObject { SafeCalculator.eval(str("expression")).let { if (it == null) put("error", "invalid expression") else put("result", it) } }
            "get_business_summary" -> summary(load())
            "search_customers" -> searchCustomers(load(), str("query"))
            "get_customer" -> customer(load(), str("customer_id"))
            "list_overdue" -> overdue(load(), int("limit", 15, 40))
            "list_upcoming" -> upcoming(load(), int("days", 7, 90), int("limit", 20, 40))
            "get_collections" -> collections(load(), str("from"), str("to"))
            "get_contract" -> contract(load(), str("number"))
            "top_debtors" -> topDebtors(load(), int("limit", 10, 30))
            "classify_customer" -> classify(load(), str("customer_id"), str("query"))
            "list_customers_by_risk" -> byRisk(load(), str("level"), int("limit", 15, 40))
            else -> buildJsonObject { put("error", "unknown tool") }
        }
        out.toString().take(11_000)
    }

    private val riskService = com.smartmanager.installments.data.risk.CustomerRiskService(db, clock)

    private fun riskJson(s: Snap, r: com.smartmanager.installments.data.risk.RiskResult): JsonObject {
        val k = r.risk; val m = k.metrics
        return buildJsonObject {
            put("customer_id", r.customerId); put("name", s.customers[r.customerId]?.fullName ?: "?")
            put("risk_level", k.level.name); put("risk_score_0_to_100", k.score)
            if (k.limitedHistory) put("note", "limited payment history, the class may change as more payments are recorded")
            put("installments_due_so_far", m.dueCount); put("paid_on_time", m.paidOnTime); put("paid_late", m.paidLate)
            put("average_days_late_when_late", Math.round(m.avgDaysLate).toInt())
            put("overdue_installments_now", m.overdueCount); put("longest_overdue_days", m.maxDaysOverdue)
            put("installments_paid_in_parts", m.partialCount); put("broken_promises", m.brokenPromises); put("kept_promises", m.keptPromises)
            put("completed_contracts", m.completedContracts)
            put("outstanding", perCurrency(r.outstandingMinor)); put("overdue", perCurrency(r.overdueMinor))
            put("reasons", buildJsonArray { k.factors.filter { it.points != 0 }.sortedByDescending { it.points }.forEach { f ->
                add(JsonPrimitive((if (f.points > 0) "raises risk: " else "lowers risk: ") + f.reason.name.lowercase().replace('_', ' ') + " (" + f.a + (if (f.b != 0L) "/" + f.b else "") + ")"))
            } })
        }
    }

    private fun classify(s: Snap, id: String, query: String): JsonElement = runBlocking {
        val all = riskService.computeAll()
        val cid = when {
            id.isNotBlank() && s.customers.containsKey(id) -> id
            else -> { val n = (query.ifBlank { id }).lowercase(); s.customers.values.filter { n.isNotEmpty() && (it.fullName.lowercase().contains(n) || it.phone.contains(n)) }.let { if (it.size == 1) it.first().id else null } }
        }
        if (cid == null) {
            val n = (query.ifBlank { id }).lowercase()
            val hits = s.customers.values.filter { n.isNotEmpty() && it.fullName.lowercase().contains(n) }.take(8)
            return@runBlocking buildJsonObject {
                put("error", if (hits.isEmpty()) "customer not found" else "several customers match, ask which one")
                if (hits.isNotEmpty()) put("matches", buildJsonArray { hits.forEach { add(buildJsonObject { put("customer_id", it.id); put("name", it.fullName) }) } })
            }
        }
        val r = all[cid] ?: return@runBlocking buildJsonObject { put("name", s.customers[cid]?.fullName ?: "?"); put("risk_level", "LOW"); put("note", "no contracts or payment history yet, so no risk can be assessed") }
        riskJson(s, r)
    }

    private fun byRisk(s: Snap, level: String, limit: Int): JsonElement = runBlocking {
        val want = level.uppercase().takeIf { it in setOf("LOW", "MEDIUM", "HIGH") }
        val all = riskService.computeAll().values.filter { s.customers[it.customerId]?.status == Status.ACTIVE }
        val counts = all.groupingBy { it.risk.level.name }.eachCount()
        val rows = all.filter { want == null || it.risk.level.name == want }.sortedByDescending { it.risk.score }
        buildJsonObject {
            put("count_low", counts["LOW"] ?: 0); put("count_medium", counts["MEDIUM"] ?: 0); put("count_high", counts["HIGH"] ?: 0)
            put("rows", buildJsonArray { rows.take(limit).forEach { r ->
                add(buildJsonObject { put("customer_id", r.customerId); put("name", s.customers[r.customerId]?.fullName ?: "?"); put("risk_level", r.risk.level.name); put("score", r.risk.score); put("overdue", perCurrency(r.overdueMinor)); put("outstanding", perCurrency(r.outstandingMinor)) })
            } })
            if (rows.size > limit) put("note", "only the first $limit of ${rows.size} are shown (highest risk first)")
        }
    }

    private fun overdueOf(s: Snap) = s.live.filter { it.dueDate < s.today && s.outstanding(it) > 0 }

    private fun summary(s: Snap): JsonElement {
        val od = overdueOf(s)
        val monthStart = LocalDate.ofEpochDay(s.today).withDayOfMonth(1)
        val zone = clock.zone()
        val collected = s.payments.filter { it.status == Status.POSTED && it.kind != PaymentKind.ADJUSTMENT && Instant.ofEpochMilli(it.paidAt).atZone(zone).toLocalDate() >= monthStart }
        return buildJsonObject {
            put("today", date(s.today))
            put("customers", s.customers.values.count { it.status == Status.ACTIVE })
            put("active_contracts", s.contracts.count { it.status == Status.ACTIVE })
            put("outstanding_total", perCurrency(s.live.groupBy { s.contractById.getValue(it.contractId).currency }.mapValues { (_, l) -> l.sumOf { s.outstanding(it) } }))
            put("overdue_total", perCurrency(od.groupBy { s.contractById.getValue(it.contractId).currency }.mapValues { (_, l) -> l.sumOf { s.outstanding(it) } }))
            put("overdue_installments", od.size)
            put("customers_with_overdue", od.map { s.contractById.getValue(it.contractId).customerId }.toSet().size)
            put("collected_this_month", perCurrency(collected.groupBy { it.currency }.mapValues { (_, l) -> l.sumOf { it.amountMinor } }))
            put("due_next_7_days", s.live.count { it.dueDate in s.today..(s.today + 7) && s.outstanding(it) > 0 })
        }
    }

    private fun balanceOf(s: Snap, customerId: String): Pair<Map<String, Long>, Map<String, Long>> {
        val mine = s.live.filter { s.contractById.getValue(it.contractId).customerId == customerId }
        fun sum(l: List<InstallmentEntity>) = l.groupBy { s.contractById.getValue(it.contractId).currency }.mapValues { (_, x) -> x.sumOf { s.outstanding(it) } }
        return sum(mine) to sum(mine.filter { it.dueDate < s.today })
    }

    private fun searchCustomers(s: Snap, q: String): JsonElement {
        val n = q.lowercase()
        val hits = s.customers.values.filter { n.isNotEmpty() && (it.fullName.lowercase().contains(n) || it.phone.contains(n) || (it.altPhone ?: "").contains(n)) }.take(10)
        return buildJsonObject { put("matches", buildJsonArray { hits.forEach { c ->
            val (out, od) = balanceOf(s, c.id)
            add(buildJsonObject { put("customer_id", c.id); put("name", c.fullName); put("phone", c.phone); put("outstanding", perCurrency(out)); put("overdue", perCurrency(od)) })
        } }) }
    }

    private fun customer(s: Snap, id: String): JsonElement {
        val c = s.customers[id] ?: return buildJsonObject { put("error", "customer not found") }
        val (out, od) = balanceOf(s, id)
        val contracts = s.contracts.filter { it.customerId == id }
        val recent = s.payments.filter { it.customerId == id && it.status == Status.POSTED }.sortedByDescending { it.paidAt }.take(8)
        return buildJsonObject {
            put("name", c.fullName); put("phone", c.phone); put("status", c.status); if (c.notes.isNotBlank()) put("notes", c.notes.take(300))
            put("outstanding", perCurrency(out)); put("overdue", perCurrency(od))
            put("contracts", buildJsonArray { contracts.take(15).forEach { k -> add(buildJsonObject {
                put("number", k.number); put("status", k.status); put("date", date(k.contractDate)); put("financed", money(k.financedMinor, k.currency))
                put("outstanding", money(s.live.filter { it.contractId == k.id }.sumOf { s.outstanding(it) }, k.currency))
            }) } })
            put("recent_payments", buildJsonArray { recent.forEach { p -> add(buildJsonObject {
                put("receipt", p.receiptNumber); put("date", Instant.ofEpochMilli(p.paidAt).atZone(clock.zone()).toLocalDate().toString()); put("amount", money(p.amountMinor, p.currency)); put("method", p.method)
            }) } })
        }
    }

    private fun overdue(s: Snap, limit: Int): JsonElement {
        val rows = overdueOf(s).sortedBy { it.dueDate }
        return buildJsonObject {
            put("total_overdue_installments", rows.size)
            put("rows", buildJsonArray { rows.take(limit).forEach { i ->
                val k = s.contractById.getValue(i.contractId)
                add(buildJsonObject {
                    put("customer", s.customers[k.customerId]?.fullName ?: "?"); put("phone", s.customers[k.customerId]?.phone ?: ""); put("contract", k.number); put("installment_no", i.sequence)
                    put("due", date(i.dueDate)); put("days_late", s.today - i.dueDate); put("amount_due", money(s.outstanding(i), k.currency))
                })
            } })
            if (rows.size > limit) put("note", "only the first $limit of ${rows.size} rows are shown")
        }
    }

    private fun upcoming(s: Snap, days: Int, limit: Int): JsonElement {
        val rows = s.live.filter { it.dueDate in s.today..(s.today + days) && s.outstanding(it) > 0 }.sortedBy { it.dueDate }
        return buildJsonObject {
            put("total", rows.size)
            put("rows", buildJsonArray { rows.take(limit).forEach { i ->
                val k = s.contractById.getValue(i.contractId)
                add(buildJsonObject { put("customer", s.customers[k.customerId]?.fullName ?: "?"); put("contract", k.number); put("due", date(i.dueDate)); put("amount", money(s.outstanding(i), k.currency)) })
            } })
        }
    }

    private fun collections(s: Snap, from: String, to: String): JsonElement {
        val a = runCatching { LocalDate.parse(from) }.getOrNull(); val b = runCatching { LocalDate.parse(to) }.getOrNull()
        if (a == null || b == null) return buildJsonObject { put("error", "dates must be YYYY-MM-DD") }
        val zone = clock.zone()
        val rows = s.payments.filter { it.status == Status.POSTED && it.kind != PaymentKind.ADJUSTMENT && Instant.ofEpochMilli(it.paidAt).atZone(zone).toLocalDate().let { d -> d >= a && d <= b } }
        return buildJsonObject {
            put("from", a.toString()); put("to", b.toString()); put("payments_count", rows.size)
            put("total", perCurrency(rows.groupBy { it.currency }.mapValues { (_, l) -> l.sumOf { it.amountMinor } }))
            put("by_method", buildJsonObject { rows.groupBy { it.method }.toSortedMap().forEach { (m, l) -> put(m, perCurrency(l.groupBy { it.currency }.mapValues { (_, x) -> x.sumOf { it.amountMinor } })) } })
        }
    }

    private fun contract(s: Snap, number: String): JsonElement {
        val k = s.contracts.firstOrNull { it.number.equals(number, ignoreCase = true) } ?: return buildJsonObject { put("error", "contract not found") }
        val sched = s.installments.filter { it.contractId == k.id && it.state == Status.ACTIVE }.sortedBy { it.sequence }
        return buildJsonObject {
            put("number", k.number); put("customer", s.customers[k.customerId]?.fullName ?: "?"); put("status", k.status); put("date", date(k.contractDate))
            put("price", money(k.originalPriceMinor, k.currency)); put("down_payment", money(k.downPaymentMinor, k.currency)); put("financed", money(k.financedMinor, k.currency))
            put("installments", k.installmentCount); put("frequency", k.frequency)
            put("outstanding", money(sched.sumOf { s.outstanding(it) }, k.currency))
            put("schedule", buildJsonArray { sched.take(40).forEach { i -> add(buildJsonObject {
                put("no", i.sequence); put("due", date(i.dueDate)); put("amount", money(i.amountMinor, k.currency)); put("paid", money(s.paidByInstallment[i.id] ?: 0L, k.currency))
            }) } })
        }
    }

    private fun topDebtors(s: Snap, limit: Int): JsonElement {
        val by = s.live.groupBy { s.contractById.getValue(it.contractId).customerId }
        val rows = by.map { (cid, l) ->
            val cur = s.contractById.getValue(l.first().contractId).currency
            Triple(cid, cur, l.filter { s.contractById.getValue(it.contractId).currency == cur }.sumOf { s.outstanding(it) })
        }.sortedByDescending { it.third }.take(limit)
        return buildJsonObject { put("rows", buildJsonArray { rows.forEach { (cid, cur, v) -> add(buildJsonObject { put("customer", s.customers[cid]?.fullName ?: "?"); put("customer_id", cid); put("outstanding", money(v, cur)) }) } }) }
    }
}

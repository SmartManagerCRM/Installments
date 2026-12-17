package com.smartmanager.installments.data.demo

import androidx.room.withTransaction
import com.smartmanager.installments.core.payments.AllocationRule
import com.smartmanager.installments.core.reminders.ReminderType
import com.smartmanager.installments.core.schedule.Frequency
import com.smartmanager.installments.core.schedule.ScheduleGenerator
import com.smartmanager.installments.data.db.AppDatabase
import com.smartmanager.installments.data.repo.CollectionRepository
import com.smartmanager.installments.data.repo.CustomerInput
import com.smartmanager.installments.data.repo.CustomerRepository
import com.smartmanager.installments.data.repo.LedgerRepository
import com.smartmanager.installments.data.repo.NewContract
import com.smartmanager.installments.data.repo.NewItem
import com.smartmanager.installments.data.repo.PaymentRequest
import com.smartmanager.installments.data.repo.ProductInput
import com.smartmanager.installments.data.repo.ProductRepository
import com.smartmanager.installments.data.repo.SettingKeys
import com.smartmanager.installments.data.repo.SettingsRepository
import com.smartmanager.installments.util.AppClock
import java.time.LocalDate
import java.util.Random

/**
 * The fictional "Smart Electronics Demo Store". It is created through the SAME repositories the real app uses
 * (customers, products, ledger), so every contract, schedule, receipt, balance, dashboard figure, report and assistant answer
 * is computed by the real business logic - nothing is faked or pre-computed. Dates are relative to today, so the demo always
 * has current, overdue and upcoming installments. The generator is deterministic (fixed seed): Reset gives the same shop again.
 */
class DemoDataset(private val db: AppDatabase, private val clock: AppClock) {
    private val guard = com.smartmanager.installments.data.repo.WriteGuard { }
    private val ledger = LedgerRepository(db, clock, guard)
    private val customers = CustomerRepository(db, clock, guard)
    private val products = ProductRepository(db, clock, guard)
    private val collection = CollectionRepository(db, clock, guard)
    private val settings = SettingsRepository(db)

    suspend fun isSeeded(): Boolean = db.settings().get(SEEDED_KEY) == "1"

    suspend fun seed() {
        val rnd = Random(20260101L)
        val today = clock.today()
        val zone = clock.zone()

        settings.put(SettingKeys.BUSINESS_NAME, "Smart Electronics Demo Store")
        settings.put(SettingKeys.BUSINESS_PHONE, "00 000 000")
        settings.put(SettingKeys.BUSINESS_ADDRESS, "1 Demo Avenue, Fictional City")
        settings.put(SettingKeys.CURRENCY, CURRENCY)
        settings.put(SettingKeys.RECEIPT_FOOTER, "Demonstration receipt - fictitious data")

        val customerIds = (0 until CUSTOMERS).map { i ->
            val (first, last) = if (i % 3 == 0) ARABIC_FIRST[i / 3 % ARABIC_FIRST.size] to ARABIC_LAST[(i / 3 * 7 + 3) % ARABIC_LAST.size]
            else LATIN_FIRST[i % LATIN_FIRST.size] to LATIN_LAST[(i * 5 + i / 7) % LATIN_LAST.size]
            customers.save(CustomerInput(null, "$first $last", phone(i + 1), null, CITIES[i % CITIES.size], null, "Demo customer"))
        }
        // (name, category, price in dinars) - the app stores money in thousandths of a dinar.
        val catalog = listOf(
            Triple("Samsung Refrigerator 400L", "Refrigerators", 1900), Triple("LG Refrigerator Side-by-Side", "Refrigerators", 3400), Triple("Beko Freezer 250L", "Refrigerators", 1150),
            Triple("LG Washing Machine 8kg", "Washing", 1450), Triple("Samsung Washing Machine 9kg", "Washing", 1750), Triple("Bosch Dishwasher", "Washing", 2100),
            Triple("Samsung Smart TV 55\"", "TV & Audio", 2300), Triple("LG OLED TV 65\"", "TV & Audio", 4800), Triple("Hisense TV 43\"", "TV & Audio", 980), Triple("Sony Soundbar", "TV & Audio", 620),
            Triple("iPhone 14 128GB", "Phones", 3100), Triple("Samsung Galaxy S23", "Phones", 2800), Triple("Xiaomi Redmi Note 12", "Phones", 790), Triple("Tecno Spark 10", "Phones", 420),
            Triple("HP Laptop 15\"", "Computers", 1900), Triple("Lenovo IdeaPad 3", "Computers", 1600), Triple("MacBook Air M2", "Computers", 4900), Triple("Canon Printer", "Computers", 450),
            Triple("Air Conditioner 12000 BTU", "Air conditioning", 1650), Triple("Air Conditioner 18000 BTU", "Air conditioning", 2250), Triple("Ceiling Fan", "Air conditioning", 190),
            Triple("Gas Cooker 5 burners", "Kitchen", 1350), Triple("Microwave Oven 30L", "Kitchen", 520), Triple("Espresso Machine", "Kitchen", 890), Triple("Blender Set", "Kitchen", 240), Triple("Air Fryer", "Kitchen", 380),
            Triple("Living Room Sofa Set", "Furniture", 3600), Triple("Bedroom Set", "Furniture", 4200), Triple("Dining Table 6 chairs", "Furniture", 2100), Triple("Vacuum Cleaner", "Home care", 680), Triple("Water Heater 80L", "Home care", 760),
        )
        val productIds = catalog.map { (n, c, p) -> products.save(ProductInput(null, n, "DEMO-" + n.take(3).uppercase().filter { it.isLetter() } + p, c, p * 1000L, p * 800L, null, "")) }

        // 58 contracts for 52 different customers. Profile decides how the customer pays (so every report has something to show).
        val profiles = listOf(PAID, ON_TIME, ON_TIME, LATE_1, ON_TIME, PARTIAL, ON_TIME, LATE_2, PAID, ON_TIME, LATE_3, ON_TIME)
        for (n in 0 until CONTRACTS) {
            val cust = customerIds[(n * 2 + n / 29) % CUSTOMERS]
            val profile = profiles[n % profiles.size]
            val productIdx = (n * 7 + 3) % catalog.size
            val second = if (n % 5 == 0) (productIdx + 11) % catalog.size else -1
            val duration = if (profile == PAID) listOf(4, 6, 6, 8)[n % 4] else listOf(6, 9, 12, 12, 18, 24)[n % 6]
            val freq = if (n % 9 == 4) Frequency.WEEKLY else Frequency.MONTHLY
            val count = if (freq == Frequency.WEEKLY) duration * 4 else duration
            // How long ago it started: fully paid contracts started early enough to be finished; others anywhere in the last ~14 months.
            val monthsAgo = if (profile == PAID) duration + 1 + n % 4 else (n * 3) % 14 + 1
            val start = today.minusMonths(monthsAgo.toLong()).plusDays((n % 17).toLong())
            val items = listOfNotNull(productIdx, second.takeIf { it >= 0 }).map { catalog[it] }
            val totalMinor = items.sumOf { it.third * 1000L }
            val down = (totalMinor * (10 + (n % 4) * 5) / 100) / 10_000 * 10_000
            val financed = totalMinor - down
            val sched = ScheduleGenerator.generate(financed, count, freq, if (freq == Frequency.WEEKLY) start.plusWeeks(1) else start.plusMonths(1), 1000)
            db.withTransaction {
                val id = ledger.createContract(
                    NewContract(
                        cust, start, CURRENCY,
                        listOfNotNull(NewItem(productIds[productIdx], catalog[productIdx].first, 1, catalog[productIdx].third * 1000L), second.takeIf { it >= 0 }?.let { NewItem(productIds[it], catalog[it].first, 1, catalog[it].third * 1000L) }),
                        0, down, freq, sched, "", "Demo contract", true, listOf("CASH", "CASH", "CARD", "BANK_TRANSFER")[n % 4], null, false,
                        start.atStartOfDay(zone).toInstant().toEpochMilli() + 10 * 3_600_000L,
                    ),
                )
                val due = sched.filter { !it.dueDate.isAfter(today) }
                // installments the customer has paid, by profile
                val paidCount = when (profile) {
                    PAID -> sched.size.coerceAtMost(due.size)
                    ON_TIME -> due.size
                    LATE_1 -> (due.size - 1).coerceAtLeast(0)
                    LATE_2 -> (due.size - 2).coerceAtLeast(0)
                    LATE_3 -> (due.size - 3).coerceAtLeast(0)
                    else -> (due.size - 1).coerceAtLeast(0) // PARTIAL: one installment short, plus a part payment below
                }
                sched.take(paidCount).forEachIndexed { k, s ->
                    val late = if (profile == ON_TIME || profile == PAID) rnd.nextInt(4) else rnd.nextInt(9)
                    val paidAt = minOf(s.dueDate.plusDays(late.toLong()), today).atStartOfDay(zone).toInstant().toEpochMilli() + (9 + rnd.nextInt(8)) * 3_600_000L
                    ledger.recordPayment(PaymentRequest("demo-$n-$k", id, s.amountMinor, listOf("CASH", "CASH", "BANK_TRANSFER", "CARD")[(n + k) % 4], null, "", minOf(paidAt, clock.nowMillis() - 60_000L), null, AllocationRule.OLDEST_FIRST, true))
                }
                if (profile == PARTIAL && paidCount < due.size) {
                    ledger.recordPayment(PaymentRequest("demo-$n-part", id, sched[paidCount].amountMinor * 2 / 5 / 1000 * 1000, "CASH", null, "Part payment", clock.nowMillis() - 3 * 86_400_000L, null, AllocationRule.OLDEST_FIRST, true))
                }
                // A few overdue customers have promised a date; a few reminders have been prepared.
                if (profile == LATE_2 || profile == LATE_3) {
                    runCatching { collection.addPromise(cust, id, sched[paidCount].amountMinor, today.plusDays(1L + n % 5).toEpochDay(), "Promised to pay") }
                    if (n % 2 == 0) runCatching { collection.recordReminderPrepared(cust, id, ReminderType.OVERDUE, "Demo reminder (nothing was sent)") }
                }
            }
        }
        settings.put(SEEDED_KEY, "1")
    }

    private fun phone(i: Int) = "00 000 %03d".format(i) // not a dialable number anywhere: a demo can never message a real person

    companion object {
        const val SEEDED_KEY = "demo.seeded"
        const val CURRENCY = "TND"
        const val CUSTOMERS = 125
        const val CONTRACTS = 58
        private const val PAID = 0; private const val ON_TIME = 1; private const val LATE_1 = 2; private const val LATE_2 = 3; private const val LATE_3 = 4; private const val PARTIAL = 5
        private val ARABIC_FIRST = listOf("أحمد", "فاطمة", "محمد", "سلمى", "يوسف", "نور", "عبد الله", "مريم", "خالد", "ليلى", "كريم", "ريم", "سامي", "هدى")
        private val ARABIC_LAST = listOf("بن علي", "الجبالي", "المنصوري", "الغربي", "السعيد", "بن صالح", "الخليفي", "الطرابلسي", "العياري", "الحداد")
        private val LATIN_FIRST = listOf("Karim", "Ines", "Mohamed", "Salma", "Amine", "Sarra", "Walid", "Rania", "Hichem", "Olfa", "Nabil", "Mouna", "Slim", "Hela", "Fares", "Dorra", "Anis", "Amel", "Rami", "Yasmine", "Marc", "Sophie", "John", "Emma")
        private val LATIN_LAST = listOf("Trabelsi", "Ben Salah", "Mansouri", "Gharbi", "Khelifi", "Jebali", "Haddad", "Chaabane", "Dridi", "Ayari", "Bouzid", "Mejri", "Sassi", "Hamdi", "Martin", "Dupont", "Smith")
        private val CITIES = listOf("Demo City North", "Demo City South", "Demo City East", "Demo City West", "Demo Village")
    }
}

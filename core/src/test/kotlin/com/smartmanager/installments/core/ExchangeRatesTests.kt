package com.smartmanager.installments.core

import com.smartmanager.installments.core.money.ExchangeRates
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExchangeRatesTests {
    private val r = ExchangeRates(mapOf("USD" to 1.0, "TND" to 3.0, "EUR" to 0.9, "JPY" to 150.0, "IQD" to 1300.0))

    @Test fun sameCurrencyIsExact() = assertEquals(1_234_567L, r.convert(1_234_567L, "TND", "TND"))

    @Test fun convertsBetweenCurrenciesWithTheirOwnDecimals() {
        // 300.000 TND (3 decimals) = 100.00 USD (2 decimals)
        assertEquals(10_000L, r.convert(300_000L, "TND", "USD"))
        // 100.00 USD = 300.000 TND
        assertEquals(300_000L, r.convert(10_000L, "USD", "TND"))
        // 90.00 EUR = 100.00 USD = 15000 JPY (0 decimals)
        assertEquals(15_000L, r.convert(9_000L, "EUR", "JPY"))
        assertEquals(130_000L, r.convert(10_000L, "USD", "IQD"))
    }

    @Test fun roundsHalfUpAndUnknownIsNull() {
        assertEquals(3L, r.convert(100L, "TND", "USD"))   // 0.100 TND = 0.0333 USD = 3.33 cents -> 3
        assertEquals(3L, r.convert(75L, "TND", "USD"))    // 0.075 TND = 0.025 USD = 2.5 cents -> rounds half up to 3

    }

    @Test fun unknownCurrenciesCannotBeConverted() {
        assertNull(r.convert(100L, "TND", "XXX")); assertTrue(!r.canConvert("TND", "XXX")); assertTrue(r.canConvert("XXX", "XXX"))
    }

    @Test fun parsesTheFeedAndRejectsGarbage() {
        val rates = (1..30).joinToString(",") { "\"C$it\":$it.5" }
        val ok = ExchangeRates.parse("""{"result":"success","rates":{"USD":1,"TND":3.1,$rates}}""", 5L)
        assertNotNull(ok); assertEquals(3.1, ok.rate("tnd")); assertTrue(ok.live); assertEquals(5L, ok.updatedAtMs)
        assertNull(ExchangeRates.parse("""{"result":"error"}""", 0)); assertNull(ExchangeRates.parse("not json", 0)); assertNull(ExchangeRates.parse("""{"rates":{"USD":1}}""", 0))
    }

    @Test fun builtInRatesCoverEverySupportedCurrency() {
        com.smartmanager.installments.core.money.Currencies.supported.forEach { assertNotNull(ExchangeRates.APPROXIMATE.rate(it.code), it.code) }
    }
}

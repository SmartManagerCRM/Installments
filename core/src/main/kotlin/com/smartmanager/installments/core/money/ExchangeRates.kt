package com.smartmanager.installments.core.money

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * Exchange rates quoted per 1 US dollar. Used ONLY to show amounts in the currency the owner chose to view; recorded contracts and
 * payments are never rewritten, so a rate change can never alter what a customer owes.
 */
class ExchangeRates(private val perUsd: Map<String, Double>, val updatedAtMs: Long = 0L, val live: Boolean = false) {
    fun rate(code: String): Double? = perUsd[code.uppercase()]?.takeIf { it > 0.0 }
    fun canConvert(from: String, to: String): Boolean = from.equals(to, true) || (rate(from) != null && rate(to) != null)

    /** [minor] units of [from] expressed in minor units of [to] (half-up), or null when a rate is unknown. */
    fun convert(minor: Long, from: String, to: String): Long? {
        if (from.equals(to, true)) return minor
        val rf = rate(from) ?: return null
        val rt = rate(to) ?: return null
        val units = BigDecimal.valueOf(minor).movePointLeft(Currencies.of(from).decimals)
        val inUsd = units.divide(BigDecimal.valueOf(rf), MathContext.DECIMAL64)
        val target = Currencies.of(to).decimals
        return inUsd.multiply(BigDecimal.valueOf(rt)).setScale(target, RoundingMode.HALF_UP).movePointRight(target).toLong()
    }

    companion object {
        /** Parses the open exchange-rate feed ({"result":"success","rates":{"USD":1,"TND":3.1,...}}). Null when unusable. */
        fun parse(json: String, nowMs: Long): ExchangeRates? = try {
            val o = Json.parseToJsonElement(json).jsonObject
            if (o["result"]?.jsonPrimitive?.contentOrNull.let { it != null && it != "success" }) null
            else {
                val rates = o["rates"]?.jsonObject?.mapNotNull { (k, v) -> v.jsonPrimitive.doubleOrNull?.takeIf { it > 0 }?.let { k.uppercase() to it } }?.toMap().orEmpty()
                if (rates["USD"] == null || rates.size < 20) null else ExchangeRates(rates, nowMs, true)
            }
        } catch (e: Exception) { null }

        /** Approximate rates shipped with the app so conversion also works offline before the first online update. */
        val APPROXIMATE = ExchangeRates(
            mapOf(
                "USD" to 1.0, "TND" to 3.05, "DZD" to 134.0, "MAD" to 9.3, "LYD" to 4.8, "EGP" to 49.0, "SAR" to 3.75, "AED" to 3.6725, "QAR" to 3.64,
                "KWD" to 0.307, "BHD" to 0.376, "OMR" to 0.385, "JOD" to 0.709, "IQD" to 1310.0, "SYP" to 13000.0, "LBP" to 89500.0, "YER" to 250.0,
                "SDG" to 600.0, "MRU" to 40.0, "TRY" to 40.0, "ILS" to 3.6, "IRR" to 42000.0, "PKR" to 280.0, "AFN" to 70.0, "INR" to 85.0, "EUR" to 0.92,
                "GBP" to 0.78, "CHF" to 0.88, "CAD" to 1.38, "AUD" to 1.55, "NZD" to 1.68, "JPY" to 150.0, "CNY" to 7.2, "KRW" to 1400.0, "RUB" to 90.0,
                "UAH" to 41.0, "PLN" to 4.0, "CZK" to 23.0, "HUF" to 370.0, "RON" to 4.6, "SEK" to 10.5, "NOK" to 10.7, "DKK" to 6.9, "ZAR" to 18.0,
                "NGN" to 1550.0, "KES" to 129.0, "GHS" to 15.0, "XOF" to 600.0, "XAF" to 600.0, "BRL" to 5.5, "MXN" to 19.0, "SGD" to 1.34, "MYR" to 4.4,
                "IDR" to 16000.0, "THB" to 34.0, "AZN" to 1.7, "GEL" to 2.7,
            ),
        )
    }
}

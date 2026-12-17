package com.smartmanager.installments.data.fx

import android.content.Context
import com.smartmanager.installments.BuildConfig
import com.smartmanager.installments.core.accounts.UrlConnectionTransport
import com.smartmanager.installments.core.money.ExchangeRates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Exchange rates used to SHOW amounts in the currency chosen in Settings. Works offline (rates shipped with the app, then the last
 * downloaded ones); refreshes at most twice a day when the phone is online. Nothing about the business is ever sent: it is a plain download.
 */
class RatesStore private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("smi_fx", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _rates = MutableStateFlow(load())
    val rates: StateFlow<ExchangeRates> = _rates.asStateFlow()
    @Volatile private var running = false

    private fun load(): ExchangeRates {
        val json = prefs.getString("json", null) ?: return ExchangeRates.APPROXIMATE
        return ExchangeRates.parse(json, prefs.getLong("at", 0L)) ?: ExchangeRates.APPROXIMATE
    }

    /** Downloads fresh rates when the saved ones are older than 12 hours. Silent on any failure. Builds without network access (debug/tests) never call out. */
    fun refreshAsync(force: Boolean = false) {
        if (BuildConfig.ACTIVATION_URL.isBlank() || running) return
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong("at", 0L) < 12 * 3_600_000L) return
        running = true
        scope.launch {
            try {
                val r = UrlConnectionTransport(connectMs = 8_000, readMs = 15_000).send("GET", URL, emptyMap(), null)
                if (r.status in 200..299) ExchangeRates.parse(r.body, now)?.let {
                    prefs.edit().putString("json", r.body).putLong("at", now).apply()
                    _rates.value = it
                }
            } catch (e: Exception) { /* offline: keep what we have */ } finally { running = false }
        }
    }

    companion object {
        private const val URL = "https://open.er-api.com/v6/latest/USD"
        @Volatile private var instance: RatesStore? = null
        fun get(context: Context): RatesStore = instance ?: synchronized(this) { instance ?: RatesStore(context).also { instance = it } }
    }
}

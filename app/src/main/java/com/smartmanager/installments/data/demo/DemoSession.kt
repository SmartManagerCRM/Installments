package com.smartmanager.installments.data.demo

import android.content.Context
import com.smartmanager.installments.AppContainer
import com.smartmanager.installments.data.db.AppDatabase
import com.smartmanager.installments.util.AppClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class EntryMode { LOADING, WELCOME, VERIFY, CHOOSE, DEMO, REAL }

/**
 * Which environment the app is showing: the first-launch welcome screen, the DEMO shop or the owner's REAL business.
 *
 * The two environments never share storage: the demo shop lives in its own database file ([AppDatabase.DEMO_NAME]) behind its own
 * [AppContainer] (own repositories, calculators, reports, assistant tools), built only when the owner chooses "Explore demo".
 * The REAL container is never given to the demo screens, so a screen in demo mode cannot reach real records even by mistake.
 * Nothing here starts the account / trial / license machinery: that starts only when the owner chooses Sign in / Create account.
 */
class DemoSession(
    private val context: Context,
    private val realDb: AppDatabase,
    private val clock: AppClock,
    /** True when new visitors must verify an e-mail (OTP) before entering the demo or the business. */
    private val gateRequired: () -> Boolean = { false },
    private val verified: () -> Boolean = { false },
    private val demoContainer: (AppDatabase) -> AppContainer,
) {
    private val prefs = context.getSharedPreferences("smi_entry", Context.MODE_PRIVATE)
    private val _mode = MutableStateFlow(EntryMode.LOADING)
    val mode: StateFlow<EntryMode> = _mode.asStateFlow()
    private val _demo = MutableStateFlow<AppContainer?>(null)
    /** The demo shop's container once it is ready (null while it is being prepared). */
    val demo: StateFlow<AppContainer?> = _demo.asStateFlow()
    private val _error = MutableStateFlow(false)
    val error: StateFlow<Boolean> = _error.asStateFlow()
    private val lock = Mutex()

    /** Decides the first screen. Anyone who already used the app (updated install, or records on the phone) goes straight to their business. */
    suspend fun resolveInitial() {
        if (_mode.value != EntryMode.LOADING) return
        _mode.value = when {
            // Signed out on purpose: always back to the first screen (the business data stays on the phone; signing in again brings it back).
            prefs.getBoolean(K_OUT, false) -> if (gateRequired() && verified()) EntryMode.CHOOSE else EntryMode.WELCOME
            prefs.getBoolean(K_DEMO, false) -> EntryMode.DEMO
            prefs.getBoolean(K_REAL, false) -> EntryMode.REAL
            existingUser() -> { prefs.edit().putBoolean(K_REAL, true).apply(); EntryMode.REAL }
            gateRequired() && verified() -> EntryMode.CHOOSE   // verified earlier but never chose: ask now
            else -> EntryMode.WELCOME
        }
    }

    private suspend fun existingUser(): Boolean {
        val updated = runCatching {
            val p = context.packageManager.getPackageInfo(context.packageName, 0)
            p.lastUpdateTime > p.firstInstallTime + 60_000L
        }.getOrDefault(false)
        if (updated) return true
        return runCatching { withContext(Dispatchers.IO) { realDb.bulk().customerCount() > 0 } }.getOrDefault(false)
    }

    private var target: EntryMode? = null

    /** Welcome buttons: a new visitor verifies an e-mail first (then chooses); someone already verified goes straight where they tapped. */
    fun startDemo() = start(EntryMode.DEMO)
    fun startReal() = start(EntryMode.REAL)
    private fun start(t: EntryMode) {
        if (!gateRequired() || verified()) { if (t == EntryMode.DEMO) chooseDemo() else chooseReal(); return }
        target = t; _mode.value = EntryMode.VERIFY
    }
    /** The e-mail code was accepted: the customer now chooses Explore demo or Start my business. */
    fun emailVerified() { target = null; _mode.value = EntryMode.CHOOSE }
    fun backToWelcome() { target = null; _mode.value = EntryMode.WELCOME }

    fun chooseReal() { prefs.edit().putBoolean(K_REAL, true).putBoolean(K_DEMO, false).putBoolean(K_OUT, false).apply(); _mode.value = EntryMode.REAL }
    fun chooseDemo() { _error.value = false; prefs.edit().putBoolean(K_DEMO, true).putBoolean(K_OUT, false).apply(); _mode.value = EntryMode.DEMO }

    /** The owner signed out: leave the app and show the first (welcome) screen, now and on every later start until they sign in again. Nothing is deleted. */
    fun signedOut() {
        target = null
        prefs.edit().putBoolean(K_REAL, false).putBoolean(K_DEMO, false).putBoolean(K_OUT, true).apply()
        _mode.value = EntryMode.WELCOME
    }
    fun exitToWelcome() { prefs.edit().putBoolean(K_DEMO, false).apply(); _mode.value = EntryMode.WELCOME }

    /** Opens (and, the first time, fills) the demo shop. Safe to call repeatedly. */
    suspend fun prepareDemo() = lock.withLock {
        if (_demo.value != null) return
        _error.value = false
        try {
            val container = withContext(Dispatchers.IO) {
                var db = AppDatabase.build(context, AppDatabase.DEMO_NAME)
                val data = DemoDataset(db, clock)
                if (!data.isSeeded()) {
                    // never seeded, or an earlier seeding was interrupted: start from a clean file so the shop is always complete and consistent
                    db.close(); context.deleteDatabase(AppDatabase.DEMO_NAME)
                    db = AppDatabase.build(context, AppDatabase.DEMO_NAME)
                    DemoDataset(db, clock).seed()
                }
                demoContainer(db)
            }
            _demo.value = container
        } catch (e: Exception) {
            runCatching { context.deleteDatabase(AppDatabase.DEMO_NAME) }
            _error.value = true
        }
    }

    /** Throws away every change made in the demo and builds the original shop again. The real business is never touched. */
    suspend fun resetDemo() {
        val old = _demo.value
        _demo.value = null            // screens leave the demo first, then its database is closed
        delay(400)
        withContext(Dispatchers.IO) {
            runCatching { old?.scope?.cancel() }
            runCatching { old?.db?.close() }
            context.deleteDatabase(AppDatabase.DEMO_NAME)
        }
        prepareDemo()
    }

    private companion object { const val K_DEMO = "demo"; const val K_REAL = "real"; const val K_OUT = "signed_out" }
}

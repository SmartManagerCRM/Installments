package com.smartmanager.installments

import android.app.Application
import android.content.Context
import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.data.db.AppDatabase
import com.smartmanager.installments.data.backup.BackupHistory
import com.smartmanager.installments.data.backup.BackupManager
import com.smartmanager.installments.data.backup.BackupScheduler
import com.smartmanager.installments.data.backup.BackupSecretStore
import com.smartmanager.installments.data.backup.KeystoreBackupSecretStore
import com.smartmanager.installments.data.backup.LocalDestination
import com.smartmanager.installments.data.access.AccessFactory
import com.smartmanager.installments.data.repo.BackupService
import com.smartmanager.installments.data.repo.WriteGuard
import java.io.File
import com.smartmanager.installments.data.repo.CollectionRepository
import com.smartmanager.installments.data.repo.CustomerRepository
import com.smartmanager.installments.data.repo.DemoData
import com.smartmanager.installments.data.repo.KeystoreSecretStore
import com.smartmanager.installments.data.repo.LedgerRepository
import com.smartmanager.installments.data.repo.LicenseKeys
import com.smartmanager.installments.data.repo.LicenseManager
import com.smartmanager.installments.data.repo.ProductRepository
import com.smartmanager.installments.data.repo.ReportBuilder
import com.smartmanager.installments.pdf.PdfService
import com.smartmanager.installments.data.repo.SecretStore
import com.smartmanager.installments.data.repo.SettingsRepository
import com.smartmanager.installments.util.AppClock
import com.smartmanager.installments.util.SystemAppClock
import com.smartmanager.installments.util.TodayTicker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.smartmanager.installments.data.risk.RiskResult

/** Manual dependency container (no DI framework needed for an app this size). Tests build their own with fakes. */
class AppContainer(
    val context: Context,
    val db: AppDatabase,
    val clock: AppClock,
    secrets: SecretStore,
    private val keyRing: PublicKeyRing,
    /** True only for the demo shop's own container (separate database, no account / trial / license / backup / update machinery). */
    val demoMode: Boolean = false,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ticker = TodayTicker(clock)
    val license = LicenseManager(db, clock, secrets, keyRing, BuildConfig.VERSION_NAME)
    /** Null in the direct (offline license) edition; the Google Play subscription edition otherwise. See Edition.kt. */
    val edition: EditionRuntime? = if (demoMode) null else EditionFactory.create(context)
    /**
     * Optional accounts + server trial + payments (direct edition). Null unless a backend URL AND its public key are built in.
     * Created on FIRST USE, i.e. only when the real business is opened: the welcome screen and the demo never register this phone or start a trial.
     */
    private val accessLazy = lazy { if (demoMode || edition != null) null else AccessFactory.create(context, secrets, clock, license) }
    val access: com.smartmanager.installments.data.access.AccessRuntime? get() = accessLazy.value
    val accessStarted: Boolean get() = accessLazy.isInitialized()
    /** Free AI business assistant (only where the backend is configured: it runs on the backend's Cloudflare Workers AI). In the demo it answers from the DEMO shop only. */
    val assistant: com.smartmanager.installments.data.assistant.AssistantController? by lazy {
        val tools = com.smartmanager.installments.data.assistant.AssistantTools(db, clock)
        if (demoMode) {
            val api = com.smartmanager.installments.core.assistant.AssistantApi(BuildConfig.ACTIVATION_URL, productId = BuildConfig.ACTIVATION_PRODUCT_ID)
            if (api.configured) com.smartmanager.installments.data.assistant.AssistantController(context, api, tools, com.smartmanager.installments.data.assistant.DemoIdentity(context), "smi_assistant_demo") else null
        } else if (edition != null) {
            // Google Play edition: the assistant identifies the phone like the direct edition does (random installation id + device key), registered the first time it is used.
            edition.assistantIdentity()?.let { id ->
                val api = com.smartmanager.installments.core.assistant.AssistantApi(BuildConfig.RESTORE_URL)
                if (api.configured) com.smartmanager.installments.data.assistant.AssistantController(context, api, tools, id) else null
            }
        } else access?.let { a ->
            val api = com.smartmanager.installments.core.assistant.AssistantApi(BuildConfig.ACTIVATION_URL)
            if (api.configured) com.smartmanager.installments.data.assistant.AssistantController(context, api, tools, com.smartmanager.installments.data.assistant.AccessIdentity(a)) else null
        }
    }
    /** In-app updates for the directly distributed APK (never in the Google Play edition, which updates through Google Play). */
    val updates: com.smartmanager.installments.data.update.UpdateManager? =
        if (!demoMode && edition == null && BuildConfig.UPDATE_FEED_URL.isNotBlank())
            com.smartmanager.installments.data.update.UpdateManager(context, BuildConfig.VERSION_CODE.toLong(), BuildConfig.UPDATE_FEED_URL) else null
    private val writeGuard = when {
        demoMode -> WriteGuard { }                     // the demo shop is always fully editable; it grants nothing outside itself
        edition != null -> edition.writeGuard
        else -> WriteGuard { val a = access; if (a == null || !a.granted.value) license.writeGuard.check() }  // legacy license OR entitlement
    }
    val settings = SettingsRepository(db)
    val ledger = LedgerRepository(db, clock, writeGuard)
    val customers = CustomerRepository(db, clock, writeGuard)
    val products = ProductRepository(db, clock, writeGuard)
    val collection = CollectionRepository(db, clock, writeGuard)
    val backupSecrets: BackupSecretStore = KeystoreBackupSecretStore(context)
    // Lazy and never touched by the demo: the demo shop has no backups, so it can never write into (or restore over) the owner's real backups.
    val backup by lazy { BackupService(context, db, clock, BuildConfig.VERSION_NAME, BuildConfig.APPLICATION_ID, safetySecret = { backupSecrets.getOrCreate() }) }
    val backupManager by lazy {
        BackupManager(context, backup, backupSecrets, clock, BackupHistory(File(context.filesDir, if (demoMode) "backup-history-demo.json" else "backup-history.json")), LocalDestination.create(context))
    }
    val demo = DemoData(db, ledger, clock)
    /** First-launch e-mail verification (OTP). Null where no backend is built in (debug, tests, Play edition) and in the demo: then there is nothing to verify against. */
    val emailGate: com.smartmanager.installments.data.access.EmailGate? by lazy {
        if (demoMode || edition != null) null
        else AccessFactory.createApi(context)?.let { com.smartmanager.installments.data.access.EmailGate(it, secrets, { com.smartmanager.installments.util.AppLanguage.current() }) }
    }
    /** First-launch welcome / demo / real switch. Only the real container has one. */
    val session: com.smartmanager.installments.data.demo.DemoSession? =
        if (demoMode) null else com.smartmanager.installments.data.demo.DemoSession(context, db, clock, gateRequired = { emailGate != null }, verified = { emailGate?.isVerified() == true }) { demoDb ->
            AppContainer(context, demoDb, clock, com.smartmanager.installments.data.repo.InMemorySecretStore(), keyRing, demoMode = true)
        }
    /** Customer risk analysis (Low / Medium / High) from payment history. */
    val riskService = com.smartmanager.installments.data.risk.CustomerRiskService(db, clock)
    /**
     * Live risk classes of every customer. Re-computed when the schedule, payments or promises change (the dashboard-balance query and the
     * open-promises query re-emit on exactly those tables); only runs while a screen is showing it.
     */
    val risk: StateFlow<Map<String, RiskResult>> =
        combine(db.dashboard().outstanding(""), db.promises().observeOpen(), ticker.today) { _, _, _ -> Unit }
            .map { try { riskService.computeAll() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { emptyMap() } } // a closed / busy database must never crash the app
            .catch { emit(emptyMap()) } // any failure upstream too (e.g. the database is closed): show no classes, never crash
            .flowOn(Dispatchers.Default)
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyMap())
    val reports = ReportBuilder(context, db, settings, clock)
    val pdf = PdfService(context, db, settings, reports, clock)

    companion object {
        fun create(app: Context): AppContainer =
            AppContainer(app, AppDatabase.build(app), SystemAppClock(), KeystoreSecretStore(app), LicenseKeys.load(app))
    }
}

class App : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer.create(this)
        runCatching { BackupScheduler.start(this, container.db) }
    }
}

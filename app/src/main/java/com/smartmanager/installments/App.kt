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

/** Manual dependency container (no DI framework needed for an app this size). Tests build their own with fakes. */
class AppContainer(
    val context: Context,
    val db: AppDatabase,
    val clock: AppClock,
    secrets: SecretStore,
    keyRing: PublicKeyRing,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ticker = TodayTicker(clock)
    val license = LicenseManager(db, clock, secrets, keyRing, BuildConfig.VERSION_NAME)
    /** Null in the direct (offline license) edition; the Google Play subscription edition otherwise. See Edition.kt. */
    val edition: EditionRuntime? = EditionFactory.create(context)
    /** Optional accounts + server trial + payments (direct edition). Null unless a backend URL AND its public key are built in. */
    val access: com.smartmanager.installments.data.access.AccessRuntime? =
        if (edition == null) AccessFactory.create(context, secrets, clock, license) else null
    /** Free AI business assistant (only where the backend is configured: it runs on the backend's Cloudflare Workers AI). */
    val assistant: com.smartmanager.installments.data.assistant.AssistantController? = access?.let { a ->
        val api = com.smartmanager.installments.core.assistant.AssistantApi(BuildConfig.ACTIVATION_URL)
        if (api.configured) com.smartmanager.installments.data.assistant.AssistantController(
            context, api, com.smartmanager.installments.data.assistant.AssistantTools(db, clock), a,
        ) else null
    }
    /** In-app updates for the directly distributed APK (never in the Google Play edition, which updates through Google Play). */
    val updates: com.smartmanager.installments.data.update.UpdateManager? =
        if (edition == null && BuildConfig.UPDATE_FEED_URL.isNotBlank())
            com.smartmanager.installments.data.update.UpdateManager(context, BuildConfig.VERSION_CODE.toLong(), BuildConfig.UPDATE_FEED_URL) else null
    private val writeGuard = edition?.writeGuard
        ?: access?.let { a -> WriteGuard { if (!a.granted.value) license.writeGuard.check() } }  // legacy license OR entitlement
        ?: license.writeGuard
    val settings = SettingsRepository(db)
    val ledger = LedgerRepository(db, clock, writeGuard)
    val customers = CustomerRepository(db, clock, writeGuard)
    val products = ProductRepository(db, clock, writeGuard)
    val collection = CollectionRepository(db, clock, writeGuard)
    val backupSecrets: BackupSecretStore = KeystoreBackupSecretStore(context)
    val backup = BackupService(context, db, clock, BuildConfig.VERSION_NAME, BuildConfig.APPLICATION_ID, safetySecret = { backupSecrets.getOrCreate() })
    val backupManager = BackupManager(
        context, backup, backupSecrets, clock, BackupHistory(File(context.filesDir, "backup-history.json")), LocalDestination.create(context),
    )
    val demo = DemoData(db, ledger, clock)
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

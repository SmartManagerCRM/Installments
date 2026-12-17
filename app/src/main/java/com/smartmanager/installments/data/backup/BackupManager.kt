package com.smartmanager.installments.data.backup

import android.content.Context
import android.net.Uri
import com.smartmanager.installments.core.backup.BackupV2
import com.smartmanager.installments.data.repo.BackupService
import com.smartmanager.installments.util.AppClock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.format.DateTimeFormatter

enum class BackupTrigger { MANUAL, DAILY, CHANGE }

data class BackupOutcome(val destination: String, val name: String, val ok: Boolean, val verified: Boolean, val error: String = "")

/**
 * Orchestrates encrypted backups: snapshot -> encrypt -> write to each enabled destination -> read back and verify ->
 * record in history -> rotate (keep the newest [keep]). Backups are independent from licences/entitlements and never leave
 * the device except to places the owner chose. A failure in one destination never blocks the other.
 */
class BackupManager(
    private val context: Context,
    private val service: BackupService,
    private val secrets: BackupSecretStore,
    private val clock: AppClock,
    val history: BackupHistory,
    private val local: BackupDestination,
    private val folderFactory: (Uri) -> BackupDestination = { SafFolderDestination(context, it) },
    private val fileFactory: (Uri) -> BackupDestination = { SafFileDestination(context, it) },
    private val keep: Int = 7,
) {
    private val prefs = context.getSharedPreferences("smi_backup_cfg", Context.MODE_PRIVATE)
    private val mutex = Mutex()

    var autoLocalEnabled: Boolean
        get() = prefs.getBoolean("auto_local", true)
        set(v) { prefs.edit().putBoolean("auto_local", v).apply() }

    var folderUri: String?
        get() = prefs.getString("folder_uri", null)
        private set(v) { prefs.edit().putString("folder_uri", v).apply() }

    val folderEnabled: Boolean get() = folderUri != null

    /** A single cloud file (Drive/Dropbox/OneDrive "Save as" location) that always holds the newest backup. */
    var cloudFileUri: String?
        get() = prefs.getString("cloud_file_uri", null)
        private set(v) { prefs.edit().putString("cloud_file_uri", v).apply() }
    val cloudFileEnabled: Boolean get() = cloudFileUri != null
    fun setCloudFile(uri: Uri?) { cloudFileUri = uri?.toString() }

    /** Remember the folder the owner picked (the caller has already persisted the URI permission). Does not run a backup. */
    fun setFolder(uri: Uri?) { folderUri = uri?.toString() }

    fun recoveryKey(): String = secrets.getOrCreate()
    var recoveryKeyAcknowledged: Boolean
        get() = secrets.acknowledged
        set(v) { secrets.acknowledged = v }
    val needsKeyConfirmation: Boolean get() = !secrets.acknowledged

    private fun fileName(): String {
        val ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(clock.zone()).format(Instant.ofEpochMilli(clock.nowMillis()))
        return "$BACKUP_PREFIX$ts$BACKUP_EXT"
    }

    suspend fun backupNow(trigger: BackupTrigger): List<BackupOutcome> = mutex.withLock {
        val destinations = buildList {
            if (trigger == BackupTrigger.MANUAL || autoLocalEnabled) add("LOCAL" to local)
            folderUri?.let { u -> add("FOLDER" to folderFactory(Uri.parse(u))) }
            cloudFileUri?.let { u -> add("CLOUD_FILE" to fileFactory(Uri.parse(u))) }
        }
        if (destinations.isEmpty()) return emptyList()
        val name = fileName()
        val bytes = try {
            service.createEncryptedBackup(secrets.getOrCreate())
        } catch (e: Exception) {
            val msg = e.javaClass.simpleName
            return destinations.map { (d, _) ->
                history.add(BackupRecord(clock.nowMillis(), trigger.name, d, name, ok = false, error = "snapshot: $msg"))
                BackupOutcome(d, name, ok = false, verified = false, error = msg)
            }
        }
        destinations.map { (d, dest) ->
            val outcome = try {
                dest.write(name, bytes)
                val back = dest.read(name)
                val verified = back != null && back.size == bytes.size && BackupV2.inspect(back).formatVersion == 2 &&
                    BackupV2.sha256Hex(back) == BackupV2.sha256Hex(bytes)
                if (!verified) throw IllegalStateException("verification failed")
                rotate(dest)
                BackupOutcome(d, name, ok = true, verified = true)
            } catch (e: FolderUnavailable) {
                BackupOutcome(d, name, ok = false, verified = false, error = "FOLDER_UNAVAILABLE")
            } catch (e: Exception) {
                BackupOutcome(d, name, ok = false, verified = false, error = e.message ?: e.javaClass.simpleName)
            }
            history.add(BackupRecord(clock.nowMillis(), trigger.name, d, name, outcome.ok, outcome.verified, bytes.size.toLong(), outcome.error))
            outcome
        }
    }

    private suspend fun rotate(dest: BackupDestination) {
        val files = dest.list().filter { it.name.startsWith(BACKUP_PREFIX) }.sortedByDescending { it.name } // names sort by timestamp
        files.drop(keep).forEach { runCatching { dest.delete(it.name) } }
    }

    /** Backups available in the automatic local location (newest first). */
    suspend fun listLocal(): List<StoredBackup> = runCatching { local.list() }.getOrDefault(emptyList()).sortedByDescending { it.name }
    suspend fun listFolder(): List<StoredBackup> =
        folderUri?.let { runCatching { folderFactory(Uri.parse(it)).list() }.getOrDefault(emptyList()) }.orEmpty().sortedByDescending { it.name }

    suspend fun readCloudFile(): ByteArray? = cloudFileUri?.let { fileFactory(Uri.parse(it)).read("") }

    /** Writes a fresh encrypted backup to a private cache file and returns it, ready to hand to the system "Share" sheet (any cloud app, e-mail, USB…). */
    suspend fun createShareFile(passphrase: String? = null): java.io.File {
        // With a passphrase the file opens with that passphrase (the owner chose it); otherwise with the phone's recovery key. Always encrypted.
        val bytes = service.createEncryptedBackup(passphrase ?: secrets.getOrCreate())
        val dir = java.io.File(context.cacheDir, "shared").apply { mkdirs() }
        dir.listFiles()?.filter { it.name.endsWith(BACKUP_EXT) }?.forEach { it.delete() }
        return java.io.File(dir, fileName()).also { it.writeBytes(bytes) }
    }

    suspend fun readLocal(name: String): ByteArray? = local.read(name)
    suspend fun readFolder(name: String): ByteArray? = folderUri?.let { folderFactory(Uri.parse(it)).read(name) }
}

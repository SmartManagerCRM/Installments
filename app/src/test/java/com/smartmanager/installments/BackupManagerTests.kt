package com.smartmanager.installments

import com.smartmanager.installments.core.backup.BackupError
import com.smartmanager.installments.core.backup.BackupException
import com.smartmanager.installments.core.backup.BackupV2
import com.smartmanager.installments.core.backup.RecoveryKey
import com.smartmanager.installments.data.backup.BackupDestination
import com.smartmanager.installments.data.backup.BackupHistory
import com.smartmanager.installments.data.backup.BackupManager
import com.smartmanager.installments.data.backup.BackupSecretStore
import com.smartmanager.installments.data.backup.BackupTrigger
import com.smartmanager.installments.data.backup.DirectoryDestination
import com.smartmanager.installments.data.backup.FolderUnavailable
import com.smartmanager.installments.data.backup.StoredBackup
import com.smartmanager.installments.data.repo.BackupService
import com.smartmanager.installments.data.repo.RestoreRejected
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupManagerTests {
    private class MemSecrets : BackupSecretStore {
        private var key: String? = null
        override var acknowledged = false
        override fun get() = key
        override fun getOrCreate() = key ?: RecoveryKey.generate().also { key = it }
    }

    private class FailingDestination : BackupDestination {
        override val label = "failing"
        override suspend fun write(name: String, bytes: ByteArray) { throw FolderUnavailable() }
        override suspend fun read(name: String): ByteArray? = null
        override suspend fun list(): List<StoredBackup> = emptyList()
        override suspend fun delete(name: String) {}
    }

    /** Stands in for a Drive/Dropbox "Save as" file: one document that is overwritten by every backup. */
    private class SingleFileDestination : BackupDestination {
        var content: ByteArray? = null
        override val label = "cloud file"
        override suspend fun write(name: String, bytes: ByteArray) { content = bytes }
        override suspend fun read(name: String) = content
        override suspend fun list() = content?.let { listOf(StoredBackup("smartmanager-backup-cloud.smib", it.size.toLong(), 0L)) }.orEmpty()
        override suspend fun delete(name: String) {}
    }

    private class Fx {
        val env = Env()
        val secrets = MemSecrets()
        val dir = File(env.context.cacheDir, "bk-${System.nanoTime()}")
        val svc = BackupService(env.context, env.db, env.clock, "1.0.0", "test.product", safetySecret = { secrets.getOrCreate() })
        val history = BackupHistory(File(dir, "history.json"))
        val folder = DirectoryDestination(File(dir, "folder"))
        fun manager(withFolder: Boolean = true, folderDest: BackupDestination = folder): BackupManager {
            val m = BackupManager(env.context, svc, secrets, env.clock, history, DirectoryDestination(File(dir, "local")), { folderDest }, keep = 3)
            m.setFolder(if (withFolder) android.net.Uri.parse("content://tree/x") else null)
            return m
        }
    }

    @Test fun backupWritesVerifiedEncryptedFilesToBothDestinationsAndRecordsHistory() = runBlocking {
        val fx = Fx(); fx.env.newCustomer("عميل Élodie")
        val m = fx.manager()
        val out = m.backupNow(BackupTrigger.MANUAL)
        assertEquals(listOf("LOCAL", "FOLDER"), out.map { it.destination })
        assertTrue(out.all { it.ok && it.verified })
        val local = m.listLocal(); assertEquals(1, local.size)
        val bytes = m.readLocal(local[0].name)!!
        assertTrue(BackupV2.isV2(bytes))
        assertFalse(bytes.toString(Charsets.ISO_8859_1).contains("Élodie"))
        assertEquals(2, fx.history.all().size); assertNotNull(fx.history.lastSuccess())
    }

    @Test fun cloudFileIsOverwrittenWithTheNewestBackupAndCanBeRestored() = runBlocking {
        val fx = Fx(); fx.env.newCustomer("Cloud customer")
        val cloud = SingleFileDestination()
        val m = BackupManager(fx.env.context, fx.svc, fx.secrets, fx.env.clock, fx.history, DirectoryDestination(File(fx.dir, "local2")), { fx.folder }, { cloud }, keep = 3)
        m.autoLocalEnabled = false
        m.setCloudFile(android.net.Uri.parse("content://cloud/file"))
        val out = m.backupNow(BackupTrigger.DAILY)
        assertEquals(listOf("CLOUD_FILE"), out.map { it.destination }); assertTrue(out.single().ok && out.single().verified)
        val first = cloud.content!!
        fx.env.newCustomer("Second", "29999999"); fx.env.clock.now += 1_000
        m.backupNow(BackupTrigger.MANUAL)
        assertFalse(first.contentEquals(cloud.content!!)) // newest backup replaced it
        assertTrue(BackupV2.isV2(m.readCloudFile()!!))
        fx.svc.restore(m.readCloudFile()!!, fx.secrets.getOrCreate().toCharArray())
        assertEquals(2, fx.env.db.bulk().customers().size)
        m.setCloudFile(null)
        assertFalse(m.cloudFileEnabled)
    }

    @Test fun rotationKeepsOnlyTheNewest() = runBlocking {
        val fx = Fx(); val m = fx.manager(withFolder = false)
        repeat(6) { fx.env.clock.now += 1_000; m.backupNow(BackupTrigger.DAILY) }
        val names = m.listLocal().map { it.name }
        assertEquals(3, names.size)
        assertEquals(names.sortedDescending(), names)
        assertTrue(names.first() > names.last())
    }

    @Test fun folderFailureDoesNotBlockLocalAndIsReported() = runBlocking {
        val fx = Fx(); val m = fx.manager(folderDest = FailingDestination())
        val out = m.backupNow(BackupTrigger.MANUAL)
        assertTrue(out.first { it.destination == "LOCAL" }.ok)
        val f = out.first { it.destination == "FOLDER" }
        assertFalse(f.ok); assertEquals("FOLDER_UNAVAILABLE", f.error)
        assertFalse(fx.history.all().first { it.destination == "FOLDER" }.ok)
    }

    @Test fun autoLocalCanBeDisabledButManualStillWrites() = runBlocking {
        val fx = Fx(); val m = fx.manager(withFolder = false)
        m.autoLocalEnabled = false
        assertTrue(m.backupNow(BackupTrigger.DAILY).isEmpty())
        assertEquals(1, m.backupNow(BackupTrigger.MANUAL).size)
    }

    @Test fun restoreRoundTripWithRecoveryKeyOnlyAndSafetyCopyIsEncrypted() = runBlocking {
        val fx = Fx(); fx.env.newCustomer("Keep me", "20111222")
        val m = fx.manager(withFolder = false)
        m.backupNow(BackupTrigger.MANUAL)
        val file = m.readLocal(m.listLocal().first().name)!!
        fx.env.newCustomer("Added later", "29999999")
        assertEquals(2, fx.env.db.bulk().customers().size)
        // "new phone": only the written-down key is known
        val key = fx.secrets.getOrCreate()
        assertEquals(RestoreRejected.Reason.WRONG_PASSPHRASE, runCatching { fx.svc.restore(file, RecoveryKey.generate().toCharArray()) }.exceptionOrNull().let { (it as RestoreRejected).reason })
        assertEquals(2, fx.env.db.bulk().customers().size) // failed restore changed nothing
        fx.svc.restore(file, key.lowercase().replace("-", " ").toCharArray())
        assertEquals(listOf("Keep me"), fx.env.db.bulk().customers().map { it.fullName })
        val safety = File(fx.env.context.filesDir, "safety-backups").listFiles()!!.single()
        assertTrue(safety.name.endsWith(".smib"))
        assertTrue(BackupV2.isV2(safety.readBytes()))
        assertFalse(safety.readBytes().toString(Charsets.ISO_8859_1).contains("Added later"))
    }

    @Test fun legacyV1BackupsStillRestore() = runBlocking {
        val fx = Fx(); fx.env.newCustomer("Legacy")
        val v1 = fx.svc.createBackup(null)
        fx.env.newCustomer("Other", "29999999")
        fx.svc.restore(v1, null)
        assertEquals(listOf("Legacy"), fx.env.db.bulk().customers().map { it.fullName })
    }

    @Test fun tamperedV2IsRejectedBeforeAnythingChanges() = runBlocking {
        val fx = Fx(); fx.env.newCustomer("Safe")
        val file = fx.svc.createEncryptedBackup(fx.secrets.getOrCreate())
        val bad = file.copyOf().also { it[it.size - 2] = (it[it.size - 2].toInt() xor 1).toByte() }
        val r = runCatching { fx.svc.restore(bad, fx.secrets.getOrCreate().toCharArray()) }.exceptionOrNull() as RestoreRejected
        assertEquals(RestoreRejected.Reason.INTEGRITY_FAILED, r.reason)
        assertEquals(listOf("Safe"), fx.env.db.bulk().customers().map { it.fullName })
    }
}

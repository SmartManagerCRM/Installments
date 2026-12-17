package com.smartmanager.installments.ui.settings

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.smartmanager.installments.R
import com.smartmanager.installments.data.backup.BackupRecord
import com.smartmanager.installments.data.backup.BackupTrigger
import com.smartmanager.installments.data.backup.StoredBackup
import com.smartmanager.installments.data.repo.RestorePreview
import com.smartmanager.installments.data.repo.RestoreRejected
import com.smartmanager.installments.ui.components.ContentColumn
import com.smartmanager.installments.ui.components.ErrorBanner
import com.smartmanager.installments.ui.components.Field
import com.smartmanager.installments.ui.components.InfoBanner
import com.smartmanager.installments.ui.components.LocalContainer
import com.smartmanager.installments.ui.components.LocalFmt
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.components.SectionTitle
import com.smartmanager.installments.ui.components.SettingsCard
import com.smartmanager.installments.ui.theme.Brand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** Backup & Restore: status, automatic local backup, owner-chosen folder (cloud via system picker), manual export, restore, history. */
@Composable
fun BackupSection() {
    val c = LocalContainer.current
    val m = c.backupManager
    val ctx = LocalContext.current
    val fmt = LocalFmt.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var pendingBytes by remember { mutableStateOf<ByteArray?>(null) }
    var preview by remember { mutableStateOf<RestorePreview?>(null) }
    var restoreKey by remember { mutableStateOf("") }
    var needsKey by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }
    var localFiles by remember { mutableStateOf<List<StoredBackup>>(emptyList()) }
    var folderFiles by remember { mutableStateOf<List<StoredBackup>>(emptyList()) }
    var history by remember { mutableStateOf<List<BackupRecord>>(emptyList()) }
    var autoLocal by remember { mutableStateOf(m.autoLocalEnabled) }
    var showCloudHelp by remember { mutableStateOf(false) }
    val okBackup = stringResource(R.string.backup_ok)
    val failBackup = stringResource(R.string.backup_failed)
    val folderGone = stringResource(R.string.backup_folder_unavailable)
    val okRestore = stringResource(R.string.restore_ok)

    LaunchedEffect(tick) {
        history = m.history.all()
        localFiles = m.listLocal(); folderFiles = m.listFolder()
    }

    fun reason(e: Throwable): String = ctx.getString(when ((e as? RestoreRejected)?.reason) {
        RestoreRejected.Reason.NOT_A_BACKUP -> R.string.rst_not_backup
        RestoreRejected.Reason.CORRUPT -> R.string.rst_corrupt
        RestoreRejected.Reason.INTEGRITY_FAILED -> R.string.rst_integrity
        RestoreRejected.Reason.UNSUPPORTED_VERSION -> R.string.rst_version
        RestoreRejected.Reason.NEWER_SCHEMA -> R.string.rst_newer
        RestoreRejected.Reason.PASSPHRASE_REQUIRED -> R.string.rst_pass_required
        RestoreRejected.Reason.WRONG_PASSPHRASE -> R.string.rst_wrong_pass
        RestoreRejected.Reason.INCONSISTENT_DATA -> R.string.rst_inconsistent
        null -> R.string.rst_failed
    })

    fun offerRestore(bytes: ByteArray) {
        runCatching {
            pendingBytes = bytes
            preview = c.backup.inspect(bytes)
            needsKey = preview!!.header.encrypted
            restoreKey = ""
        }.onFailure { message = false to reason(it); pendingBytes = null; preview = null }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) scope.launch {
            busy = true
            val r = runCatching {
                val bytes = c.backup.createEncryptedBackup(m.recoveryKey())
                withContext(Dispatchers.IO) { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) } }
            }
            busy = false
            message = if (r.isSuccess) true to okBackup else false to failBackup
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            runCatching { withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() } } }
                .onSuccess { offerRestore(it) }.onFailure { message = false to reason(it) }
            busy = false
        }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            // Persist the grant so scheduled backups can write without the user; no password/token is ever stored.
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            m.setFolder(uri)
            busy = true
            val r = m.backupNow(BackupTrigger.MANUAL).firstOrNull { it.destination == "FOLDER" }
            busy = false
            message = if (r?.ok == true) true to okBackup else false to (if (r?.error == "FOLDER_UNAVAILABLE") folderGone else failBackup)
            if (r?.ok != true) m.setFolder(null)
            tick++
        }
    }

    val pickCloudFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) scope.launch {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            m.setCloudFile(uri)
            busy = true
            val r = m.backupNow(BackupTrigger.MANUAL).firstOrNull { it.destination == "CLOUD_FILE" }
            busy = false
            message = if (r?.ok == true) true to okBackup else false to (if (r?.error == "FOLDER_UNAVAILABLE") folderGone else failBackup)
            if (r?.ok != true) m.setCloudFile(null)
            tick++
        }
    }

    val last = history.firstOrNull { it.ok && it.verified }
    val lastFail = history.firstOrNull { !it.ok }

    ContentColumn {
        InfoBanner(stringResource(R.string.backup_explain), Brand.Navy, Brand.BlueSoft)
        message?.let { (ok, text) -> if (ok) InfoBanner("✓ $text", Brand.Green, Brand.GreenSoft) else ErrorBanner(text) }

        SettingsCard(stringResource(R.string.backup_status)) {
        if (last != null) InfoBanner(stringResource(R.string.backup_last_ok, fmt.dateTime(last.atMs)), Brand.Green, Brand.GreenSoft)
        else InfoBanner(stringResource(R.string.backup_never), Brand.Orange, Brand.OrangeSoft)
        if (lastFail != null && (last == null || lastFail.atMs > last.atMs)) ErrorBanner(stringResource(R.string.backup_last_failed, fmt.dateTime(lastFail.atMs), lastFail.error))
        PrimaryButton(stringResource(R.string.backup_now), {
            scope.launch {
                busy = true
                val r = m.backupNow(BackupTrigger.MANUAL)
                busy = false
                message = if (r.isNotEmpty() && r.all { it.ok }) true to okBackup
                else false to (failBackup + (r.firstOrNull { !it.ok }?.let { " (" + it.destination + ": " + it.error.take(80) + ")" } ?: ""))
                if (m.needsKeyConfirmation && r.any { it.ok }) showKey = true // backup is made first; then remind the owner to save the key
                tick++
            }
        }, enabled = !busy, orange = true)
        }

        SettingsCard(stringResource(R.string.backup_recovery_key)) {
        InfoBanner(stringResource(R.string.backup_key_explain), Brand.Orange, Brand.OrangeSoft)
        SecondaryButton(stringResource(R.string.backup_show_key), { showKey = true })
        }

        SettingsCard(stringResource(R.string.backup_auto_local)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(checked = autoLocal, onCheckedChange = { autoLocal = it; m.autoLocalEnabled = it })
            Text(stringResource(R.string.backup_auto_local_desc))
        }
        Text(stringResource(R.string.backup_local_count, localFiles.size), color = Brand.Navy)
        }

        SettingsCard(stringResource(R.string.backup_cloud_folder)) {
        InfoBanner(stringResource(R.string.backup_cloud_explain), Brand.Navy, Brand.BlueSoft)
        Text(if (m.cloudFileEnabled) stringResource(R.string.backup_cloud_on) else stringResource(R.string.backup_cloud_off))
        PrimaryButton(stringResource(R.string.backup_choose_cloud_file), { showCloudHelp = true }, enabled = !busy)
        if (m.cloudFileEnabled) TextButton(onClick = { m.setCloudFile(null); tick++ }) { Text(stringResource(R.string.backup_folder_disconnect), color = Brand.Red) }
        SecondaryButton(stringResource(R.string.backup_send_copy), {
            scope.launch {
                busy = true
                runCatching { m.createShareFile() }.onSuccess { c.pdf.share(ctx, it, "application/octet-stream") }.onFailure { message = false to failBackup }
                busy = false
            }
        }, enabled = !busy)
        }

        SettingsCard(stringResource(R.string.backup_folder_title)) {
        InfoBanner(stringResource(R.string.backup_folder_explain), Brand.Navy, Brand.BlueSoft)
        Text(if (m.folderEnabled) stringResource(R.string.backup_folder_on, folderFiles.size) else stringResource(R.string.backup_folder_off))
        SecondaryButton(stringResource(R.string.backup_choose_folder), { pickFolder.launch(null) }, enabled = !busy)
        if (m.folderEnabled) TextButton(onClick = { m.setFolder(null); tick++ }) { Text(stringResource(R.string.backup_folder_disconnect), color = Brand.Red) }
        }

        SettingsCard(stringResource(R.string.backup_export_copy)) {
        SecondaryButton(stringResource(R.string.create_backup), { export.launch("smartmanager-backup-${LocalDate.now()}.smib") }, enabled = !busy)
        }

        SettingsCard(stringResource(R.string.restore_backup)) {
        (localFiles.take(5).map { it to true } + folderFiles.take(5).map { it to false }).forEach { (f, isLocal) ->
            SecondaryButton("${if (isLocal) "📱" else "☁"} ${f.name}", {
                scope.launch {
                    busy = true
                    val bytes = if (isLocal) m.readLocal(f.name) else runCatching { m.readFolder(f.name) }.getOrNull()
                    busy = false
                    if (bytes == null) message = false to ctx.getString(R.string.rst_failed) else offerRestore(bytes)
                }
            }, enabled = !busy)
        }
        if (m.cloudFileEnabled) SecondaryButton("☁ " + stringResource(R.string.backup_cloud_file_restore), {
            scope.launch {
                busy = true
                val bytes = runCatching { m.readCloudFile() }.getOrNull()
                busy = false
                if (bytes == null) message = false to ctx.getString(R.string.rst_failed) else offerRestore(bytes)
            }
        }, enabled = !busy)
        PrimaryButton(stringResource(R.string.choose_backup_file), { open.launch(arrayOf("*/*")) }, enabled = !busy)
        }

        SettingsCard(stringResource(R.string.backup_history)) {
        if (history.isEmpty()) Text(stringResource(R.string.backup_history_empty))
        history.take(15).forEach { r ->
            Text(
                "${if (r.ok && r.verified) "✓" else "✗"} ${fmt.dateTime(r.atMs)} · ${r.trigger} · ${r.destination}" + if (r.ok) " · ${r.sizeBytes / 1024} KB" else " · ${r.error}",
                color = if (r.ok) Brand.Navy else Brand.Red,
            )
        }
        }
    }

    if (showCloudHelp) AlertDialog(
        onDismissRequest = { showCloudHelp = false },
        title = { Text(stringResource(R.string.backup_choose_cloud_file)) },
        text = { Text(stringResource(R.string.backup_cloud_steps)) },
        confirmButton = { TextButton(onClick = { showCloudHelp = false; pickCloudFile.launch("smartmanager-backup-cloud.smib") }) { Text(stringResource(R.string.backup_cloud_open_picker)) } },
        dismissButton = { TextButton(onClick = { showCloudHelp = false }) { Text(stringResource(R.string.cancel)) } },
    )

    if (showKey) {
        val key = remember { m.recoveryKey() }
        AlertDialog(
            onDismissRequest = { showKey = false },
            title = { Text(stringResource(R.string.backup_recovery_key)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(key, color = Brand.Navy)
                    Text(stringResource(R.string.backup_key_warning), color = Brand.Red)
                }
            },
            confirmButton = {
                TextButton(onClick = { m.recoveryKeyAcknowledged = true; showKey = false; message = null }) { Text(stringResource(R.string.backup_key_saved)) }
            },
            dismissButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(key)) }) { Text(stringResource(R.string.backup_key_copy)) } },
        )
    }

    val p = preview
    val bytes = pendingBytes
    if (p != null && bytes != null) AlertDialog(
        onDismissRequest = { preview = null; pendingBytes = null },
        title = { Text(stringResource(R.string.restore_backup)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.restore_preview, fmt.dateTime(p.header.createdAtEpochMs), p.header.tableCounts["customers"] ?: 0, p.header.tableCounts["contracts"] ?: 0, p.header.tableCounts["payments"] ?: 0))
                Text(stringResource(R.string.restore_warning), color = Brand.Red)
                Text(stringResource(R.string.restore_safety_note))
                if (needsKey) {
                    Field(restoreKey, { restoreKey = it }, stringResource(R.string.backup_enter_key))
                    TextButton(onClick = { restoreKey = m.recoveryKey() }) { Text(stringResource(R.string.backup_use_phone_key)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                preview = null
                scope.launch {
                    busy = true
                    val r = runCatching { c.backup.restore(bytes, restoreKey.takeIf { needsKey }?.toCharArray()) }
                    busy = false; pendingBytes = null
                    message = r.fold({ true to okRestore }, { false to reason(it) })
                    if (r.isSuccess) c.license.refresh()
                    tick++
                }
            }) { Text(stringResource(R.string.replace_my_data), color = Brand.Red) }
        },
        dismissButton = { TextButton(onClick = { preview = null; pendingBytes = null }) { Text(stringResource(R.string.cancel)) } },
    )
}

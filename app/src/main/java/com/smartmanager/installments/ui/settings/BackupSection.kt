package com.smartmanager.installments.ui.settings

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Modifier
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
import com.smartmanager.installments.ui.components.KeyValueRow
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

    var encrypt by remember { mutableStateOf(true) }
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    val passOk = !encrypt || (pass.length >= 8 && pass == pass2)

    ContentColumn {
        // Same simple structure as the SmartManager Loyalty app: status, reminder, Automatic & cloud backup, Create backup, Restore.
        if (last != null) InfoBanner("✓ " + stringResource(R.string.backup_last_ok, fmt.dateTime(last.atMs)), Brand.Green, Brand.GreenSoft)
        else InfoBanner(stringResource(R.string.backup_never), Brand.Orange, Brand.OrangeSoft)
        if (lastFail != null && (last == null || lastFail.atMs > last.atMs)) ErrorBanner(stringResource(R.string.backup_last_failed, fmt.dateTime(lastFail.atMs), lastFail.error))
        InfoBanner(stringResource(R.string.bk2_responsibility), Brand.Navy, Brand.BlueSoft)
        message?.let { (ok, text) -> if (ok) InfoBanner("✓ $text", Brand.Green, Brand.GreenSoft) else ErrorBanner(text) }

        SettingsCard(stringResource(R.string.bk2_auto_title)) {
            Text(stringResource(R.string.bk2_auto_text), style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = Brand.Muted)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = autoLocal, onCheckedChange = { autoLocal = it; m.autoLocalEnabled = it })
                Text(stringResource(R.string.bk2_auto_toggle))
            }
            KeyValueRow(stringResource(R.string.bk2_last_ok), last?.let { fmt.dateTime(it.atMs) } ?: stringResource(R.string.bk2_none))
            val backUpNow = {
                scope.launch {
                    busy = true
                    val r = m.backupNow(BackupTrigger.MANUAL)
                    busy = false
                    message = if (r.isNotEmpty() && r.all { it.ok }) true to okBackup
                    else false to (failBackup + (r.firstOrNull { !it.ok }?.let { " (" + it.destination + ": " + it.error.take(80) + ")" } ?: ""))
                    if (m.needsKeyConfirmation && r.any { it.ok }) showKey = true // backup is made first; then remind the owner to save the key
                    tick++
                }
                Unit
            }
            if (m.cloudFileEnabled) {
                Text("☁ " + stringResource(R.string.bk2_cloud_connected), color = Brand.Green)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SecondaryButton(stringResource(R.string.backup_now), backUpNow, Modifier.weight(1f), enabled = !busy)
                    SecondaryButton(stringResource(R.string.backup_folder_disconnect), { m.setCloudFile(null); tick++ }, Modifier.weight(1f))
                }
            } else {
                PrimaryButton(stringResource(R.string.bk2_cloud_connect), { showCloudHelp = true }, enabled = !busy)
                Text(stringResource(R.string.bk2_cloud_hint), style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = Brand.Muted)
                SecondaryButton(stringResource(R.string.backup_now), backUpNow, enabled = !busy)
            }
            SecondaryButton(stringResource(R.string.backup_send_copy), {
                scope.launch {
                    busy = true
                    runCatching { m.createShareFile() }.onSuccess { c.pdf.share(ctx, it, "application/octet-stream") }.onFailure { message = false to failBackup }
                    busy = false
                }
            }, enabled = !busy)
            SecondaryButton(stringResource(R.string.backup_show_key), { showKey = true })
            Collapsible(stringResource(R.string.backup_history)) {
                if (history.isEmpty()) Text(stringResource(R.string.backup_history_empty), color = Brand.Muted)
                history.take(15).forEach { r ->
                    Text(
                        "${if (r.ok && r.verified) "✓" else "✗"} ${fmt.dateTime(r.atMs)} · ${r.trigger} · ${r.destination}" + if (r.ok) " · ${r.sizeBytes / 1024} KB" else " · ${r.error}",
                        color = if (r.ok) Brand.Navy else Brand.Red, style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Collapsible(stringResource(R.string.bk2_folder_adv)) {
                Text(stringResource(R.string.backup_folder_explain), style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = Brand.Muted)
                Text(if (m.folderEnabled) stringResource(R.string.backup_folder_on, folderFiles.size) else stringResource(R.string.backup_folder_off))
                SecondaryButton(stringResource(R.string.backup_choose_folder), { pickFolder.launch(null) }, enabled = !busy)
                if (m.folderEnabled) TextButton(onClick = { m.setFolder(null); tick++ }) { Text(stringResource(R.string.backup_folder_disconnect), color = Brand.Red) }
            }
        }

        SettingsCard(stringResource(R.string.bk2_create)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(encrypt, { encrypt = it })
                Text("🔒 " + stringResource(R.string.bk2_protect), Modifier.weight(1f))
            }
            if (encrypt) {
                Field(pass, { pass = it }, stringResource(R.string.bk2_pass), password = true, error = if (pass.isNotEmpty() && pass.length < 8) stringResource(R.string.bk2_pass_short) else null)
                Field(pass2, { pass2 = it }, stringResource(R.string.bk2_pass2), password = true, error = if (pass2.isNotEmpty() && pass != pass2) stringResource(R.string.bk2_pass_mismatch) else null)
                InfoBanner(stringResource(R.string.bk2_pass_warn), Brand.Orange, Brand.OrangeSoft)
            } else InfoBanner(stringResource(R.string.bk2_key_note), Brand.Navy, Brand.BlueSoft)
            PrimaryButton("⇪ " + stringResource(R.string.bk2_create_btn), {
                scope.launch {
                    busy = true
                    val r = runCatching { m.createShareFile(if (encrypt) pass else null) }
                    busy = false
                    r.onSuccess { c.pdf.share(ctx, it, "application/octet-stream"); message = true to okBackup; pass = ""; pass2 = "" }.onFailure { message = false to failBackup }
                }
            }, enabled = passOk && !busy)
            Text(stringResource(R.string.bk2_share_hint), style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = Brand.Muted)
        }

        SettingsCard(stringResource(R.string.restore_backup)) {
            Text(stringResource(R.string.bk2_restore_intro), style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = Brand.Muted)
            PrimaryButton(stringResource(R.string.choose_backup_file), { open.launch(arrayOf("*/*")) }, enabled = !busy)
            if (m.cloudFileEnabled) SecondaryButton("☁ " + stringResource(R.string.backup_cloud_file_restore), {
                scope.launch {
                    busy = true
                    val bytes = runCatching { m.readCloudFile() }.getOrNull()
                    busy = false
                    if (bytes == null) message = false to ctx.getString(R.string.rst_failed) else offerRestore(bytes)
                }
            }, enabled = !busy)
            Collapsible(stringResource(R.string.bk2_phone_backups)) {
                if (localFiles.isEmpty() && folderFiles.isEmpty()) Text(stringResource(R.string.backup_history_empty), color = Brand.Muted)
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
            }
        }

        InfoBanner(stringResource(R.string.bk2_license_note), Brand.Navy, Brand.BlueSoft)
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


/** "▸ Title" row that expands its content on tap (keeps the page short; history and advanced options stay one tap away). */
@Composable
private fun Collapsible(title: String, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Text(
        (if (open) "▾ " else "▸ ") + title, style = androidx.compose.material3.MaterialTheme.typography.bodyMedium, color = Brand.Navy,
        modifier = androidx.compose.ui.Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 6.dp),
    )
    if (open) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

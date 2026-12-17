package com.smartmanager.installments.ui.update

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.installments.BuildConfig
import com.smartmanager.installments.R
import com.smartmanager.installments.data.update.UpdateManager
import com.smartmanager.installments.data.update.UpdateProblem
import com.smartmanager.installments.ui.components.ContentColumn
import com.smartmanager.installments.ui.components.ErrorBanner
import com.smartmanager.installments.ui.components.InfoBanner
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.components.SettingsCard
import com.smartmanager.installments.ui.theme.Brand

@Composable
private fun problemText(p: UpdateProblem) = stringResource(when (p) {
    UpdateProblem.NETWORK -> R.string.upd_err_network
    UpdateProblem.CORRUPT -> R.string.upd_err_corrupt
    UpdateProblem.PERMISSION_NEEDED -> R.string.upd_err_permission
    UpdateProblem.INSTALL_FAILED -> R.string.upd_err_install
})

/** Slim banner above the main screens when a newer version is ready. */
@Composable
fun UpdateBanner(m: UpdateManager) {
    val s by m.state.collectAsStateWithLifecycle()
    val info = s.available ?: return
    Column(Modifier.fillMaxWidth().background(Brand.BlueSoft).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.upd_available, info.versionName.ifBlank { info.versionCode.toString() }), color = Brand.Navy, style = MaterialTheme.typography.titleSmall)
        if (info.notes.isNotBlank()) Text(info.notes, color = Brand.Muted, style = MaterialTheme.typography.bodySmall)
        s.problem?.let { Text(problemText(it), color = Brand.Red, style = MaterialTheme.typography.bodySmall) }
        if (s.downloading) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Text(stringResource(R.string.upd_downloading, s.percent), color = Brand.Navy)
        } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = m::update) { Text(stringResource(R.string.upd_update_now), color = Brand.Blue, style = MaterialTheme.typography.titleSmall) }
            TextButton(onClick = m::later) { Text(stringResource(R.string.upd_later), color = Brand.Muted) }
        }
    }
}

/** Settings → App updates: current version, manual check, install. */
@Composable
fun UpdateSection(m: UpdateManager) {
    val s by m.state.collectAsStateWithLifecycle()
    ContentColumn {
        InfoBanner(stringResource(R.string.upd_explain), Brand.Navy, Brand.BlueSoft)
        SettingsCard(stringResource(R.string.upd_title), subtitle = stringResource(R.string.version_x, BuildConfig.VERSION_NAME)) {
        s.problem?.let { ErrorBanner(problemText(it)) }
        if (s.upToDate) InfoBanner("✓ " + stringResource(R.string.upd_up_to_date), Brand.Green, Brand.GreenSoft)
        val info = s.available
        if (info != null) {
            InfoBanner(stringResource(R.string.upd_available, info.versionName.ifBlank { info.versionCode.toString() }) + if (info.notes.isNotBlank()) "\n" + info.notes else "", Brand.Navy, Brand.BlueSoft)
            if (s.downloading) Text(stringResource(R.string.upd_downloading, s.percent))
            PrimaryButton(stringResource(R.string.upd_update_now), m::update, enabled = !s.downloading, orange = true)
        }
        SecondaryButton(stringResource(R.string.upd_check), { m.check(manual = true) }, enabled = !s.checking && !s.downloading)
        }
    }
}

/** Pop-up that appears by itself a few seconds after the app is opened when a newer version is available. */
@Composable
fun UpdateDialog(m: UpdateManager) {
    val s by m.state.collectAsStateWithLifecycle()
    val info = s.available
    if (!s.popup || info == null) return
    androidx.compose.material3.AlertDialog(
        onDismissRequest = m::hidePopup,
        title = { Text(stringResource(R.string.upd_available, info.versionName.ifBlank { info.versionCode.toString() })) },
        text = { Text(if (info.notes.isNotBlank()) info.notes else stringResource(R.string.upd_explain)) },
        confirmButton = { TextButton(onClick = m::update) { Text(stringResource(R.string.upd_update_now), color = Brand.Blue) } },
        dismissButton = { TextButton(onClick = m::later) { Text(stringResource(R.string.upd_later)) } },
    )
}

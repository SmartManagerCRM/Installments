package com.smartmanager.installments.play

import android.content.Context
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.billing.SecureStore
import com.smartmanager.installments.BuildConfig
import com.smartmanager.installments.R
import com.smartmanager.installments.core.access.LinkedLicense
import com.smartmanager.installments.data.access.AccessFactory
import com.smartmanager.installments.data.access.AccessMessage
import com.smartmanager.installments.data.access.AccessRuntime
import com.smartmanager.installments.data.access.AccessUi
import com.smartmanager.installments.data.repo.SecretStore
import com.smartmanager.installments.ui.components.ContentColumn
import com.smartmanager.installments.ui.components.ErrorBanner
import com.smartmanager.installments.ui.components.Field
import com.smartmanager.installments.ui.components.InfoBanner
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.theme.Brand
import com.smartmanager.installments.util.SystemAppClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Lets a customer who already owns a paid SmartManager license (bought on the website or in the direct version, lifetime or term) unlock the
 * Google Play edition with the same e-mail. Nothing is registered with the SmartManager backend until the customer chooses to restore, and the
 * direct edition's free server trial never unlocks the Play edition (it has its own Play trial): see [LinkedLicense].
 */
class LicenseRestore(private val context: Context, secure: SecureStore) {
    private val secrets = object : SecretStore {
        override fun get(key: String): String? = secure.get(key)
        override fun put(key: String, value: String) { secure.put(key, value) }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var runtime: AccessRuntime? = null

    val available: Boolean = BuildConfig.RESTORE_URL.isNotBlank()
    private val _granted = MutableStateFlow(false)
    val granted: StateFlow<Boolean> = _granted.asStateFlow()
    private val _ui = MutableStateFlow(AccessUi())
    val ui: StateFlow<AccessUi> = _ui.asStateFlow()

    // A license restored earlier is picked up silently at start (so it keeps working); a customer who never restored is never registered.
    init { if (available && secrets.get("acc.ent") != null) start() }

    @Synchronized private fun start(): AccessRuntime? {
        runtime?.let { return it }
        val rt = AccessFactory.createForRestore(context, secrets, SystemAppClock()) ?: return null
        runtime = rt
        scope.launch { rt.state.collect { st -> _ui.value = st; _granted.value = LinkedLicense.grantsPaidAccess(st.entitlement, st.decision) } }
        return rt
    }

    /** The AI assistant of the Play edition: same identity as the license restore (one installation per phone), created and registered only when the assistant is first used. */
    fun assistantIdentity(): com.smartmanager.installments.data.assistant.AssistantIdentity? = if (!available) null else object : com.smartmanager.installments.data.assistant.AssistantIdentity {
        override fun credentials(): Pair<String, String> = start()?.assistantCredentials() ?: ("" to "")
        override suspend fun register() { start()?.registerNow() }
    }

    fun requestCode(email: String) { start()?.requestCode(email) }
    fun verifyCode(email: String, code: String) { start()?.verifyCode(email, code) }
    fun cancelCode() { runtime?.cancelCode() }
    fun dismissMessage() { runtime?.dismissMessage() }
    fun signOut() { runtime?.signOut() }
    fun deleteAccount() { runtime?.deleteAccount() }
    fun onResume() { runtime?.onResume() }
}

@Composable
private fun restoreMessage(m: AccessMessage?): String? = when (m) {
    AccessMessage.ACCOUNT_DELETED -> stringResource(R.string.acc_msg_deleted)
    AccessMessage.DELETE_BILLING_FAILED -> stringResource(R.string.acc_msg_delete_billing)
    AccessMessage.CODE_SENT -> stringResource(R.string.pl_restore_code_sent)
    AccessMessage.CODE_INVALID -> stringResource(R.string.pl_restore_invalid)
    AccessMessage.BAD_EMAIL -> stringResource(R.string.pl_restore_bad_email)
    AccessMessage.TOO_SOON -> stringResource(R.string.pl_restore_too_soon)
    AccessMessage.NETWORK -> stringResource(R.string.pl_restore_network)
    null, AccessMessage.SIGNED_IN, AccessMessage.SIGNED_OUT -> null
    else -> stringResource(R.string.pl_restore_error)
}

/** E-mail -> 6-digit code -> license restored (or "no paid license for this e-mail"). */
@Composable
fun LicenseRestoreScreen(restore: LicenseRestore, onBack: () -> Unit) {
    val st by restore.ui.collectAsStateWithLifecycle()
    val granted by restore.granted.collectAsStateWithLifecycle()
    var email by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    Surface(Modifier.fillMaxSize(), color = Brand.Background) {
        ContentColumn(Modifier.safeDrawingPadding()) {
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.pl_restore_title), style = MaterialTheme.typography.headlineSmall, color = Brand.Navy, fontWeight = FontWeight.Bold)
            if (granted) {
                InfoBanner("✓ " + stringResource(R.string.pl_restore_ok), Brand.Green, Brand.GreenSoft)
                PrimaryButton(stringResource(R.string.pl_restore_continue), onBack, orange = true)
                return@ContentColumn
            }
            Text(stringResource(R.string.pl_restore_intro), color = Brand.Muted)
            restoreMessage(st.message)?.let { InfoBanner(it, Brand.Navy, Brand.BlueSoft) }
            val signedInNoLicense = st.email != null && !st.codeSent && !st.busy
            if (signedInNoLicense) {
                ErrorBanner(stringResource(R.string.pl_restore_none, st.email ?: ""))
                SecondaryButton(stringResource(R.string.pl_restore_other), { restore.signOut(); code = "" })
            } else {
                Field(email, { email = it }, stringResource(R.string.pl_restore_email), keyboard = androidx.compose.ui.text.input.KeyboardType.Email)
                if (!st.codeSent) PrimaryButton(stringResource(R.string.pl_restore_send), { restore.requestCode(email) }, enabled = !st.busy && email.contains('@'))
                else {
                    Field(code, { code = it }, stringResource(R.string.pl_restore_code), keyboard = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
                    PrimaryButton(stringResource(R.string.pl_restore_verify), { restore.verifyCode(email, code) }, enabled = !st.busy && code.length == 6)
                    SecondaryButton(stringResource(R.string.pl_restore_back), { restore.cancelCode() })
                }
            }
            SecondaryButton(stringResource(R.string.pl_restore_back), onBack)
        }
    }
}

/** Settings page for a customer who uses a paid SmartManager license (lifetime or term) instead of a Google Play subscription. */
@Composable
fun LicenseSettings(restore: LicenseRestore) {
    val st by restore.ui.collectAsStateWithLifecycle()
    val ent = st.entitlement
    val lifetime = ent?.expiresAtMs == null
    var confirm by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    ContentColumn {
        com.smartmanager.installments.ui.components.SMCard(Modifier.fillMaxWidth()) {
            androidx.compose.foundation.layout.Column(Modifier.padding(16.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp)) {
                Text("✓ " + stringResource(if (lifetime) R.string.pl_license_lifetime else R.string.pl_license_active), style = MaterialTheme.typography.titleMedium, color = Brand.Green)
                Text(stringResource(if (lifetime) R.string.pl_license_note_lifetime else R.string.pl_license_note_term), color = Brand.Muted)
                st.email?.let { com.smartmanager.installments.ui.components.KeyValueRow(stringResource(R.string.pl_restore_email), it) }
                if (!lifetime) com.smartmanager.installments.ui.components.KeyValueRow(stringResource(R.string.pl_license_valid_until), dateOf(ent?.expiresAtMs))
            }
        }
        SecondaryButton(stringResource(R.string.pl_license_remove), { confirm = true })
        Text(stringResource(R.string.pl_license_remove_note), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
        androidx.compose.material3.TextButton(onClick = { confirmDelete = true }, enabled = !st.busy) { Text(stringResource(R.string.acc_delete_account), color = Brand.Red) }
        restoreMessage(st.message)?.let { InfoBanner(it, Brand.Navy, Brand.BlueSoft) }
    }
    if (confirmDelete) com.smartmanager.installments.ui.components.ConfirmDialog(
        stringResource(R.string.acc_delete_account), stringResource(R.string.acc_delete_explain), stringResource(R.string.acc_delete_confirm),
        onConfirm = { confirmDelete = false; restore.deleteAccount() }, onDismiss = { confirmDelete = false },
    )
    if (confirm) com.smartmanager.installments.ui.components.ConfirmDialog(
        stringResource(R.string.pl_license_remove), stringResource(R.string.pl_license_remove_note), stringResource(R.string.pl_license_remove),
        onConfirm = { confirm = false; restore.signOut() }, onDismiss = { confirm = false },
    )
}

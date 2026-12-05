package com.smartmanager.installments.play

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.smartmanager.accounts.AccountNotice
import com.smartmanager.accounts.AccountUiState
import com.smartmanager.installments.R
import com.smartmanager.installments.core.accounts.AccountError
import com.smartmanager.installments.core.accounts.AccountInfo
import com.smartmanager.installments.ui.components.ErrorBanner
import com.smartmanager.installments.ui.components.InfoBanner
import com.smartmanager.installments.ui.components.KeyValueRow
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SMCard
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.theme.Brand

data class AccountActions(
    val onGoogle: () -> Unit,
    val onRegister: (email: String, password: String) -> Unit,
    val onLogin: (email: String, password: String) -> Unit,
    val onVerify: (code: String) -> Unit,
    val onForgot: (email: String) -> Unit,
    val onReset: (code: String, newPassword: String) -> Unit,
    val onSignOut: () -> Unit,
    val onDelete: () -> Unit,
    val onCancelSteps: () -> Unit,
    val onDismiss: () -> Unit,
)

private enum class Mode { SIGN_IN, CREATE, FORGOT }

@Composable
internal fun errorText(e: AccountError, retryAfterSeconds: Int?): String = when (e) {
    AccountError.INVALID_CREDENTIALS -> stringResource(R.string.pa_err_invalid_credentials)
    AccountError.TOO_MANY_ATTEMPTS -> stringResource(R.string.pa_err_too_many, maxOf(1, ((retryAfterSeconds ?: 900) + 59) / 60))
    AccountError.EMAIL_NOT_VERIFIED -> stringResource(R.string.pa_err_not_verified)
    AccountError.INVALID_CODE -> stringResource(R.string.pa_err_invalid_code)
    AccountError.BAD_EMAIL -> stringResource(R.string.pa_err_bad_email)
    AccountError.PASSWORD_TOO_SHORT -> stringResource(R.string.pa_err_password_short)
    AccountError.PASSWORD_WEAK -> stringResource(R.string.pa_err_password_weak)
    AccountError.GOOGLE_REJECTED -> stringResource(R.string.pa_err_google)
    AccountError.EMAIL_NOT_CONFIGURED -> stringResource(R.string.pa_err_email_not_configured)
    AccountError.ACCOUNTS_NOT_CONFIGURED -> stringResource(R.string.pa_err_not_configured)
    AccountError.UNAUTHORIZED -> stringResource(R.string.pa_err_unauthorized)
    AccountError.PURCHASE_LINKED_ELSEWHERE -> stringResource(R.string.pa_err_linked_elsewhere)
    AccountError.NETWORK -> stringResource(R.string.pa_err_network)
    AccountError.SERVER -> stringResource(R.string.pa_err_server)
    AccountError.NO_SUBSCRIPTION, AccountError.UNKNOWN -> stringResource(R.string.pa_err_unknown)
}

@Composable
private fun noticeText(n: AccountNotice): String = stringResource(
    when (n) {
        AccountNotice.VERIFICATION_SENT -> R.string.pa_note_verification_sent
        AccountNotice.RESET_SENT -> R.string.pa_note_reset_sent
        AccountNotice.PASSWORD_CHANGED -> R.string.pa_note_password_changed
        AccountNotice.SIGNED_OUT -> R.string.pa_note_signed_out
        AccountNotice.ACCOUNT_DELETED -> R.string.pa_note_deleted
        AccountNotice.GOOGLE_CANCELLED -> R.string.pa_note_google_cancelled
        AccountNotice.NO_GOOGLE_ACCOUNT -> R.string.pa_note_no_google
    },
)

/** Optional account block (Settings > Subscription and the sign-in screen): Google, or e-mail + password with a verification code. Stateless apart from the typed text. */
@Composable
fun AccountSection(state: AccountUiState, googleEnabled: Boolean, a: AccountActions) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.pa_title), style = MaterialTheme.typography.titleMedium, color = Brand.Navy)
        state.error?.let { ErrorBanner(errorText(it, state.retryAfterSeconds)) }
        state.notice?.let { n -> InfoBanner(noticeText(n), if (n == AccountNotice.NO_GOOGLE_ACCOUNT) Color(0xFF7A4300) else Brand.Navy, if (n == AccountNotice.NO_GOOGLE_ACCOUNT) Brand.OrangeSoft else Brand.BlueSoft) }
        val account = state.account
        if (account != null) SignedIn(account, state, a) else SignedOut(state, googleEnabled, a)
    }
}

@Composable
private fun SignedIn(account: AccountInfo, state: AccountUiState, a: AccountActions) {
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    SMCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            KeyValueRow(stringResource(R.string.pa_signed_in_as), account.email)
            KeyValueRow(stringResource(R.string.pa_provider), stringResource(when { account.google && account.hasPassword -> R.string.pa_provider_both; account.google -> R.string.pa_provider_google; else -> R.string.pa_provider_email }))
        }
    }
    Text(stringResource(R.string.pa_linked_hint), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
    SecondaryButton(stringResource(R.string.pa_sign_out), a.onSignOut, enabled = !state.busy)
    TextButton(onClick = { confirmDelete = true }, enabled = !state.busy) { Text(stringResource(R.string.pa_delete), color = Brand.Red) }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(stringResource(R.string.pa_delete_title)) },
        text = { Text(stringResource(R.string.pa_delete_text)) },
        confirmButton = { TextButton(onClick = { confirmDelete = false; a.onDelete() }) { Text(stringResource(R.string.pa_delete_confirm), color = Brand.Red) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.pa_cancel)) } },
    )
}

@Composable
private fun SignedOut(state: AccountUiState, googleEnabled: Boolean, a: AccountActions) {
    var mode by rememberSaveable { mutableStateOf(Mode.SIGN_IN) }
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var newPassword by rememberSaveable { mutableStateOf("") }
    val awaiting = state.awaitingCodeFor
    val reset = state.resetFor
    when {
        awaiting != null -> {
            Text(stringResource(R.string.pa_code_sent, awaiting), style = MaterialTheme.typography.bodyMedium)
            Field(code, { code = it.filter(Char::isDigit).take(6) }, R.string.pa_code, KeyboardType.NumberPassword, false)
            PrimaryButton(stringResource(R.string.pa_btn_verify), { a.onVerify(code) }, enabled = !state.busy && code.length == 6)
            TextButton(onClick = { code = ""; a.onCancelSteps() }) { Text(stringResource(R.string.pa_btn_other_email)) }
        }
        reset != null -> {
            Text(stringResource(R.string.pa_code_sent, reset), style = MaterialTheme.typography.bodyMedium)
            Field(code, { code = it.filter(Char::isDigit).take(6) }, R.string.pa_code, KeyboardType.NumberPassword, false)
            Field(newPassword, { newPassword = it }, R.string.pa_password_new, KeyboardType.Password, true)
            PrimaryButton(stringResource(R.string.pa_btn_change_password), { a.onReset(code, newPassword) }, enabled = !state.busy && code.length == 6 && newPassword.length >= 10)
            TextButton(onClick = { code = ""; newPassword = ""; a.onCancelSteps() }) { Text(stringResource(R.string.pa_cancel)) }
        }
        else -> {
            Text(stringResource(R.string.pa_intro), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
            if (googleEnabled) {
                SecondaryButton(stringResource(R.string.pa_google), a.onGoogle, enabled = !state.busy)
                Text(stringResource(R.string.pa_or), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton(onClick = { mode = Mode.SIGN_IN }) { Text(stringResource(R.string.pa_mode_signin), fontWeight = if (mode == Mode.SIGN_IN) androidx.compose.ui.text.font.FontWeight.ExtraBold else androidx.compose.ui.text.font.FontWeight.Normal) }
                TextButton(onClick = { mode = Mode.CREATE }) { Text(stringResource(R.string.pa_mode_create), fontWeight = if (mode == Mode.CREATE) androidx.compose.ui.text.font.FontWeight.ExtraBold else androidx.compose.ui.text.font.FontWeight.Normal) }
                TextButton(onClick = { mode = Mode.FORGOT }) { Text(stringResource(R.string.pa_mode_forgot), fontWeight = if (mode == Mode.FORGOT) androidx.compose.ui.text.font.FontWeight.ExtraBold else androidx.compose.ui.text.font.FontWeight.Normal) }
            }
            Field(email, { email = it }, R.string.pa_email, KeyboardType.Email, false)
            if (mode != Mode.FORGOT) Field(password, { password = it }, R.string.pa_password, KeyboardType.Password, true)
            when (mode) {
                Mode.SIGN_IN -> PrimaryButton(stringResource(R.string.pa_btn_signin), { a.onLogin(email, password) }, enabled = !state.busy && email.isNotBlank() && password.isNotEmpty())
                Mode.CREATE -> PrimaryButton(stringResource(R.string.pa_btn_create), { a.onRegister(email, password) }, enabled = !state.busy && email.isNotBlank() && password.isNotEmpty())
                Mode.FORGOT -> PrimaryButton(stringResource(R.string.pa_btn_send_code), { a.onForgot(email) }, enabled = !state.busy && email.isNotBlank())
            }
        }
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, label: Int, type: KeyboardType, secret: Boolean) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(stringResource(label)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = type),
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
    )
}

/** Full-screen account page for people who are not subscribed on this phone yet (reached from the locked screen). Closes itself once access is granted. */
@Composable
fun AccountFullScreen(onBack: () -> Unit, content: @Composable () -> Unit) {
    androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = Brand.Background) {
        com.smartmanager.installments.ui.components.ContentColumn(Modifier.safeDrawingPadding()) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.pa_back)) }
            content()
        }
    }
}

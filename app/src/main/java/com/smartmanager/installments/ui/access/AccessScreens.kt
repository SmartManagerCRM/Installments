package com.smartmanager.installments.ui.access

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.installments.R
import com.smartmanager.installments.core.access.AccessState
import com.smartmanager.installments.core.access.PlanInfo
import com.smartmanager.installments.core.access.Reminder
import com.smartmanager.installments.data.access.AccessMessage
import com.smartmanager.installments.data.access.AccessRuntime
import com.smartmanager.installments.data.access.AccessUi
import com.smartmanager.installments.ui.components.ContentColumn
import com.smartmanager.installments.ui.components.ErrorBanner
import com.smartmanager.installments.ui.components.Field
import com.smartmanager.installments.ui.components.InfoBanner
import com.smartmanager.installments.ui.components.LocalFmt
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.components.SettingsCard
import com.smartmanager.installments.ui.components.SectionTitle
import com.smartmanager.installments.ui.theme.Brand
import java.util.Locale

@Composable
private fun messageText(m: AccessMessage?): String? = m?.let {
    stringResource(when (it) {
        AccessMessage.CODE_SENT -> R.string.acc_msg_code_sent
        AccessMessage.SIGNED_IN -> R.string.acc_msg_signed_in
        AccessMessage.SIGNED_OUT -> R.string.acc_msg_signed_out
        AccessMessage.CODE_INVALID -> R.string.acc_msg_code_invalid
        AccessMessage.BAD_EMAIL -> R.string.acc_msg_bad_email
        AccessMessage.TOO_SOON -> R.string.acc_msg_too_soon
        AccessMessage.NETWORK -> R.string.acc_msg_network
        AccessMessage.PAYMENT_CONFIRMED -> R.string.acc_msg_paid
        AccessMessage.PAYMENT_PENDING -> R.string.acc_msg_pending
        AccessMessage.PAYMENT_FAILED -> R.string.acc_msg_pay_failed
        AccessMessage.RESTORED -> R.string.acc_msg_restored
        AccessMessage.NOT_SIGNED_IN -> R.string.acc_msg_need_signin
        AccessMessage.PAYMENTS_UNAVAILABLE -> R.string.acc_msg_pay_unavailable
        AccessMessage.EMAIL_UNAVAILABLE -> R.string.acc_msg_mail_unavailable
        AccessMessage.ERROR -> R.string.acc_msg_error
        AccessMessage.STATUS_REFRESHED -> R.string.acc_msg_refreshed
        AccessMessage.ACCOUNT_DELETED -> R.string.acc_msg_deleted
        AccessMessage.DELETE_BILLING_FAILED -> R.string.acc_msg_delete_billing
    })
}

internal fun openBrowser(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable
private fun planLabel(p: PlanInfo) = "${planName(p)} — ${String.format(Locale.US, "%.2f", p.priceMinor / 100.0)} ${p.currency}" + periodSuffix(p)

/** " / month", " / year" for subscription plans, nothing for lifetime. */
@Composable
private fun periodSuffix(p: PlanInfo) = when (p.type) { "monthly" -> " " + stringResource(R.string.plan_per_month); "annual" -> " " + stringResource(R.string.plan_per_year); else -> "" }

@Composable
private fun planName(p: PlanInfo) = p.name

@Composable
private fun statusText(s: AccessUi): String {
    val d = s.decision
    val date = d.expiresAtMs?.let { LocalFmt.current.dateTime(it) } ?: ""
    return when (d.state) {
        AccessState.TRIAL -> stringResource(R.string.acc_status_trial, d.daysLeft ?: 0, date)
        AccessState.FULL -> if (d.expiresAtMs == null) stringResource(R.string.acc_status_lifetime) else stringResource(R.string.acc_status_active_until, date)
        AccessState.GRACE -> stringResource(R.string.acc_status_grace)
        AccessState.EXPIRED -> stringResource(R.string.acc_status_expired)
        AccessState.SUSPENDED -> stringResource(R.string.acc_status_suspended)
        AccessState.REVOKED -> stringResource(R.string.acc_status_revoked)
        AccessState.NONE -> stringResource(R.string.acc_status_none)
    }
}

/** Account & plan: status, optional sign-in (e-mail code), upgrade, restore purchase. Independent from Backup & Restore. */
@Composable
fun AccountPlanSection(access: AccessRuntime) {
    val s by access.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val signOutDest = com.smartmanager.installments.ui.components.LocalContainer.current.session
    var email by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    if (confirmDelete) com.smartmanager.installments.ui.components.ConfirmDialog(
        stringResource(R.string.acc_delete_account), stringResource(R.string.acc_delete_explain), stringResource(R.string.acc_delete_confirm),
        onConfirm = { confirmDelete = false; access.deleteAccount { signOutDest?.signedOut() } }, onDismiss = { confirmDelete = false },
    )
    // Opening this screen asks the server for the latest license status (silent), so a license activated for this e-mail shows at once.
    LaunchedEffect(Unit) { access.refreshStatus(showResult = false) }
    ContentColumn {
        InfoBanner(stringResource(R.string.acc_explain), Brand.Navy, Brand.BlueSoft)
        messageText(s.message)?.let { InfoBanner(it, Brand.Navy, Brand.BlueSoft) }
        // A paid lifetime plan (bought here, or granted by SmartManager) is final: say so clearly and offer nothing more to buy.
        val paidLifetime = !s.provisional && s.decision.state == AccessState.FULL
        SettingsCard(stringResource(R.string.acc_plan)) {
        if (paidLifetime) {
            InfoBanner("✓ " + stringResource(R.string.acc_paid_title), Brand.Green, Brand.GreenSoft)
            Text(statusText(s), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            Text(stringResource(R.string.acc_paid_note), color = Brand.Muted)
        } else Text(statusText(s))
        if (s.provisional) Text(stringResource(R.string.acc_provisional), color = Brand.Muted)
        SecondaryButton(stringResource(R.string.acc_refresh_status), { access.refreshStatus(showResult = true) }, enabled = !s.busy)
        if (s.email == null) Text(stringResource(R.string.acc_license_signin_note), color = Brand.Muted)
        }

        SettingsCard(stringResource(R.string.acc_account)) {
        if (s.email != null) {
            Text(stringResource(R.string.acc_signed_in_as, s.email!!))
            SecondaryButton(stringResource(R.string.acc_sign_out), { access.signOut { signOutDest?.signedOut() } }, enabled = !s.busy)
            Text(stringResource(R.string.acc_signout_keeps_data), color = Brand.Muted)
            androidx.compose.material3.TextButton(onClick = { confirmDelete = true }, enabled = !s.busy) { Text(stringResource(R.string.acc_delete_account), color = Brand.Red) }
        } else {
            Text(stringResource(R.string.acc_optional))
            Field(email, { email = it }, stringResource(R.string.acc_email), keyboard = androidx.compose.ui.text.input.KeyboardType.Email)
            if (!s.codeSent) PrimaryButton(stringResource(R.string.acc_send_code), { access.requestCode(email) }, enabled = !s.busy && email.contains('@'))
            else {
                Field(code, { code = it }, stringResource(R.string.acc_code), keyboard = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
                PrimaryButton(stringResource(R.string.acc_verify), { access.verifyCode(email, code) }, enabled = !s.busy && code.length == 6)
                SecondaryButton(stringResource(R.string.cancel), { access.cancelCode() })
            }
        }
        }

        if (!paidLifetime) SettingsCard(stringResource(R.string.acc_upgrade)) {
        if (s.plans.isEmpty()) Text(stringResource(R.string.acc_no_plans), color = Brand.Muted)
        Text(stringResource(R.string.premium_title), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = Brand.Navy)
        Text(stringResource(R.string.premium_tagline), color = Brand.Muted)
        Text(stringResource(R.string.premium_features), style = MaterialTheme.typography.bodyMedium)
        messageText(s.message)?.let { InfoBanner(it, Brand.Navy, Brand.BlueSoft) } // shown next to the buttons too, so a failed tap is never silent
        val offerPlans = access.promo.collectAsStateWithLifecycle().value.offer?.plans.orEmpty()
        val fmt = LocalFmt.current
        s.plans.forEach { p ->
            // The server decides the price (a running welcome offer is applied there); this only shows it.
            val deal = offerPlans.firstOrNull { it.planId == p.id }
            val label = if (deal == null) planLabel(p) else stringResource(R.string.promo_plan_label, planName(p) + periodSuffix(p), fmt.money(deal.listPriceMinor, deal.currency), fmt.money(deal.finalPriceMinor, deal.currency))
            PrimaryButton(label, { access.upgrade(p.id) { openBrowser(ctx, it) } }, enabled = !s.busy, orange = true)
        }
        Text(stringResource(R.string.acc_checkout_note), color = Brand.Muted)
        SecondaryButton(stringResource(R.string.acc_restore_purchase), { access.restorePurchase() }, enabled = !s.busy)
        Text(stringResource(R.string.acc_restore_note), color = Brand.Muted)
        }
    }
}

/**
 * Plan summary for the License page: the SAME status as Account & plan (trial / lifetime / active until), refreshed when the page opens,
 * so a license SmartManager activated for the signed-in e-mail (admin panel or website payment) shows on both pages.
 */
@Composable
fun AccountPlanSummary(access: AccessRuntime) {
    val s by access.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { access.refreshStatus(showResult = false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        SectionTitle(stringResource(R.string.acc_plan))
        Text(statusText(s), color = if (s.decision.granted) Brand.Green else Brand.Red)
        s.email?.let { Text(stringResource(R.string.acc_signed_in_as, it), color = Brand.Muted) }
        if (s.entitlement?.source == "manual") Text(stringResource(R.string.acc_activated_by_smartmanager), color = Brand.Muted)
        messageText(s.message)?.let { InfoBanner(it, Brand.Navy, Brand.BlueSoft) }
        SecondaryButton(stringResource(R.string.acc_refresh_status), { access.refreshStatus(showResult = true) }, enabled = !s.busy)
    }
}

/** Reminders at 3 days, 1 day and after expiry; tapping goes to the plan screen. */
@Composable
fun AccessBanner(s: AccessUi, onClick: () -> Unit) {
    val (text, soft, fg) = when (s.decision.reminder) {
        Reminder.THREE_DAYS -> Triple(stringResource(R.string.acc_rem_3, s.decision.daysLeft ?: 3), Brand.OrangeSoft, Color(0xFF7A4300))
        Reminder.ONE_DAY -> Triple(stringResource(R.string.acc_rem_1), Brand.OrangeSoft, Color(0xFF7A4300))
        Reminder.EXPIRED -> Triple(stringResource(R.string.acc_rem_expired), Brand.RedSoft, Brand.Red)
        Reminder.NONE -> if (s.decision.state == AccessState.GRACE) Triple(stringResource(R.string.acc_status_grace), Brand.OrangeSoft, Color(0xFF7A4300)) else return
    }
    Box(Modifier.fillMaxWidth().background(soft).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(text, color = fg, style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Used only when the legacy offline license does NOT grant access. Granted (trial / paid) -> normal app with reminders.
 * Not granted -> upgrade screen; the owner can still continue read-only (data viewable + exportable) or activate with a license key.
 */
@Composable
fun AccessGate(access: AccessRuntime, onLegacyActivation: () -> Unit, shell: @Composable () -> Unit) {
    val s by access.state.collectAsStateWithLifecycle()
    var readOnlyChosen by rememberSaveable { mutableStateOf(false) }
    var showPlan by rememberSaveable { mutableStateOf(false) }
    when {
        !s.ready -> Box(Modifier.fillMaxSize().background(Brand.Background), contentAlignment = androidx.compose.ui.Alignment.Center) { androidx.compose.material3.CircularProgressIndicator() }
        showPlan -> androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = Brand.Background) {
            Column(Modifier.safeDrawingPadding()) {
                SecondaryButton(stringResource(R.string.back), { showPlan = false }, Modifier.padding(16.dp))
                AccountPlanSection(access)
            }
        }
        s.decision.granted -> Column(Modifier.fillMaxSize()) {
            AccessBanner(s) { showPlan = true }
            if (s.decision.reminder != Reminder.NONE) SecondaryButton(stringResource(R.string.acc_manage_plan), { showPlan = true }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            Box(Modifier.weight(1f)) { shell() }
        }
        readOnlyChosen -> Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().background(Brand.RedSoft).padding(horizontal = 16.dp, vertical = 10.dp)) { Text(stringResource(R.string.acc_rem_expired), color = Brand.Red, style = MaterialTheme.typography.bodySmall) }
            SecondaryButton(stringResource(R.string.acc_manage_plan), { readOnlyChosen = false }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            Box(Modifier.weight(1f)) { shell() }
        }
        else -> androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = Brand.Background) {
            Column(Modifier.safeDrawingPadding()) {
                Spacer(Modifier.height(8.dp))
                ErrorBanner(statusText(s))
                Box(Modifier.weight(1f)) { AccountPlanSection(access) }
                Column(Modifier.padding(16.dp)) {
                    SecondaryButton(stringResource(R.string.acc_have_license_key), onLegacyActivation)
                    Spacer(Modifier.height(8.dp))
                    SecondaryButton(stringResource(R.string.acc_continue_readonly), { readOnlyChosen = true })
                    Text(stringResource(R.string.read_only_explain), color = Brand.Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}


/**
 * Sign in / Sign out shortcut on the dashboard. Signed out: a Sign in button (opens Account & plan where the e-mail code is entered).
 * Signed in: the e-mail with a Sign out button (asks first; signing out never touches business data). In the demo it leads to the real sign-in.
 */
@Composable
fun AccountStrip(onSignIn: () -> Unit) {
    val c = com.smartmanager.installments.ui.components.LocalContainer.current
    val demo = com.smartmanager.installments.ui.welcome.LocalDemoActions.current
    val access = c.access
    var confirm by rememberSaveable { mutableStateOf(false) }
    val state = access?.state?.collectAsStateWithLifecycle()?.value
    val email = state?.email
    if (demo == null && access == null) return
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxWidth().background(Brand.BlueSoft, androidx.compose.foundation.shape.RoundedCornerShape(14.dp)).padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text(
            if (email != null) stringResource(R.string.acc_signed_in_as, email) else stringResource(if (demo != null) R.string.acc_strip_demo else R.string.acc_strip_signed_out),
            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = Brand.Navy, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        if (email != null) androidx.compose.material3.TextButton(onClick = { confirm = true }) { Text(stringResource(R.string.acc_sign_out), color = Brand.Red, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) }
        else androidx.compose.material3.TextButton(onClick = { if (demo != null) demo.startTrial() else onSignIn() }) { Text(stringResource(R.string.acc_sign_in), color = Brand.Blue, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) }
    }
    if (confirm && access != null) com.smartmanager.installments.ui.components.ConfirmDialog(
        stringResource(R.string.acc_sign_out), stringResource(R.string.acc_signout_keeps_data), stringResource(R.string.acc_sign_out),
        onConfirm = { confirm = false; access.signOut { c.session?.signedOut() } }, onDismiss = { confirm = false },
    )
}

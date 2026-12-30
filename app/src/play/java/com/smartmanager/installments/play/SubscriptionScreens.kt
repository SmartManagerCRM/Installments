package com.smartmanager.installments.play

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.billing.SubscriptionManager
import com.smartmanager.billing.SubscriptionMessage
import com.smartmanager.billing.SubscriptionUiState
import com.smartmanager.installments.R
import com.smartmanager.installments.core.subscription.AccessReason
import com.smartmanager.installments.core.subscription.IsoPeriod
import com.smartmanager.installments.core.subscription.SubscriptionOffer
import com.smartmanager.installments.ui.components.ContentColumn
import com.smartmanager.installments.ui.components.ErrorBanner
import com.smartmanager.installments.ui.components.InfoBanner
import com.smartmanager.installments.ui.components.KeyValueRow
import com.smartmanager.installments.ui.components.LocalFmt
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SMCard
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.theme.Brand
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

data class SubscriptionActions(
    val onSubscribe: () -> Unit,
    val onRestore: () -> Unit,
    val onManage: () -> Unit,
    val onRetry: () -> Unit,
    val onReadOnly: () -> Unit,
    val onDismissMessage: () -> Unit,
    val onSelectPlan: (String) -> Unit = {},
)

@Composable
internal fun dateOf(ms: Long?): String {
    if (ms == null) return "-"
    return LocalFmt.current.date(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate())
}

/** "month", "year", "3 months", "7 days" ... for the recurring price line. */
@Composable
internal fun periodLabel(p: IsoPeriod): String = when {
    p.years == 1 && p.months == 0 && p.weeks == 0 && p.days == 0 -> stringResource(R.string.ps_period_year)
    p.months == 1 && p.years == 0 && p.weeks == 0 && p.days == 0 -> stringResource(R.string.ps_period_month)
    (p.weeks == 1 && p.years == 0 && p.months == 0 && p.days == 0) || (p.days == 7 && p.years == 0 && p.months == 0 && p.weeks == 0) -> stringResource(R.string.ps_period_week)
    p.years == 0 && p.weeks == 0 && p.days == 0 && p.months > 1 -> stringResource(R.string.ps_period_n_months, p.months)
    else -> stringResource(R.string.ps_period_n_days, maxOf(1, p.approxDays))
}

@Composable
private fun messageText(m: SubscriptionMessage): String = stringResource(
    when (m) {
        SubscriptionMessage.PURCHASE_PENDING -> R.string.ps_msg_pending
        SubscriptionMessage.PURCHASE_CANCELED -> R.string.ps_msg_canceled
        SubscriptionMessage.PURCHASE_FAILED -> R.string.ps_msg_failed
        SubscriptionMessage.RESTORED -> R.string.ps_msg_restored
        SubscriptionMessage.NOTHING_TO_RESTORE -> R.string.ps_msg_nothing
        SubscriptionMessage.PLAY_UNAVAILABLE -> R.string.ps_msg_unavailable
    },
)

@Composable
private fun MessageBanner(s: SubscriptionUiState, onDismiss: () -> Unit) {
    val m = s.message ?: return
    Column {
        if (m == SubscriptionMessage.RESTORED) InfoBanner(messageText(m), Brand.Green, Brand.GreenSoft)
        else if (m == SubscriptionMessage.PURCHASE_PENDING) InfoBanner(messageText(m), Color(0xFF7A4300), Brand.OrangeSoft)
        else ErrorBanner(messageText(m))
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.ps_dismiss)) }
    }
}

/** Price, trial and renewal terms exactly as Google Play reports them (formatted prices are shown verbatim). Always visible BEFORE the purchase button. */
@Composable
internal fun OfferDetails(offer: SubscriptionOffer) {
    val trial = offer.trial
    val recurring = offer.recurring ?: return
    val period = periodLabel(recurring.period)
    SMCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (trial != null) {
                val days = maxOf(1, trial.period.approxDays) * maxOf(1, trial.cycles)
                Text(stringResource(R.string.ps_trial_headline, days), style = MaterialTheme.typography.titleLarge, color = Brand.Green)
                Text(stringResource(R.string.ps_then_price, recurring.formattedPrice, period), style = MaterialTheme.typography.titleMedium, color = Brand.Navy)
                Text(stringResource(R.string.ps_terms_trial, days, recurring.formattedPrice, period), style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(stringResource(R.string.ps_price_line, recurring.formattedPrice, period), style = MaterialTheme.typography.titleLarge, color = Brand.Navy)
                Text(stringResource(R.string.ps_terms_plain, period, recurring.formattedPrice), style = MaterialTheme.typography.bodyMedium)
            }
            Text(stringResource(R.string.ps_terms_cancel), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
        }
    }
}

/** Monthly / annual (or any plans Play lists): one chip per plan with its price, the selected one is what "Subscribe" buys. */
@Composable
internal fun PlanPicker(offers: List<SubscriptionOffer>, selected: String, onSelect: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        offers.forEach { o ->
            val r = o.recurring ?: return@forEach
            com.smartmanager.installments.ui.components.SMFilterChip(
                selected = o.basePlanId == selected, onClick = { onSelect(o.basePlanId) },
                label = { Text(r.formattedPrice + " / " + periodLabel(r.period)) },
            )
        }
    }
}

@Composable
private fun whyLocked(s: SubscriptionUiState): String? = when (s.access.reason) {
    AccessReason.ACCOUNT_HOLD -> stringResource(R.string.ps_status_hold)
    AccessReason.PENDING_PAYMENT -> stringResource(R.string.ps_status_pending)
    AccessReason.PAUSED -> stringResource(R.string.ps_status_paused)
    AccessReason.EXPIRED, AccessReason.REVOKED -> stringResource(R.string.ps_status_expired)
    else -> null
}

/** Shown whenever there is no active subscription. Data is never deleted: "View my data" opens the app read-only. */
@Composable
fun LockedScreen(s: SubscriptionUiState, a: SubscriptionActions, onAccount: (() -> Unit)? = null, onRestoreLicense: (() -> Unit)? = null) {
    Surface(Modifier.fillMaxSize(), color = Brand.Background) {
        ContentColumn(Modifier.safeDrawingPadding()) {
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Image(painterResource(R.drawable.ic_logo), null, Modifier.size(72.dp)) }
            Text(stringResource(R.string.ps_locked_title), style = MaterialTheme.typography.headlineSmall, color = Brand.Navy, fontWeight = FontWeight.Bold)
            whyLocked(s)?.let { ErrorBanner(it) }
            MessageBanner(s, a.onDismissMessage)
            val offer = s.offer
            when {
                offer != null -> {
                    if (s.offers.size > 1) PlanPicker(s.offers, offer.basePlanId, a.onSelectPlan)
                    OfferDetails(offer)
                }
                !s.offersLoaded -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                else -> {
                    ErrorBanner(stringResource(R.string.ps_offers_unavailable))
                    if (s.offersInfo.isNotBlank()) Text(s.offersInfo, style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
                    SecondaryButton(stringResource(R.string.ps_retry), a.onRetry)
                }
            }
            PrimaryButton(
                text = stringResource(if (offer?.trial != null) R.string.ps_start_trial else R.string.ps_subscribe),
                onClick = a.onSubscribe, enabled = offer != null && !s.busy, orange = true,
            )
            SecondaryButton(stringResource(R.string.ps_restore), a.onRestore, enabled = !s.busy)
            onAccount?.let { SecondaryButton(stringResource(R.string.pa_signin_restore), it) } // optional account: restore the subscription on this phone
            onRestoreLicense?.let { SecondaryButton(stringResource(R.string.pl_restore_button), it) } // a license bought on the website / direct version
            SecondaryButton(stringResource(R.string.ps_manage), a.onManage)
            SecondaryButton(stringResource(R.string.ps_readonly), a.onReadOnly)
            Text(stringResource(R.string.ps_readonly_hint), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
        }
    }
}

/** Slim status line above the app: trial running, cancelled but paid, payment problem, or read-only. */
@Composable
fun SubscriptionBanner(s: SubscriptionUiState, onSubscribe: () -> Unit) {
    val a = s.access
    val text: String
    val fg: Color
    val bg: Color
    when {
        !a.granted -> { text = stringResource(R.string.ps_banner_readonly); fg = Brand.Red; bg = Brand.RedSoft }
        a.reason == AccessReason.TRIAL -> { text = stringResource(R.string.ps_banner_trial, dateOf(a.expiryMs)); fg = Brand.Navy; bg = Brand.BlueSoft }
        a.reason == AccessReason.GRACE_PERIOD -> { text = stringResource(R.string.ps_banner_grace); fg = Color(0xFF7A4300); bg = Brand.OrangeSoft }
        a.reason == AccessReason.CANCELED_ACTIVE_UNTIL_EXPIRY -> { text = stringResource(R.string.ps_banner_canceled, dateOf(a.expiryMs)); fg = Color(0xFF7A4300); bg = Brand.OrangeSoft }
        else -> return
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f).padding(vertical = 8.dp), color = fg, style = MaterialTheme.typography.bodySmall)
        if (!a.granted) TextButton(onClick = onSubscribe) { Text(stringResource(R.string.ps_subscribe)) }
    }
}

@Composable
private fun statusLine(s: SubscriptionUiState): String {
    val a = s.access
    return when {
        a.granted && a.reason == AccessReason.TRIAL -> stringResource(R.string.ps_status_trial)
        a.granted && a.reason == AccessReason.GRACE_PERIOD -> stringResource(R.string.ps_status_grace)
        a.granted && a.reason == AccessReason.CANCELED_ACTIVE_UNTIL_EXPIRY -> stringResource(R.string.ps_status_canceled, dateOf(a.expiryMs))
        a.granted -> stringResource(R.string.ps_status_active)
        else -> whyLocked(s) ?: stringResource(R.string.ps_status_none)
    }
}

/** Settings -> Subscription: status, renewal / end date, Manage subscription (Google Play), Restore purchases. */
@Composable
fun SubscriptionSettings(manager: SubscriptionManager, onManage: () -> Unit, extra: @Composable () -> Unit = {}) {
    val s by manager.state.collectAsStateWithLifecycle()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    ContentColumn {
        SMCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(statusLine(s), style = MaterialTheme.typography.titleMedium, color = if (s.access.granted) Brand.Green else Brand.Red)
                val a = s.access
                if (a.granted && a.expiryMs != null) {
                    val label = when {
                        a.reason == AccessReason.TRIAL -> R.string.ps_trial_ends
                        a.willRenew -> R.string.ps_renews
                        else -> R.string.ps_access_until
                    }
                    KeyValueRow(stringResource(label), dateOf(a.expiryMs))
                }
                s.entitlement?.let { KeyValueRow(stringResource(R.string.ps_last_checked), dateOf(it.verifiedAtMs)) }
            }
        }
        MessageBanner(s, manager::consumeMessage)
        s.offer?.takeIf { !s.access.granted }?.let { OfferDetails(it) }
        SecondaryButton(stringResource(R.string.ps_manage), onManage)
        SecondaryButton(stringResource(R.string.ps_restore), { scope.launchRestore(manager) }, enabled = !s.busy)
        Text(stringResource(R.string.ps_terms_cancel), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
        extra()
    }
}

private fun kotlinx.coroutines.CoroutineScope.launchRestore(m: SubscriptionManager) { this.launch { m.restore() } }

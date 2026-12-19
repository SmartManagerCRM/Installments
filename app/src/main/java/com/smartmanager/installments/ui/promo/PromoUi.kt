package com.smartmanager.installments.ui.promo

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.installments.R
import com.smartmanager.installments.core.access.PromoCountdown
import com.smartmanager.installments.core.access.PromoOffer
import com.smartmanager.installments.data.access.AccessRuntime
import com.smartmanager.installments.data.access.PromoUi
import com.smartmanager.installments.ui.access.openBrowser
import com.smartmanager.installments.ui.components.LocalFmt
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.components.StatusChip
import com.smartmanager.installments.ui.theme.Brand
import com.smartmanager.installments.util.Formatters
import kotlinx.coroutines.delay

/** Remaining milliseconds, recomputed every 30 s from the SERVER expiry and the phone's monotonic clock (changing the phone's date cannot extend an offer). */
@Composable
fun rememberRemainingMs(p: PromoUi): State<Long> = produceState(initialValue = remainingNow(p), p) {
    while (true) { value = remainingNow(p); delay(30_000) }
}

private fun remainingNow(p: PromoUi): Long {
    val st = p.status ?: return 0L
    val o = st.offer ?: return 0L
    return PromoCountdown.remainingMs(o.expiresAtMs, st.serverNowMs, p.fetchedElapsedMs, SystemClock.elapsedRealtime())
}

@Composable
private fun plural(id: Int, n: Int): String = LocalContext.current.resources.getQuantityString(id, n, n)

@Composable
fun remainingText(ms: Long): String {
    val p = PromoCountdown.parts(ms)
    return when {
        p.days > 0 -> stringResource(R.string.promo_days_hours, plural(R.plurals.promo_days, p.days), plural(R.plurals.promo_hours, p.hours))
        p.hours > 0 -> stringResource(R.string.promo_hours_minutes, plural(R.plurals.promo_hours, p.hours), plural(R.plurals.promo_minutes, p.minutes))
        else -> plural(R.plurals.promo_minutes, p.minutes.coerceAtLeast(1)))
    }
}

/** "20%" for a percentage offer, otherwise the amount off the first plan ("$10"). */
private fun offerLabel(o: PromoOffer, fmt: Formatters): String {
    o.percent?.let { return if (it % 1.0 == 0.0) "${it.toInt()}%" else "$it%" }
    val p = o.plans.firstOrNull() ?: return ""
    return fmt.money(p.discountMinor, p.currency)
}

/** Slim, non-intrusive banner on the dashboard while the welcome offer is running. Tapping it re-opens the offer. */
@Composable
fun PromoBanner(access: AccessRuntime) {
    val promo by access.promo.collectAsStateWithLifecycle()
    val offer = promo.offer ?: return
    val remaining by rememberRemainingMs(promo)
    if (remaining <= 0) return
    val fmt = LocalFmt.current
    Row(
        Modifier.fillMaxWidth().background(Brand.OrangeSoft, RoundedCornerShape(14.dp)).padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.promo_banner_title), style = MaterialTheme.typography.labelSmall, color = Brand.Orange, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.promo_banner_text, offerLabel(offer, fmt)), style = MaterialTheme.typography.bodySmall, color = Brand.Navy, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.promo_expires_in, remainingText(remaining)), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
        }
        TextButton(onClick = access::showWelcomeAgain) { Text(stringResource(R.string.promo_claim), color = Brand.Blue, fontWeight = FontWeight.Bold) }
    }
}

/** Welcome offer screen: shown once after the real business trial starts, and again when the banner is tapped. Dismissing it never loses the offer. */
@Composable
fun PromoWelcomeDialog(access: AccessRuntime) {
    val promo by access.promo.collectAsStateWithLifecycle()
    val offer = promo.offer
    if (!promo.showWelcome || offer == null) return
    val remaining by rememberRemainingMs(promo)
    if (remaining <= 0) { access.dismissWelcome(); return }
    val fmt = LocalFmt.current
    val ctx = LocalContext.current
    var selected by remember(offer.entitlementId) { mutableStateOf(offer.plans.firstOrNull()?.planId) }
    val label = offerLabel(offer, fmt)
    Dialog(onDismissRequest = access::dismissWelcome, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 520.dp), shape = RoundedCornerShape(24.dp), color = Brand.Surface) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                StatusChip(stringResource(R.string.promo_banner_title), Brand.Orange, Brand.OrangeSoft)
                Text(stringResource(R.string.promo_welcome_title), style = MaterialTheme.typography.headlineSmall, color = Brand.Navy, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center)
                Text(stringResource(R.string.promo_welcome_sub), color = Brand.Muted, textAlign = TextAlign.Center)
                Text(stringResource(R.string.promo_get_off, label), style = MaterialTheme.typography.titleLarge, color = Brand.Orange, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(stringResource(R.string.promo_subscribe_within, offer.durationHours, label), color = Brand.Navy, textAlign = TextAlign.Center)
                offer.plans.forEach { p ->
                    Row(
                        Modifier.fillMaxWidth().background(if (selected == p.planId) Brand.BlueSoft else Brand.Background, RoundedCornerShape(16.dp)).padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (offer.plans.size > 1) RadioButton(selected = selected == p.planId, onClick = { selected = p.planId })
                        Column(Modifier.weight(1f).padding(start = 4.dp)) {
                            Text(p.name, fontWeight = FontWeight.Bold, color = Brand.Navy)
                            Text(stringResource(R.string.promo_regular_price) + ": " + fmt.money(p.listPriceMinor, p.currency), style = MaterialTheme.typography.bodySmall, color = Brand.Muted, textDecoration = TextDecoration.LineThrough)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(fmt.money(p.finalPriceMinor, p.currency), style = MaterialTheme.typography.titleMedium, color = Brand.Green, fontWeight = FontWeight.ExtraBold)
                            Text("−" + fmt.money(p.discountMinor, p.currency), style = MaterialTheme.typography.bodySmall, color = Brand.Orange)
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().background(Brand.OrangeSoft, RoundedCornerShape(14.dp)).padding(12.dp)) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.promo_expires_in, remainingText(remaining)), fontWeight = FontWeight.Bold, color = Brand.Navy, textAlign = TextAlign.Center)
                        Text(stringResource(R.string.promo_ends_on, fmt.dateTime(offer.expiresAtMs)), style = MaterialTheme.typography.bodySmall, color = Brand.Muted, textAlign = TextAlign.Center)
                    }
                }
                PrimaryButton(stringResource(R.string.promo_subscribe_now, label), {
                    val id = selected ?: offer.plans.firstOrNull()?.planId
                    access.dismissWelcome()
                    if (id != null) access.upgrade(id) { openBrowser(ctx, it) }
                }, orange = true, enabled = offer.plans.isNotEmpty())
                SecondaryButton(stringResource(R.string.promo_continue), access::dismissWelcome)
                Text(stringResource(R.string.promo_trial_note), style = MaterialTheme.typography.bodySmall, color = Brand.Muted, textAlign = TextAlign.Center)
            }
        }
    }
}

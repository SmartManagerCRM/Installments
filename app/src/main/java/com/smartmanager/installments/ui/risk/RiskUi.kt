package com.smartmanager.installments.ui.risk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.installments.R
import com.smartmanager.installments.core.risk.RiskFactor
import com.smartmanager.installments.core.risk.RiskLevel
import com.smartmanager.installments.core.risk.RiskReason
import com.smartmanager.installments.data.risk.RiskResult
import com.smartmanager.installments.ui.components.LocalContainer
import com.smartmanager.installments.ui.components.SMCard
import com.smartmanager.installments.ui.components.StatusChip
import com.smartmanager.installments.ui.theme.Brand

/** Live risk class of every customer (empty until the first computation finishes). */
@Composable
fun rememberRisk(): Map<String, RiskResult> = LocalContainer.current.risk.collectAsStateWithLifecycle().value

@Composable
fun riskLabel(level: RiskLevel): String = stringResource(when (level) { RiskLevel.LOW -> R.string.risk_low; RiskLevel.MEDIUM -> R.string.risk_medium; RiskLevel.HIGH -> R.string.risk_high })

fun riskColors(level: RiskLevel): Pair<Color, Color> = when (level) {
    RiskLevel.LOW -> Brand.Green to Brand.GreenSoft
    RiskLevel.MEDIUM -> Color(0xFF7A4300) to Brand.OrangeSoft
    RiskLevel.HIGH -> Brand.Red to Brand.RedSoft
}

@Composable
fun RiskChip(level: RiskLevel) { val (fg, bg) = riskColors(level); StatusChip(riskLabel(level), fg, bg) }

@Composable
private fun factorText(f: RiskFactor): String = when (f.reason) {
    RiskReason.OVERDUE_NOW -> stringResource(R.string.risk_f_overdue, f.a.toInt(), f.b.toInt())
    RiskReason.MULTIPLE_OVERDUE -> stringResource(R.string.risk_f_multiple, f.a.toInt())
    RiskReason.LATE_PAYMENTS -> stringResource(R.string.risk_f_late, f.a.toInt(), f.b.toInt())
    RiskReason.LONG_DELAYS -> stringResource(R.string.risk_f_delay, f.a.toInt())
    RiskReason.PARTIAL_PAYMENTS -> stringResource(R.string.risk_f_partial, f.a.toInt())
    RiskReason.BROKEN_PROMISES -> stringResource(R.string.risk_f_broken, f.a.toInt(), f.b.toInt())
    RiskReason.ON_TIME_RECORD -> stringResource(R.string.risk_f_ontime, f.a.toInt(), f.b.toInt())
    RiskReason.COMPLETED_CONTRACTS -> stringResource(R.string.risk_f_completed, f.a.toInt())
    RiskReason.NO_HISTORY -> stringResource(R.string.risk_f_none)
}

/** Customer detail: the class, the score and the reasons behind it (nothing is a black box). */
@Composable
fun RiskCard(r: RiskResult) {
    val risk = r.risk
    SMCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.risk_title), style = MaterialTheme.typography.titleMedium, color = Brand.Navy, modifier = Modifier.weight(1f))
                RiskChip(risk.level)
            }
            Text(stringResource(R.string.risk_score, risk.score), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
            if (risk.limitedHistory) Text(stringResource(R.string.risk_limited), style = MaterialTheme.typography.bodySmall, color = Color(0xFF7A4300))
            risk.factors.filter { it.points != 0 || it.reason == RiskReason.NO_HISTORY }.sortedByDescending { it.points }.forEach { f ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (f.points > 0) "▲" else if (f.points < 0) "▼" else "•", color = if (f.points > 0) Brand.Red else if (f.points < 0) Brand.Green else Brand.Muted)
                    Text(factorText(f), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                }
            }
            Text(stringResource(R.string.risk_how), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
        }
    }
}

/** Dashboard: how many customers are in each class. */
@Composable
fun RiskSummaryCard(onOpen: () -> Unit) {
    val all = rememberRisk()
    if (all.isEmpty()) return
    val counts = all.values.groupingBy { it.risk.level }.eachCount()
    SMCard(Modifier.fillMaxWidth(), onClick = onOpen) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.risk_summary_title), style = MaterialTheme.typography.titleMedium, color = Brand.Navy)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(RiskLevel.LOW, RiskLevel.MEDIUM, RiskLevel.HIGH).forEach { l ->
                    val (fg, bg) = riskColors(l)
                    Column(Modifier.weight(1f), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                        Text((counts[l] ?: 0).toString(), style = MaterialTheme.typography.headlineSmall, color = fg, fontWeight = FontWeight.Bold)
                        StatusChip(riskLabel(l), fg, bg)
                    }
                }
            }
        }
    }
}

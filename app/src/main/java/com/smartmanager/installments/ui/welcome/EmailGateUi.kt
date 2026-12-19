package com.smartmanager.installments.ui.welcome

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.installments.R
import com.smartmanager.installments.data.access.EmailGate
import com.smartmanager.installments.data.access.GateError
import com.smartmanager.installments.ui.components.ErrorBanner
import com.smartmanager.installments.ui.components.Field
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SMCard
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.theme.Brand
import kotlinx.coroutines.delay

@Composable
private fun gateErrorText(e: GateError): String = stringResource(
    when (e) {
        GateError.BAD_EMAIL -> R.string.gate_err_email
        GateError.INVALID_CODE -> R.string.gate_err_invalid
        GateError.TOO_SOON -> R.string.gate_err_soon
        GateError.NETWORK -> R.string.gate_err_network
        GateError.UNAVAILABLE -> R.string.gate_err_unavailable
        GateError.OTHER -> R.string.gate_err_other
    },
)

/** Step 1 of the first launch: confirm ownership of an e-mail address with a one-time code (before the demo or the business). */
@Composable
fun EmailGateScreen(gate: EmailGate, onVerified: () -> Unit, onBack: () -> Unit) {
    val s by gate.state.collectAsStateWithLifecycle()
    var email by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var optIn by rememberSaveable { mutableStateOf(false) } // never pre-ticked: promotional e-mails need an explicit yes
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(s.verified) { if (s.verified) onVerified() }
    LaunchedEffect(s.codeSent) { while (s.codeSent) { delay(1000); tick++ } }
    val wait = (gate.resendRemainingMs() / 1000).toInt().also { tick.hashCode() }

    androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = Brand.Background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth()) { TextButton(onClick = onBack) { Text(stringResource(R.string.back)) } }
            Spacer(Modifier.height(8.dp))
            SMCard(Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.gate_title), style = MaterialTheme.typography.titleLarge, color = Brand.Navy, fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.gate_body), color = Brand.Navy)
                    s.error?.let { ErrorBanner(gateErrorText(it)) }
                    if (!s.codeSent) {
                        Field(email, { email = it }, stringResource(R.string.gate_email), keyboard = KeyboardType.Email)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(optIn, { optIn = it })
                            Text(stringResource(R.string.gate_optin), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        }
                        PrimaryButton(stringResource(R.string.gate_send), { gate.requestCode(email) }, enabled = !s.busy && email.contains('@') && email.length >= 5)
                    } else {
                        Text(stringResource(R.string.gate_sent, s.email), color = Brand.Green)
                        Field(code, { code = it.filter { c -> c.isDigit() }.take(6) }, stringResource(R.string.gate_code), keyboard = KeyboardType.NumberPassword)
                        PrimaryButton(stringResource(R.string.gate_verify), { gate.verify(code, optIn) }, enabled = !s.busy && code.length == 6)
                        SecondaryButton(
                            if (wait > 0) stringResource(R.string.gate_resend_in, wait) else stringResource(R.string.gate_resend),
                            { gate.requestCode(s.email) }, enabled = !s.busy && wait == 0,
                        )
                        TextButton(onClick = { code = ""; gate.changeEmail() }) { Text(stringResource(R.string.gate_change_email)) }
                    }
                }
            }
        }
    }
}

/** Step 2: e-mail verified; choose the demo or the real business. */
@Composable
fun ChooseScreen(onDemo: () -> Unit, onBusiness: () -> Unit) {
    androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = Brand.Background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(24.dp))
            Text("✓ " + stringResource(R.string.choose_title), style = MaterialTheme.typography.headlineSmall, color = Brand.Green, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.choose_body), color = Brand.Muted, modifier = Modifier.padding(top = 4.dp, bottom = 20.dp))
            Column(Modifier.widthIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SMCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.welcome_demo_title), style = MaterialTheme.typography.titleLarge, color = Brand.Navy, fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.choose_demo_desc), color = Brand.Navy)
                        PrimaryButton(stringResource(R.string.welcome_demo_btn), onDemo, orange = true, icon = Icons.Filled.PlayArrow)
                    }
                }
                SMCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.choose_business), style = MaterialTheme.typography.titleLarge, color = Brand.Navy, fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.choose_business_desc), color = Brand.Navy)
                        PrimaryButton(stringResource(R.string.choose_business), onBusiness)
                    }
                }
            }
        }
    }
}

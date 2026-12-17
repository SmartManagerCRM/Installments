package com.smartmanager.installments.ui.welcome

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.smartmanager.installments.R
import com.smartmanager.installments.ui.components.ConfirmDialog
import com.smartmanager.installments.ui.components.PrimaryButton
import com.smartmanager.installments.ui.components.SMCard
import com.smartmanager.installments.ui.components.SecondaryButton
import com.smartmanager.installments.ui.components.StatusChip
import com.smartmanager.installments.ui.theme.Brand

/** What the demo's top bar can do. Provided only while the demo shop is shown. */
class DemoActions(val exit: () -> Unit, val startTrial: () -> Unit, val reset: () -> Unit)

val LocalDemoActions = compositionLocalOf<DemoActions?> { null }

/** First screen of a fresh install: look around a fully populated demo shop, or sign in / create the account (existing flow, unchanged). */
@Composable
fun WelcomeScreen(onDemo: () -> Unit, onSignIn: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Brand.Navy, Color0B3F8F, Brand.Background), startY = 0f, endY = 1700f))) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            LanguageBar()
            Spacer(Modifier.height(16.dp))
            Image(painterResource(R.drawable.ic_logo), null, Modifier.size(84.dp))
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall, color = androidx.compose.ui.graphics.Color.White, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Text(stringResource(R.string.welcome_tagline), style = MaterialTheme.typography.titleMedium, color = Brand.Orange, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(28.dp))
            Column(Modifier.widthIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SMCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        StatusChip(stringResource(R.string.welcome_demo_chip), Brand.Orange, Brand.OrangeSoft)
                        Text(stringResource(R.string.welcome_demo_title), style = MaterialTheme.typography.titleLarge, color = Brand.Navy, fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.welcome_demo_desc), color = Brand.Navy)
                        Text(stringResource(R.string.welcome_demo_points), style = MaterialTheme.typography.bodySmall, color = Brand.Muted)
                        PrimaryButton(stringResource(R.string.welcome_demo_btn), onDemo, orange = true, icon = Icons.Filled.PlayArrow)
                    }
                }
                SMCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.welcome_signin_title), style = MaterialTheme.typography.titleLarge, color = Brand.Navy, fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.welcome_signin_desc), color = Brand.Navy)
                        SecondaryButton(stringResource(R.string.welcome_signin_btn), onSignIn)
                    }
                }
            }
        }
    }
}

/** Language choice on the very first screen (Arabic / French / English), same mechanism as Settings → Language. */
@Composable
private fun LanguageBar() {
    val current = com.smartmanager.installments.util.AppLanguage.current()
    val names = listOf("ar" to "العربية", "fr" to "Français", "en" to "English")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        names.forEach { (code, name) ->
            com.smartmanager.installments.ui.components.SMFilterChip(selected = current == code, onClick = {
                androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(androidx.core.os.LocaleListCompat.forLanguageTags(code))
            }) { Text(name) }
        }
    }
}

private val Color0B3F8F = androidx.compose.ui.graphics.Color(0xFF0B3F8F)

/** Slim, always-visible marker that this is the demo shop (never the owner's records), with Reset / Exit and the conversion buttons. */
@Composable
fun DemoBar() {
    val a = LocalDemoActions.current ?: return
    var menu by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().background(Brand.OrangeSoft).padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusChip(stringResource(R.string.demo_mode), androidx.compose.ui.graphics.Color.White, Brand.Orange)
        Text(stringResource(R.string.demo_bar_hint), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFF7A4300), maxLines = 1)
        androidx.compose.material3.TextButton(onClick = a.startTrial) { Text(stringResource(R.string.demo_trial_short), color = Brand.Blue, fontWeight = FontWeight.Bold) }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.demo_menu), tint = Brand.Navy) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.demo_trial_cta)) }, onClick = { menu = false; a.startTrial() })
                DropdownMenuItem(text = { Text(stringResource(R.string.demo_create_cta)) }, onClick = { menu = false; a.startTrial() })
                DropdownMenuItem(text = { Text(stringResource(R.string.demo_reset)) }, onClick = { menu = false; confirmReset = true })
                DropdownMenuItem(text = { Text(stringResource(R.string.demo_exit)) }, onClick = { menu = false; a.exit() })
            }
        }
    }
    if (confirmReset) ConfirmDialog(
        stringResource(R.string.demo_reset), stringResource(R.string.demo_reset_msg), stringResource(R.string.demo_reset),
        destructive = true, onConfirm = { confirmReset = false; a.reset() }, onDismiss = { confirmReset = false },
    )
}

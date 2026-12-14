package com.smartmanager.installments.ui.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.installments.R
import com.smartmanager.installments.core.assistant.AssistantError
import com.smartmanager.installments.data.assistant.AssistantController
import com.smartmanager.installments.data.assistant.UiMsg
import com.smartmanager.installments.ui.components.Field
import com.smartmanager.installments.ui.theme.Brand

/** Floating assistant bubble (bottom corner) + chat sheet. Shown on the main screens only. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssistantBubble(controller: AssistantController, modifier: Modifier = Modifier) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box(
        modifier.size(58.dp).background(Brush.linearGradient(listOf(Color(0xFF3A86F5), Brand.Purple)), CircleShape).clickable { open = true },
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Filled.AutoAwesome, contentDescription = stringResource(R.string.ai_open), tint = Color.White, modifier = Modifier.size(28.dp)) }
    if (open) ModalBottomSheet(onDismissRequest = { open = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Brand.Background) {
        AssistantChat(controller) { open = false }
    }
}

@Composable
private fun errorText(e: AssistantError): String = stringResource(when (e) {
    AssistantError.NETWORK -> R.string.ai_err_network
    AssistantError.DAILY_LIMIT -> R.string.ai_err_limit
    AssistantError.UNAVAILABLE -> R.string.ai_err_unavailable
    AssistantError.NOT_CONFIGURED -> R.string.ai_err_unavailable
    else -> R.string.ai_err_generic
})

@Composable
private fun AssistantChat(c: AssistantController, onClose: () -> Unit) {
    val s by c.state.collectAsStateWithLifecycle()
    val lang = LocalConfiguration.current.locales[0].language.let { if (it in listOf("ar", "fr")) it else "en" }
    var input by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    val ctx = LocalContext.current
    var voiceMissing by remember { mutableStateOf(false) }
    // Voice input uses Android's own speech recogniser screen (free, no extra permission, Arabic / French / English).
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val text = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) input = text // the owner can check or correct it before sending
        }
    }
    val listen = {
        val tag = when (lang) { "ar" -> "ar"; "fr" -> "fr-FR"; else -> "en-US" }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag); putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
            putExtra(RecognizerIntent.EXTRA_PROMPT, ctx.getString(R.string.ai_voice_prompt)); putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try { voiceMissing = false; speech.launch(intent) } catch (e: Exception) { voiceMissing = true }
    }
    LaunchedEffect(s.messages.size, s.busy) { if (s.messages.isNotEmpty()) list.animateScrollToItem(s.messages.size) }

    Column(Modifier.fillMaxWidth().fillMaxHeight(0.92f).imePadding().navigationBarsPadding().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.AutoAwesome, null, tint = Brand.Purple)
            Text(stringResource(R.string.ai_title), style = MaterialTheme.typography.titleLarge, color = Brand.Navy, modifier = Modifier.weight(1f).padding(start = 10.dp))
            if (s.messages.isNotEmpty()) IconButton(onClick = c::clear) { Icon(Icons.Filled.DeleteSweep, stringResource(R.string.ai_clear), tint = Brand.Muted) }
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.cancel), tint = Brand.Muted) }
        }
        if (!s.consented) { Consent(c); return@Column }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (s.messages.isEmpty()) item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.ai_welcome), color = Brand.Navy)
                    Text(stringResource(R.string.ai_try), color = Brand.Muted, style = MaterialTheme.typography.bodySmall)
                    listOf(R.string.ai_q_overdue, R.string.ai_q_summary, R.string.ai_q_week, R.string.ai_q_top).forEach { r ->
                        val q = stringResource(r)
                        Box(Modifier.fillMaxWidth().background(Brand.BlueSoft, RoundedCornerShape(14.dp)).clickable { c.send(q, lang) }.padding(12.dp)) { Text(q, color = Brand.Navy) }
                    }
                }
            }
            items(s.messages) { m -> Bubble(m) }
            if (s.busy) item { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Text("  " + stringResource(R.string.ai_thinking), color = Brand.Muted) } }
            s.error?.let { e -> item { Box(Modifier.fillMaxWidth().background(Brand.RedSoft, RoundedCornerShape(12.dp)).clickable { c.dismissError() }.padding(12.dp)) { Text(errorText(e), color = Brand.Red) } } }
        }
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Field(input, { input = it }, stringResource(R.string.ai_hint), singleLine = false) }
            IconButton(onClick = listen, enabled = !s.busy) { Icon(Icons.Filled.Mic, stringResource(R.string.ai_voice), tint = if (s.busy) Brand.Muted else Brand.Purple) }
            IconButton(onClick = { c.send(input, lang); input = "" }, enabled = input.isNotBlank() && !s.busy) {
                Icon(Icons.AutoMirrored.Filled.Send, stringResource(R.string.ai_send), tint = if (input.isNotBlank() && !s.busy) Brand.Blue else Brand.Muted)
            }
        }
        if (voiceMissing) Text(stringResource(R.string.ai_voice_missing), color = Brand.Red, style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.ai_disclaimer), color = Brand.Muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(bottom = 8.dp))
    }
}

@Composable
private fun Bubble(m: UiMsg) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (m.fromUser) Arrangement.End else Arrangement.Start) {
        Box(
            Modifier.widthIn(max = 520.dp).background(if (m.fromUser) Brand.Blue else Brand.Surface, RoundedCornerShape(18.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
        ) { Text(m.text, color = if (m.fromUser) Color.White else Brand.Navy) }
    }
}

@Composable
private fun Consent(c: AssistantController) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.ai_consent_title), style = MaterialTheme.typography.titleMedium, color = Brand.Navy)
        Text(stringResource(R.string.ai_consent_body), color = Brand.Navy)
        com.smartmanager.installments.ui.components.PrimaryButton(stringResource(R.string.ai_consent_ok), c::consent)
    }
}

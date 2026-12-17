package com.smartmanager.installments.data.assistant

import android.content.Context
import com.smartmanager.installments.core.assistant.AssistantAgent
import com.smartmanager.installments.core.assistant.AssistantApi
import com.smartmanager.installments.core.assistant.AssistantError
import com.smartmanager.installments.core.assistant.ChatMsg
import com.smartmanager.installments.data.access.AccessRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UiMsg(val fromUser: Boolean, val text: String)

data class AssistantUi(
    val messages: List<UiMsg> = emptyList(),
    val busy: Boolean = false,
    val error: AssistantError? = null,
    val consented: Boolean = false,
)

/**
 * Free AI business assistant. Holds the conversation in memory only (nothing is stored on the phone or on the server).
 * Needs the user's one-time consent: questions go to the assistant service, and ONLY the small results of read-only queries
 * the assistant asks the app to run are sent along with them - never the database.
 */
/** Who the assistant service sees: the registered installation (real business) or a throw-away "demo-..." id (demo environment: nothing is registered). */
interface AssistantIdentity {
    fun credentials(): Pair<String, String>
    suspend fun register()
}

class AccessIdentity(private val access: AccessRuntime) : AssistantIdentity {
    override fun credentials() = access.assistantCredentials()
    override suspend fun register() { access.registerNow() }
}

class DemoIdentity(context: Context) : AssistantIdentity {
    private val prefs = context.getSharedPreferences("smi_demo", Context.MODE_PRIVATE)
    private val id: String = prefs.getString("assistant_id", null) ?: ("demo-" + java.util.UUID.randomUUID().toString().replace("-", "")).also { prefs.edit().putString("assistant_id", it).apply() }
    override fun credentials() = id to "demo"
    override suspend fun register() {}
}

class AssistantController(
    context: Context,
    private val api: AssistantApi,
    private val tools: AssistantTools,
    private val identity: AssistantIdentity,
    prefsName: String = "smi_assistant",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(AssistantUi(consented = prefs.getBoolean("consent", false)))
    val state: StateFlow<AssistantUi> = _state.asStateFlow()
    private var history: List<ChatMsg> = emptyList()
    private var job: Job? = null

    fun consent() { prefs.edit().putBoolean("consent", true).apply(); _state.value = _state.value.copy(consented = true) }
    fun revokeConsent() { prefs.edit().putBoolean("consent", false).apply(); clear(); _state.value = _state.value.copy(consented = false) }
    fun dismissError() { _state.value = _state.value.copy(error = null) }

    fun clear() { job?.cancel(); history = emptyList(); _state.value = _state.value.copy(messages = emptyList(), busy = false, error = null) }

    fun send(text: String, language: String) {
        val q = text.trim()
        if (q.isEmpty() || _state.value.busy || !_state.value.consented) return
        _state.value = _state.value.copy(messages = _state.value.messages + UiMsg(true, q), busy = true, error = null)
        job = scope.launch {
            val agent = AssistantAgent(api, tools)
            val (inst, key) = identity.credentials()
            var out = withContext(Dispatchers.IO) { agent.ask(history, q, inst, key, language) }
            if (out.error == AssistantError.UNKNOWN_INSTALLATION) { // first start was offline: register now and retry once
                withContext(Dispatchers.IO) { identity.register() }
                out = withContext(Dispatchers.IO) { agent.ask(history, q, inst, key, language) }
            }
            val answer = out.answer
            if (answer != null) {
                history = out.messages
                _state.value = _state.value.copy(messages = _state.value.messages + UiMsg(false, answer), busy = false)
            } else {
                _state.value = _state.value.copy(busy = false, error = out.error ?: AssistantError.SERVER)
            }
        }
    }
}

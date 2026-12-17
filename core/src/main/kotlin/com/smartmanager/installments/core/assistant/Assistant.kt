package com.smartmanager.installments.core.assistant

import com.smartmanager.installments.core.accounts.HttpTransport
import com.smartmanager.installments.core.accounts.UrlConnectionTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

data class ToolCall(val id: String, val name: String, val argumentsJson: String)

/** role = user | assistant | tool (the "system" prompt lives on the server and cannot be injected by the client). */
data class ChatMsg(val role: String, val content: String, val toolCalls: List<ToolCall> = emptyList(), val toolCallId: String? = null)

/** Runs a read-only tool on the phone. The result string is the ONLY business data that ever leaves the device. */
fun interface ToolExecutor { fun run(name: String, argumentsJson: String): String }

enum class AssistantError { NOT_CONFIGURED, NETWORK, DAILY_LIMIT, UNAVAILABLE, UNAUTHORIZED, UNKNOWN_INSTALLATION, TOO_LARGE, SERVER }

sealed interface AssistantResult<out T> {
    data class Ok<T>(val value: T) : AssistantResult<T>
    data class Err(val error: AssistantError) : AssistantResult<Nothing>
}

class AssistantApi(baseUrl: String, private val http: HttpTransport = UrlConnectionTransport(connectMs = 10_000, readMs = 60_000), private val productId: String = "") {
    private val base = baseUrl.trimEnd('/')
    val configured = base.startsWith("https://") || base.startsWith("http://localhost") || base.startsWith("http://127.0.0.1")

    private fun encode(m: ChatMsg): JsonObject = buildJsonObject {
        put("role", m.role); put("content", m.content)
        m.toolCallId?.let { put("tool_call_id", it) }
        if (m.toolCalls.isNotEmpty()) put("tool_calls", buildJsonArray {
            m.toolCalls.forEach { c -> add(buildJsonObject { put("id", c.id); put("type", "function"); put("function", buildJsonObject { put("name", c.name); put("arguments", c.argumentsJson) }) }) }
        })
    }

    fun chat(installationId: String, deviceKey: String, messages: List<ChatMsg>, language: String): AssistantResult<ChatMsg> {
        if (!configured) return AssistantResult.Err(AssistantError.NOT_CONFIGURED)
        val body = buildJsonObject {
            put("installationId", installationId); put("deviceKey", deviceKey); put("language", language)
            // The demo environment's "demo-..." identity is never registered anywhere (no trial, no user); the server answers it with its own small limits.
            if (installationId.startsWith("demo-")) { put("demo", true); put("productId", productId) }
            put("messages", JsonArray(messages.map(::encode)))
        }
        return try {
            val r = http.send("POST", "$base/v1/assistant/chat", mapOf("content-type" to "application/json"), body.toString())
            val json = runCatching { Json.parseToJsonElement(r.body).jsonObject }.getOrNull()
            if (r.status in 200..299 && json != null) AssistantResult.Ok(decode(json.getValue("message").jsonObject))
            else AssistantResult.Err(when (json?.get("error")?.jsonPrimitive?.contentOrNull) {
                "daily_limit" -> AssistantError.DAILY_LIMIT
                "assistant_unavailable" -> AssistantError.UNAVAILABLE
                "assistant_not_configured" -> AssistantError.NOT_CONFIGURED
                "unauthorized" -> AssistantError.UNAUTHORIZED
                "unknown_installation" -> AssistantError.UNKNOWN_INSTALLATION
                "too_large" -> AssistantError.TOO_LARGE
                else -> AssistantError.SERVER
            })
        } catch (e: Exception) {
            AssistantResult.Err(AssistantError.NETWORK)
        }
    }

    private fun decode(o: JsonObject): ChatMsg {
        val calls = (o["tool_calls"] as? JsonArray)?.map { it.jsonObject }?.map { c ->
            val f = c.getValue("function").jsonObject
            ToolCall(c["id"]?.jsonPrimitive?.contentOrNull ?: "call", f.getValue("name").jsonPrimitive.content, f["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}")
        }.orEmpty()
        return ChatMsg("assistant", (o["content"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull.orEmpty(), calls)
    }
}

data class AgentOutcome(val messages: List<ChatMsg>, val answer: String?, val error: AssistantError? = null)

/**
 * The conversation loop: ask the model; if it wants data, run the tool(s) locally, send back the (small) results, repeat (max [maxSteps]).
 * [history] is the earlier conversation (user/assistant/tool messages). Only what the tools return is ever sent about the business.
 */
class AssistantAgent(private val api: AssistantApi, private val tools: ToolExecutor, private val maxSteps: Int = 5) {
    fun ask(history: List<ChatMsg>, userText: String, installationId: String, deviceKey: String, language: String): AgentOutcome {
        val convo = history.toMutableList().apply { add(ChatMsg("user", userText)) }
        repeat(maxSteps) {
            when (val r = api.chat(installationId, deviceKey, trim(convo), language)) {
                is AssistantResult.Err -> return AgentOutcome(convo, null, r.error)
                is AssistantResult.Ok -> {
                    val m = r.value
                    convo.add(m)
                    if (m.toolCalls.isEmpty()) return AgentOutcome(convo, m.content.ifBlank { null })
                    for (c in m.toolCalls) {
                        val out = try { tools.run(c.name, c.argumentsJson) } catch (e: Exception) { """{"error":"tool failed"}""" }
                        convo.add(ChatMsg("tool", out.take(11_000), toolCallId = c.id))
                    }
                }
            }
        }
        return AgentOutcome(convo, null, AssistantError.SERVER)
    }

    /** Keep requests small: the last 24 messages, never starting with an orphan tool result. */
    private fun trim(all: List<ChatMsg>): List<ChatMsg> {
        var out = if (all.size > 24) all.takeLast(24) else all
        while (out.isNotEmpty() && (out.first().role != "user")) out = out.drop(1)
        return out
    }
}

/** Exact arithmetic for the assistant's `calculate` tool: + - * / ( ) decimals, unary minus, trailing %. No functions, no variables. */
object SafeCalculator {
    fun eval(expression: String): String? = try {
        val p = Parser(expression.replace(",", ".").replace("×", "*").replace("÷", "/").replace(" ", ""))
        val v = p.expr(); if (p.pos != p.s.length) null else v.round(MathContext(20)).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    } catch (e: Exception) { null }

    private class Parser(val s: String) {
        var pos = 0
        fun expr(): BigDecimal { var v = term(); while (pos < s.length && (s[pos] == '+' || s[pos] == '-')) { val op = s[pos++]; val r = term(); v = if (op == '+') v + r else v - r }; return v }
        fun term(): BigDecimal {
            var v = unary()
            while (pos < s.length && (s[pos] == '*' || s[pos] == '/')) { val op = s[pos++]; val r = unary(); v = if (op == '*') v * r else v.divide(r, MathContext(30)) }
            return v
        }
        fun unary(): BigDecimal { if (pos < s.length && s[pos] == '-') { pos++; return unary().negate() }; if (pos < s.length && s[pos] == '+') { pos++; return unary() }; return postfix() }
        fun postfix(): BigDecimal { var v = primary(); while (pos < s.length && s[pos] == '%') { pos++; v = v.divide(BigDecimal(100)) }; return v }
        fun primary(): BigDecimal {
            if (pos < s.length && s[pos] == '(') { pos++; val v = expr(); require(pos < s.length && s[pos] == ')'); pos++; return v }
            val st = pos; while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) pos++
            require(pos > st && pos - st < 40); return BigDecimal(s.substring(st, pos))
        }
    }
}

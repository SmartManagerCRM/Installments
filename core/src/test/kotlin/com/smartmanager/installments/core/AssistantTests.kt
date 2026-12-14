package com.smartmanager.installments.core

import com.smartmanager.installments.core.accounts.HttpTransport
import com.smartmanager.installments.core.assistant.*
import kotlinx.serialization.json.*
import kotlin.test.*

class AssistantTests {
    @Test fun calculatorIsExactAndSafe() {
        assertEquals("0.3", SafeCalculator.eval("0.1+0.2"))
        assertEquals("1950", SafeCalculator.eval("2400-400-50"))
        assertEquals("200", SafeCalculator.eval("(2400-400)/10"))
        assertEquals("15", SafeCalculator.eval("150 * 10%"))
        assertEquals("3.333333", SafeCalculator.eval("10/3"))
        assertEquals("-5", SafeCalculator.eval("-2-3"))
        assertEquals("1234.5", SafeCalculator.eval("1234,5"))
        assertNull(SafeCalculator.eval("1/0")); assertNull(SafeCalculator.eval("2+")); assertNull(SafeCalculator.eval("System.exit(0)")); assertNull(SafeCalculator.eval("1e5")); assertNull(SafeCalculator.eval("((1)"))
    }

    private fun reply(json: String, status: Int = 200) = HttpTransport.Response(status, json)

    @Test fun agentRunsTheToolOnThePhoneAndSendsOnlyItsResult() {
        val seen = mutableListOf<JsonObject>()
        val http = HttpTransport { _, _, _, body ->
            val b = Json.parseToJsonElement(body!!).jsonObject; seen += b
            val msgs = b.getValue("messages").jsonArray
            if (msgs.last().jsonObject.getValue("role").jsonPrimitive.content == "user")
                reply("""{"message":{"role":"assistant","content":"","tool_calls":[{"id":"c1","type":"function","function":{"name":"get_business_summary","arguments":"{}"}}]}}""")
            else reply("""{"message":{"role":"assistant","content":"You have 2 customers.","tool_calls":[]}}""")
        }
        val executed = mutableListOf<String>()
        val agent = AssistantAgent(AssistantApi("https://x.test", http), { name, _ -> executed += name; """{"customers":2}""" })
        val out = agent.ask(emptyList(), "how many customers?", "inst-1", "key-1", "en")
        assertEquals("You have 2 customers.", out.answer); assertNull(out.error)
        assertEquals(listOf("get_business_summary"), executed)
        assertEquals(2, seen.size)
        val second = seen[1].getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "tool"), second.map { it.getValue("role").jsonPrimitive.content })
        assertEquals("c1", second[2].getValue("tool_call_id").jsonPrimitive.content)
        assertEquals("""{"customers":2}""", second[2].getValue("content").jsonPrimitive.content)
        assertTrue(seen.all { it.getValue("installationId").jsonPrimitive.content == "inst-1" && "system" !in it.toString().substringAfter("messages") })
    }

    @Test fun errorsAreMappedAndNeverCrash() {
        fun agent(status: Int, body: String) = AssistantAgent(AssistantApi("https://x.test", { _, _, _, _ -> reply(body, status) }), { _, _ -> "" })
        assertEquals(AssistantError.DAILY_LIMIT, agent(429, """{"error":"daily_limit"}""").ask(emptyList(), "q", "i", "k", "en").error)
        assertEquals(AssistantError.UNAVAILABLE, agent(503, """{"error":"assistant_unavailable"}""").ask(emptyList(), "q", "i", "k", "en").error)
        assertEquals(AssistantError.UNKNOWN_INSTALLATION, agent(404, """{"error":"unknown_installation"}""").ask(emptyList(), "q", "i", "k", "en").error)
        assertEquals(AssistantError.NETWORK, AssistantAgent(AssistantApi("https://x.test", { _, _, _, _ -> throw java.io.IOException() }), { _, _ -> "" }).ask(emptyList(), "q", "i", "k", "en").error)
        assertEquals(AssistantError.NOT_CONFIGURED, AssistantAgent(AssistantApi("", { _, _, _, _ -> reply("{}") }), { _, _ -> "" }).ask(emptyList(), "q", "i", "k", "en").error)
        // a tool that throws is reported to the model, not to the user as a crash
        val loop = AssistantAgent(AssistantApi("https://x.test", { _, _, _, b ->
            if (Json.parseToJsonElement(b!!).jsonObject.getValue("messages").jsonArray.last().jsonObject.getValue("role").jsonPrimitive.content == "tool") reply("""{"message":{"role":"assistant","content":"Sorry, I could not read that."}}""")
            else reply("""{"message":{"role":"assistant","content":"","tool_calls":[{"id":"c","type":"function","function":{"name":"list_overdue","arguments":"{}"}}]}}""")
        }), { _, _ -> error("boom") })
        assertEquals("Sorry, I could not read that.", loop.ask(emptyList(), "q", "i", "k", "en").answer)
        // a model that never stops asking for tools is cut off
        val endless = AssistantAgent(AssistantApi("https://x.test", { _, _, _, _ -> reply("""{"message":{"role":"assistant","content":"","tool_calls":[{"id":"c","type":"function","function":{"name":"list_overdue","arguments":"{}"}}]}}""") }), { _, _ -> "[]" }, maxSteps = 3)
        assertEquals(AssistantError.SERVER, endless.ask(emptyList(), "q", "i", "k", "en").error)
    }
}

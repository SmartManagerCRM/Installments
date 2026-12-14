package com.smartmanager.installments

import com.smartmanager.installments.data.assistant.AssistantTools
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantToolsTests {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test fun summaryOverdueSearchAndCalculateMatchTheLedger() = runBlocking {
        val env = Env()
        val c = env.newCustomer("Ali Ben Salah", "20123456"); env.fridgeContract(c) // 2400 TND, 400 down, 10 x 200 from 2026-04-01
        env.clock.now += 56L * 86_400_000L // 2026-05-10: installments of 1 Apr and 1 May are overdue
        val tools = AssistantTools(env.db, env.clock)

        val sum = obj(tools.run("get_business_summary", "{}"))
        assertEquals("1", sum.getValue("customers").jsonPrimitive.content)
        assertEquals("2", sum.getValue("overdue_installments").jsonPrimitive.content)
        assertEquals("400.000 TND", sum.getValue("overdue_total").jsonObject.getValue("TND").jsonPrimitive.content)
        assertEquals("2,000.000 TND", sum.getValue("outstanding_total").jsonObject.getValue("TND").jsonPrimitive.content)

        val od = obj(tools.run("list_overdue", """{"limit":1}"""))
        assertEquals("2", od.getValue("total_overdue_installments").jsonPrimitive.content)
        val row = od.getValue("rows").jsonArray.single().jsonObject
        assertEquals("Ali Ben Salah", row.getValue("customer").jsonPrimitive.content); assertEquals("39", row.getValue("days_late").jsonPrimitive.content)
        assertTrue(od.containsKey("note"))

        val found = obj(tools.run("search_customers", """{"query":"ali"}""")).getValue("matches").jsonArray.single().jsonObject
        val detail = obj(tools.run("get_customer", """{"customer_id":"${found.getValue("customer_id").jsonPrimitive.content}"}"""))
        assertEquals("400.000 TND", detail.getValue("overdue").jsonObject.getValue("TND").jsonPrimitive.content)

        assertEquals("1950", obj(tools.run("calculate", """{"expression":"2400-400-50"}""")).getValue("result").jsonPrimitive.content)
        assertTrue(obj(tools.run("calculate", """{"expression":"drop table"}""")).containsKey("error"))
        assertTrue(obj(tools.run("nonsense", "{}")).containsKey("error"))
        assertTrue(obj(tools.run("get_customer", """{"customer_id":"nope"}""")).containsKey("error"))
        assertEquals("[]", obj(tools.run("search_customers", """{"query":"zzz"}""")).getValue("matches").jsonArray.toString())
    }
}

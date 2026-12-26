package com.example.dalyoko.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AskUserQuestionToolTest {
    private fun args(count: Int, options: Int, multi: Boolean = false): String {
        val qs = (1..count).joinToString(",") { i ->
            val opts = (1..options).joinToString(",") { j -> """{"label":"L${i}_$j","description":"d"}""" }
            """{"question":"Q$i?","header":"H$i","multiSelect":$multi,"options":[$opts]}"""
        }
        return """{"questions":[$qs]}"""
    }

    @Test
    fun validBoundariesParse() {
        assertEquals(1, AskQuestionCodec.parse(args(1, 2)).size)
        assertEquals(4, AskQuestionCodec.parse(args(4, 4, multi = true)).size)
        assertTrue(AskQuestionCodec.parse(args(1, 2)).first().multiSelect.not())
        val strBool = AskQuestionCodec.parse("""{"questions":[{"question":"Q","multiSelect":"true","options":[{"label":"a"},{"label":"b"}]}]}""")
        assertEquals(true, strBool.first().multiSelect)
    }

    @Test
    fun invalidInputsRejected() {
        val cases = listOf(
            args(0, 2),
            args(5, 2),
            args(1, 1),
            args(1, 5),
            """{"questions":[{"question":"Q","options":[{"label":"dup"},{"label":"dup"}]}]}""",
            """{"questions":[{"question":"   ","options":[{"label":"a"},{"label":"b"}]}]}""",
            """{"questions":[{"question":"${"x".repeat(501)}","options":[{"label":"a"},{"label":"b"}]}]}""",
            """{"questions":[{"question":"Q","options":[{"label":"${"l".repeat(81)}"},{"label":"b"}]}]}""",
            "not-json",
        )
        cases.forEach { raw -> assertThrows(Exception::class.java) { AskQuestionCodec.parse(raw) } }
    }

    @Test
    fun deliverConsumedOnceAndMissingDeliveryFails() = runBlocking {
        val tool = AskUserQuestionTool()
        assertEquals(ToolRisk.CONTROL, tool.spec.risk)
        try {
            tool.execute(args(1, 2))
            throw AssertionError("expected failure without delivery")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.isNotBlank())
        }
        tool.deliver("""{"ok":1}""")
        assertEquals("""{"ok":1}""", tool.execute(args(1, 2)))
        try {
            tool.execute(args(1, 2))
            throw AssertionError("expected second execute to fail")
        } catch (e: IllegalStateException) {
            assertTrue(true)
        }
        val built = AskQuestionCodec.buildResultJson(listOf(AskAnswer("Q", listOf("A"), "extra")))
        val parsed = Json.parseToJsonElement(built).jsonObject["answers"]!!.jsonArray.first().jsonObject
        assertEquals("Q", parsed["question"]?.jsonPrimitive?.content)
        assertEquals("extra", parsed["custom"]?.jsonPrimitive?.content)
    }
}

package com.example.dalyoko.harness

import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.WireDialect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class R7Review7ProtocolSchemaRedJvmTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun validate(schemaJson: String, argsJson: String): String? {
        val call = ToolCall("c1", "test_tool", argsJson)
        val spec = ToolSpec("test_tool", "desc", schemaJson)
        return validateToolCallArguments(call, spec)
    }

    @Test
    fun t74_singleUnfinishedSlotMustReceiveAnonymousContinuationWhenLastTouchedCompleted() {
        val sse = listOf(
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_0","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"doc"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_1","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"other\"}"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"function":{"arguments":"s\"}"}}]},"finish_reason":null}]}""",
            """data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n") + "\n\n"

        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
            val api = DeepSeekApi(OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, null)
            val provider = DeepSeekModelProvider(api, "sk-offline", "deepseek-chat")
            var resp: ModelResponse? = null
            var thrown: Throwable? = null
            try {
                resp = runBlocking {
                    provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "hi")), emptyList()), onDelta = {})
                }
            } catch (t: Throwable) {
                thrown = t
            }
            val ok = if (thrown != null) {
                true
            } else {
                val r = resp
                val paths = r?.toolCalls.orEmpty().map { tc ->
                    runCatching { json.parseToJsonElement(tc.argumentsJson).jsonObject["path"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                }
                r != null && r.toolCalls.size == 2 && r.toolCalls.all { it.argumentsError == null } && paths.toSet() == setOf("docs", "other")
            }
            assertTrue("T74: 唯一未完成槽位与最近触及已完成槽位不同时，匿名续片必须正确续接唯一未完成槽位（或整批明确拒绝），不得串接到已完成槽位（thrown=$thrown, resp=$resp）", ok)
        } finally {
            server.shutdown()
        }
        Unit
    }

    @Test
    fun t75_01_requiredNullableExplicitNullAllowed() {
        val err = validate("""{"type":"object","required":["note"],"properties":{"note":{"type":["string","null"]}}}""", """{"note":null}""")
        assertTrue("required + nullable 字段显式传 null 应允许，实际返回错误=$err", err == null)
    }

    @Test
    fun t75_03_typeNullRejectsNonNullString() {
        val err = validate("""{"type":"object","properties":{"note":{"type":"null"}}}""", """{"note":"unexpected"}""")
        assertTrue("type=null 字段传普通字符串必须拒绝，实际返回=$err", err != null)
    }

    @Test
    fun t75_04_maxLengthOneAllowsSingleUnicodeCodePointEmoji() {
        val emoji = String(Character.toChars(0x1F600))
        val err = validate("""{"type":"object","properties":{"note":{"type":"string","maxLength":1}}}""", """{"note":${JsonPrimitive(emoji)}}""")
        assertTrue("maxLength=1 应允许单个 Unicode 字符（emoji 码点数为 1），实际返回错误=$err", err == null)
    }

    @Test
    fun t75_05_topLevelAdditionalPropertiesSchemaWithoutPropertiesChecked() {
        val err = validate("""{"type":"object","additionalProperties":{"type":"integer"}}""", """{"extra":"not-an-int"}""")
        assertTrue("顶层无 properties 但有 additionalProperties 子 schema 时非整数额外字段必须拒绝，实际返回=$err", err != null)
    }

    @Test
    fun t75_06_nestedObjectAdditionalPropertiesSchemaChecked() {
        val err = validate(
            """{"type":"object","properties":{"cfg":{"type":"object","additionalProperties":{"type":"integer"}}}}""",
            """{"cfg":{"extra":"bad-string"}}""",
        )
        assertTrue("嵌套对象 additionalProperties 为 {type:integer} 时字符串额外字段必须拒绝，实际返回=$err", err != null)
    }

    @Test
    fun t75_07_corruptedSchemaJsonFailsClosed() {
        val err = validate("""{not-valid-json-schema""", """{"a":1}""")
        assertTrue("schema 自身 JSON 损坏必须拒绝执行（fail-closed），实际返回=$err", err != null)
    }

    @Test
    fun t75_08_integerMaximumComparedExactlyBeyondDoublePrecision() {
        val err = validate(
            """{"type":"object","properties":{"n":{"type":"integer","maximum":9007199254740992}}}""",
            """{"n":9007199254740993}""",
        )
        assertTrue("整数 9007199254740993 大于上限 9007199254740992 必须拒绝（不得因 Double 精度塌缩放行），实际返回=$err", err != null)
    }
}

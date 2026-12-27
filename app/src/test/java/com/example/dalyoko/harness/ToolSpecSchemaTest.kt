package com.example.dalyoko.harness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ToolSpecSchemaTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun allProductionToolSpecs(): List<ToolSpec> {
        val subagent = SubagentTaskTool(
            providerFactory = { error("not used") },
            childTools = emptyList(),
        )
        return (ToolCatalog.tools + subagent).map { it.spec }
    }

    @Test
    fun allProductionToolSchemasAreValidJsonObjects() {
        val specs = allProductionToolSpecs()
        assertFalse(specs.isEmpty())
        for (spec in specs) {
            val parsed = try {
                json.parseToJsonElement(spec.parametersJson).jsonObject
            } catch (e: Exception) {
                throw AssertionError("Tool '${spec.name}' has invalid parametersJson: ${e.message}", e)
            }
            assertEquals("object", parsed["type"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun askUserQuestionSchemaMatchesCodecRules() {
        val spec = AskUserQuestionTool().spec
        val root = json.parseToJsonElement(spec.parametersJson).jsonObject
        val questions = root.jsonObjectGet("properties").jsonObjectGet("questions")
        assertEquals("array", questions["type"]?.jsonPrimitive?.content)
        assertEquals("1", questions["minItems"]?.jsonPrimitive?.content)
        assertEquals("4", questions["maxItems"]?.jsonPrimitive?.content)
        val questionItem = questions.jsonObjectGet("items")
        val qProps = questionItem.jsonObjectGet("properties")
        val options = qProps.jsonObjectGet("options")
        assertEquals("2", options["minItems"]?.jsonPrimitive?.content)
        assertEquals("4", options["maxItems"]?.jsonPrimitive?.content)
        val optItem = options.jsonObjectGet("items")
        val optProps = optItem.jsonObjectGet("properties")
        assertEquals("string", optProps.jsonObjectGet("label")["type"]?.jsonPrimitive?.content)
        assertEquals("string", optProps.jsonObjectGet("description")["type"]?.jsonPrimitive?.content)
        assertEquals("boolean", qProps.jsonObjectGet("multiSelect")["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun toolArgumentsErrorDoesNotEmbedRawInputSnippet() {
        val failure = try {
            ToolArguments.parseObject("""{"secret_field":"sk-live-secret-value" """)
            error("expected failure")
        } catch (e: IllegalArgumentException) {
            e
        }
        val msg = failure.message.orEmpty()
        assertFalse(msg.contains("JSON input:"))
        assertFalse(msg.contains("sk-live-secret-value"))
    }

    private fun kotlinx.serialization.json.JsonObject.jsonObjectGet(key: String) =
        this.getValue(key).jsonObject
}

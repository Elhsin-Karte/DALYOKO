package com.example.dalyoko.harness

import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class AskOption(val label: String, val description: String = "")

@Serializable
data class AskQuestion(
    val question: String,
    val header: String = "",
    val multiSelect: Boolean = false,
    val options: List<AskOption>,
)

@Serializable
data class AskAnswer(
    val question: String,
    val selected: List<String>,
    val custom: String = "",
)

@Serializable
private data class AskAnswersPayload(val answers: List<AskAnswer>)

object AskQuestionCodec {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(argumentsJson: String): List<AskQuestion> {
        val root = json.parseToJsonElement(argumentsJson).jsonObject
        val arr = root["questions"]?.jsonArray ?: throw IllegalArgumentException("缺少 questions 字段")
        require(arr.size in 1..4) { "问题数量必须在 1 到 4 之间" }
        return arr.map { element ->
            val obj = element.jsonObject
            val question = obj["question"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            require(question.isNotEmpty() && question.length <= 500) { "题干长度必须在 1 到 500 字之间" }
            val header = obj["header"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().take(40)
            val multi = obj["multiSelect"]?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() } ?: false
            val optsArr = obj["options"]?.jsonArray ?: throw IllegalArgumentException("缺少 options 字段")
            val options = optsArr.map { optEl ->
                val optObj = optEl.jsonObject
                val label = optObj["label"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val desc = optObj["description"]?.jsonPrimitive?.contentOrNull.orEmpty().take(200)
                require(label.isNotEmpty() && label.length <= 80) { "选项标签长度必须在 1 到 80 字之间" }
                AskOption(label, desc)
            }
            require(options.size in 2..4) { "每题选项数量必须在 2 到 4 之间" }
            require(options.map { it.label }.toSet().size == options.size) { "同一题的选项标签不能重复" }
            AskQuestion(question, header, multi, options)
        }
    }

    fun buildResultJson(answers: List<AskAnswer>): String = json.encodeToString(AskAnswersPayload(answers))
}

class AskUserQuestionTool : Tool {
    private val slot = AtomicReference<String?>(null)

    override val spec: ToolSpec = ToolSpec(
        name = TOOL_NAME,
        description = "向用户提出 1 到 4 个结构化选择题（单选或多选），获取用户确认后再继续执行。",
        parametersJson = """
            {
              "type": "object",
              "required": ["questions"],
              "properties": {
                "questions": {
                  "type": "array",
                  "minItems": 1,
                  "maxItems": 4,
                  "items": {
                    "type": "object",
                    "required": ["question", "options"],
                    "properties": {
                      "question": {"type": "string"},
                      "header": {"type": "string"},
                      "multiSelect": {"type": "boolean"},
                      "options": {
                        "type": "array",
                        "minItems": 2,
                        "maxItems": 4,
                        "items": {
                          "type": "object",
                          "required": ["label"],
                          "properties": {
                            "label": {"type": "string"},
                            "description": {"type": "string"}
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent(),
        risk = ToolRisk.CONTROL,
    )

    internal fun deliver(json: String) {
        slot.set(json)
    }

    override suspend fun execute(argumentsJson: String): String {
        AskQuestionCodec.parse(argumentsJson)
        return slot.getAndSet(null) ?: throw IllegalStateException("未收到用户提交的提问回答")
    }

    companion object {
        const val TOOL_NAME = "ask_user_question"
        const val DECLINED_TOOL_RESULT =
            "ERROR: User declined or skipped the question. Do NOT call ask_user_question again in this turn. " +
                "Proceed directly with your best answer using available context (briefly state assumptions if needed) and finish."
    }
}

package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.decodeToolCalls
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

enum class TodoStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED;

    companion object {
        fun fromWire(value: String): TodoStatus = when (value.trim().lowercase()) {
            "pending" -> PENDING
            "in_progress" -> IN_PROGRESS
            "completed" -> COMPLETED
            else -> throw IllegalArgumentException("无效的任务状态：$value（仅支持 pending / in_progress / completed）")
        }

        fun wire(status: TodoStatus): String = when (status) {
            PENDING -> "pending"
            IN_PROGRESS -> "in_progress"
            COMPLETED -> "completed"
        }
    }
}

data class TodoItem(
    val content: String,
    val status: TodoStatus,
    val activeForm: String = "",
)

object TodoPlanCodec {
    const val MAX_ITEMS = 30
    const val MAX_CONTENT_LENGTH = 200

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(argumentsJson: String): List<TodoItem> {
        val root = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }
            .getOrElse { throw IllegalArgumentException("todo_write 参数必须是 JSON 对象") }
        val array = (root["todos"] as? kotlinx.serialization.json.JsonArray)
            ?: (root["items"] as? kotlinx.serialization.json.JsonArray)
            ?: (root["plan"] as? kotlinx.serialization.json.JsonArray)
            ?: throw IllegalArgumentException("todo_write 缺少 todos 数组")
        require(array.size <= MAX_ITEMS) { "任务步骤最多 $MAX_ITEMS 条" }
        val items = array.mapIndexed { index, element ->
            val obj = element as? JsonObject ?: throw IllegalArgumentException("第 ${index + 1} 条任务必须是对象")
            val content = (obj["content"]?.jsonPrimitive?.contentOrNull
                ?: obj["step"]?.jsonPrimitive?.contentOrNull).orEmpty().trim()
            require(content.isNotBlank()) { "第 ${index + 1} 条任务 content 不能为空" }
            val statusText = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
            TodoItem(
                content = content.take(MAX_CONTENT_LENGTH),
                status = TodoStatus.fromWire(statusText),
                activeForm = obj["activeForm"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().take(MAX_CONTENT_LENGTH),
            )
        }
        require(items.count { it.status == TodoStatus.IN_PROGRESS } <= 1) {
            "同一时间最多只能有一个 in_progress 任务步骤，请先把其他进行中的步骤改为 pending 或 completed"
        }
        return items
    }

    fun formatForModel(items: List<TodoItem>): String {
        val done = items.count { it.status == TodoStatus.COMPLETED }
        val sb = StringBuilder("Todo list updated ($done/${items.size} completed):")
        items.forEach { item ->
            val mark = when (item.status) {
                TodoStatus.COMPLETED -> "x"
                TodoStatus.IN_PROGRESS -> ">"
                TodoStatus.PENDING -> " "
            }
            sb.append("\n[$mark] ${item.content}")
        }
        if (items.isNotEmpty() && items.all { it.status == TodoStatus.COMPLETED }) {
            sb.append("\nAll planned steps are complete. Summarize the results and stop; do not continue executing completed steps.")
        } else if (items.isEmpty()) {
            sb.append("\nTodo list is empty. Create new steps with todo_write only if needed; otherwise answer the user directly.")
        } else {
            sb.append("\nContinue executing the remaining steps; call todo_write again whenever a step finishes or the plan changes.")
        }
        return sb.toString()
    }

    fun latestFromPath(path: List<MessageEntity>): List<TodoItem> {
        for (index in path.indices.reversed()) {
            val msg = path[index]
            if (msg.role != MessageRoles.ASSISTANT) continue
            val calls = decodeToolCalls(msg.toolCallsJson).filter {
                it.name == TodoWriteTool.TOOL_NAME
            }
            if (calls.isEmpty()) continue
            // Pair each call with its own non-error result in the contiguous TOOL run directly after
            // this assistant message (same boundary as Timeline); a global toolCallId set misattributes
            // earlier unrelated successes to later denied/failed calls when ids are reused.
            val followingResults = HashMap<String, String>()
            var cursor = index + 1
            while (cursor < path.size && path[cursor].role == MessageRoles.TOOL) {
                val toolRow = path[cursor]
                val tcId = toolRow.toolCallId
                if (tcId != null && tcId !in followingResults) followingResults[tcId] = toolRow.content
                cursor++
            }
            val succeededCalls = calls.filter { call ->
                val content = followingResults[call.id]
                content != null && !content.startsWith("ERROR:")
            }
            if (succeededCalls.isNotEmpty()) {
                return runCatching { parse(succeededCalls.last().argumentsJson) }.getOrDefault(emptyList())
            }
        }
        return emptyList()
    }
}

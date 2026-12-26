package com.example.dalyoko.data.export

import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.decodeToolCalls
import com.example.dalyoko.data.local.listLeafSummaries
import com.example.dalyoko.data.local.parseUsageTokens
import com.example.dalyoko.data.local.reconstructBranchPath
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure Kotlin Markdown exporter for local branch archives. No Android framework dependency.
 */
object ConversationExporter {

    /**
     * Builds a fenced code block whose backtick run is strictly longer than the longest
     * backtick run inside [content] (minimum 3). A trailing space follows the language tag
     * so longer fences and info strings never merge ambiguously.
     */
    fun markdownCodeFence(content: String, language: String = ""): String {
        var longest = 0
        var run = 0
        for (ch in content) {
            if (ch == '`') {
                run++
                if (run > longest) longest = run
            } else {
                run = 0
            }
        }
        val fence = "`".repeat(maxOf(3, longest + 1))
        val info = if (language.isBlank()) "" else "$language "
        return "$fence$info\n$content\n$fence"
    }

    private fun formatTimestamp(millis: Long): String = runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(millis))
    }.getOrDefault(millis.toString())

    private fun buildHeader(
        conversation: ConversationEntity?,
        model: String,
        messageCount: Int,
        branchCount: Int,
        exportedAtMillis: Long,
    ): String {
        val title = conversation?.title?.takeIf { it.isNotBlank() } ?: "未命名会话"
        return buildString {
            appendLine("# $title")
            appendLine()
            appendLine("> 来源：DALЁKO 本地分支档案导出")
            appendLine("> ")
            appendLine("> 导出时间：${formatTimestamp(exportedAtMillis)}")
            appendLine("> 模型：$model")
            appendLine("> 消息数：$messageCount · 分支数：$branchCount")
            appendLine()
        }
    }

    private fun resolveModel(conversation: ConversationEntity?, messages: List<MessageEntity>): String =
        conversation?.modelId?.takeIf { it.isNotBlank() }
            ?: messages.lastOrNull { !it.model.isNullOrBlank() }?.model
            ?: "未知模型"

    private fun renderMessages(
        messages: List<MessageEntity>,
        includeReasoning: Boolean,
        includeTools: Boolean,
    ): String = buildString {
        for (m in messages) {
            if (m.status == "STREAMING") continue
            when (m.role) {
                MessageRoles.USER -> {
                    appendLine("## 用户")
                    appendLine()
                    if (m.content.isNotBlank()) {
                        appendLine(m.content)
                        appendLine()
                    }
                }

                MessageRoles.ASSISTANT -> {
                    appendLine("## 助手")
                    appendLine()
                    if (includeReasoning && !m.reasoningContent.isNullOrBlank()) {
                        appendLine("<details>")
                        appendLine("<summary>思考过程</summary>")
                        appendLine()
                        appendLine(m.reasoningContent)
                        appendLine()
                        appendLine("</details>")
                        appendLine()
                    }
                    if (m.content.isNotBlank()) {
                        // Preserve raw Markdown and LaTeX ($...$ / $$...$$) verbatim.
                        appendLine(m.content)
                        appendLine()
                    }
                    if (includeTools) {
                        val calls = runCatching { decodeToolCalls(m.toolCallsJson) }.getOrDefault(emptyList())
                        for (call in calls) {
                            val safeName = call.name.replace("`", "'")
                            appendLine("调用工具：`$safeName`")
                            appendLine()
                            appendLine(markdownCodeFence(call.argumentsJson, "json"))
                            appendLine()
                        }
                    }
                    val (prompt, completion) = parseUsageTokens(m.usageJson)
                    if (prompt != null || completion != null) {
                        appendLine("> Token 用量：prompt ${prompt ?: 0} · completion ${completion ?: 0}")
                        appendLine()
                    }
                }

                MessageRoles.TOOL -> {
                    if (includeTools) {
                        val tag = m.toolCallId?.takeIf { it.isNotBlank() } ?: "结果"
                        appendLine("<details>")
                        appendLine("<summary>工具返回 · $tag</summary>")
                        appendLine()
                        appendLine(markdownCodeFence(m.content, "text"))
                        appendLine()
                        appendLine("</details>")
                        appendLine()
                    }
                }

                else -> {
                    if (m.content.isNotBlank()) {
                        appendLine("## ${m.role}")
                        appendLine()
                        appendLine(m.content)
                        appendLine()
                    }
                }
            }
        }
    }

    fun exportBranch(
        conversation: ConversationEntity?,
        allMessages: List<MessageEntity>,
        leafId: String?,
        includeReasoning: Boolean = true,
        includeTools: Boolean = true,
        exportedAtMillis: Long = System.currentTimeMillis(),
    ): String {
        val effectiveLeafId = leafId ?: conversation?.currentLeafId
        val path = reconstructBranchPath(allMessages, effectiveLeafId)
            .filter { it.status != "STREAMING" }
        val branchCount = listLeafSummaries(allMessages, conversation?.currentLeafId).size
            .coerceAtLeast(if (path.isEmpty()) 0 else 1)
        val out = StringBuilder(
            buildHeader(
                conversation = conversation,
                model = resolveModel(conversation, path),
                messageCount = path.size,
                branchCount = branchCount,
                exportedAtMillis = exportedAtMillis,
            ),
        )
        if (path.isEmpty()) {
            out.appendLine("> 当前分支暂无消息记录。")
        } else {
            out.append(renderMessages(path, includeReasoning, includeTools))
        }
        return out.toString()
    }

    fun exportAllBranches(
        conversation: ConversationEntity?,
        allMessages: List<MessageEntity>,
        includeReasoning: Boolean = true,
        includeTools: Boolean = true,
        exportedAtMillis: Long = System.currentTimeMillis(),
    ): String {
        val summaries = listLeafSummaries(allMessages, conversation?.currentLeafId)
        val totalMessages = allMessages.count { it.status != "STREAMING" }
        val out = StringBuilder(
            buildHeader(
                conversation = conversation,
                model = resolveModel(conversation, allMessages),
                messageCount = totalMessages,
                branchCount = summaries.size,
                exportedAtMillis = exportedAtMillis,
            ),
        )
        if (summaries.isEmpty()) {
            out.appendLine("> 暂无分支消息记录。")
            return out.toString()
        }
        val total = summaries.size
        summaries.forEachIndexed { index, summary ->
            val activeTag = if (summary.isCurrent) " · 当前活跃分支" else ""
            out.appendLine("---")
            out.appendLine()
            out.appendLine(
                "# 分支 ${index + 1} / $total（叶节点 ${summary.leafId.take(8)} · 共 ${summary.messageCount} 条消息$activeTag）",
            )
            out.appendLine()
            val path = reconstructBranchPath(allMessages, summary.leafId)
                .filter { it.status != "STREAMING" }
            out.append(renderMessages(path, includeReasoning, includeTools))
        }
        return out.toString()
    }
}

package com.example.dalyoko.ui.chat

import com.example.dalyoko.data.local.ApprovalEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.encodeToolCalls
import com.example.dalyoko.harness.TerminalRunTool
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.siteOf
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineApprovalScopeRedTest {
    private fun urlArgs(url: String): String = buildJsonObject { put("url", url) }.toString()

    private fun msg(
        id: String,
        role: String,
        content: String = "",
        parentId: String? = null,
        runId: String? = "R1",
        toolCalls: List<ToolCall> = emptyList(),
        toolCallId: String? = null,
        createdAt: Long = 1L,
    ): MessageEntity = MessageEntity(
        id = id,
        conversationId = "conv1",
        parentId = parentId,
        role = role,
        content = content,
        toolCallsJson = encodeToolCalls(toolCalls),
        toolCallId = toolCallId,
        runId = runId,
        createdAt = createdAt,
    )

    private fun appr(
        id: String,
        runId: String,
        toolName: String,
        argumentsJson: String,
        decision: String,
        scope: String,
        messageId: String? = null,
        createdAt: Long = 10L,
    ): ApprovalEntity = ApprovalEntity(
        id = id,
        runId = runId,
        conversationId = "conv1",
        messageId = messageId,
        toolName = toolName,
        argumentsJson = argumentsJson,
        decision = decision,
        scope = scope,
        createdAt = createdAt,
    )

    @Test
    fun c27SiteAllowConversationBadgeOnlyMatchesApprovedSite() {
        val urlAJson = urlArgs("https://allowed.example.com/page")
        val urlBJson = urlArgs("https://other.example.org/private")
        val siteA = siteOf(urlAJson)!!
        val callA = ToolCall("call-a", "web_fetch", urlAJson)
        val callB = ToolCall("call-b", "web_fetch", urlBJson)
        val a1 = msg("m-a1", MessageRoles.ASSISTANT, parentId = "u1", runId = "run-1", toolCalls = listOf(callA), createdAt = 1L)
        val t1 = msg("t-a1", MessageRoles.TOOL, "content A", parentId = "m-a1", runId = "run-1", toolCallId = "call-a", createdAt = 2L)
        val a2 = msg("m-a2", MessageRoles.ASSISTANT, parentId = "t-a1", runId = "run-2", toolCalls = listOf(callB), createdAt = 3L)
        val t2 = msg("t-a2", MessageRoles.TOOL, "content B", parentId = "m-a2", runId = "run-2", toolCallId = "call-b", createdAt = 4L)
        val wl = appr("wl", "run-1", "web_fetch", urlAJson, "ALLOW_CONVERSATION", "SITE:" + siteA)
        val path = listOf(a1, t1, a2, t2)

        val assistants = buildTimelineItems(path, path, listOf(wl)).filterIsInstance<TimelineItem.Assistant>()
        assertEquals(2, assistants.size)
        assertTrue(
            "同站点已存在匹配的 SITE: 白名单行时 conversationApproved 应保持 true",
            assistants[0].toolCalls[0].conversationApproved,
        )
        assertFalse(
            "只授予了 A 站的白名单时，B 站 web_fetch 在运行时会重新弹窗，UI 不得标记为已获本对话站点授权",
            assistants[1].toolCalls[0].conversationApproved,
        )
    }

    @Test
    fun c27ApprovalRowForOtherArgumentsNeverAttachedToDifferentArgsCall() {
        val args1 = urlArgs("https://example.com/one")
        val args2 = urlArgs("https://example.com/two")
        val args3 = urlArgs("https://example.com/three")
        val call1 = ToolCall("c1", "web_fetch", args1)
        val call2 = ToolCall("c2", "web_fetch", args2)
        val a1 = msg("m-a1", MessageRoles.ASSISTANT, runId = "R1", toolCalls = listOf(call1, call2), createdAt = 1L)
        val t2 = msg("t-two", MessageRoles.TOOL, "result two", parentId = "m-a1", runId = "R1", toolCallId = "c2", createdAt = 2L)
        val ap1 = appr("ap1", "R1", "web_fetch", args1, "DENY", "ONCE")
        val apOther = appr("ap-other", "R1", "web_fetch", args3, "ALLOW_ONCE", "ONCE")

        val items = buildTimelineItems(listOf(a1, t2), listOf(a1, t2), listOf(ap1, apOther))
        val assistant = items.filterIsInstance<TimelineItem.Assistant>().single()
        assertEquals(2, assistant.toolCalls.size)
        assertEquals("ap1", assistant.toolCalls[0].approval?.id)
        assertEquals("t-two", assistant.toolCalls[1].result?.id)
        assertNull(
            "没有任何 approval 行的 argumentsJson 与本次调用一致时，不得把其它 URL 参数的审批行挂到本调用",
            assistant.toolCalls[1].approval,
        )
    }

    @Test
    fun c27NonNetworkAllowConversationRowNotTreatedAsRuntimeAutoApproval() {
        val termArgs = buildJsonObject { put("command", "ls") }.toString()
        val termToolName = TerminalRunTool.TOOL_NAME
        val callTerm = ToolCall("ct1", termToolName, termArgs)
        val a1 = msg("m-term", MessageRoles.ASSISTANT, runId = "run-term", toolCalls = listOf(callTerm))
        val u1 = msg("u1", MessageRoles.USER, "run it", runId = null, createdAt = 0L)
        val path = listOf(u1, a1)
        val apTerm = appr("ap-term", "run-old", termToolName, termArgs, "ALLOW_CONVERSATION", "CONVERSATION")

        val assistantTerm = buildTimelineItems(path, path, listOf(apTerm))
            .filterIsInstance<TimelineItem.Assistant>().single()
        assertNull(assistantTerm.toolCalls[0].approval)
        assertFalse(
            "运行时对非 NETWORK 工具不会按 ALLOW_CONVERSATION 自动放行，UI 不得标记 conversationApproved",
            assistantTerm.toolCalls[0].conversationApproved,
        )

        val urlXJson = urlArgs("https://scope.example.com/x")
        val webArgsCall = ToolCall("cw1", "web_fetch", urlXJson)
        val aWeb = msg("m-web", MessageRoles.ASSISTANT, runId = "run-web", toolCalls = listOf(webArgsCall))
        val apWrongScope = appr("ap-ws", "run-old", "web_fetch", urlXJson, "ALLOW_CONVERSATION", "ONCE")
        val assistantWeb = buildTimelineItems(listOf(aWeb), listOf(aWeb), listOf(apWrongScope))
            .filterIsInstance<TimelineItem.Assistant>().single()
        assertNull(assistantWeb.toolCalls[0].approval)
        assertFalse(
            "scope 不是 SITE:<当前站点> 的 ALLOW_CONVERSATION 行不会被运行时自动放行采纳",
            assistantWeb.toolCalls[0].conversationApproved,
        )
    }

    @Test
    fun c27ExactApprovalAndToolResultPairingAndContinuePositiveControl() {
        val readArgs = buildJsonObject { put("path", "a.txt") }.toString()
        val callRead = ToolCall("c-read", "files_read", readArgs)
        val u1 = msg("u1", MessageRoles.USER, "读取文件", runId = null, createdAt = 1L)
        val a1 = msg("m-a1", MessageRoles.ASSISTANT, parentId = "u1", runId = "R1", toolCalls = listOf(callRead), createdAt = 2L)
        val t1 = msg("t-1", MessageRoles.TOOL, "file body", parentId = "m-a1", runId = "R1", toolCallId = "c-read", createdAt = 3L)
        val a2 = msg("m-a2", MessageRoles.ASSISTANT, "最终答复", parentId = "t-1", runId = "R1", createdAt = 4L)
        val apRead = appr("ap-r", "R1", "files_read", readArgs, "AUTO_ALLOW", "AUTO_EDIT")

        val items = buildTimelineItems(listOf(u1, a1, t1, a2), listOf(u1, a1, t1, a2), listOf(apRead))
        assertEquals(3, items.size)
        assertTrue(items[0] is TimelineItem.User)
        val item1 = items[1] as TimelineItem.Assistant
        val item2 = items[2] as TimelineItem.Assistant
        assertEquals("ap-r", item1.toolCalls[0].approval?.id)
        assertEquals("t-1", item1.toolCalls[0].result?.id)
        assertFalse(item1.hasIncompleteToolCalls)
        assertTrue(item2.canContinue)
    }
}

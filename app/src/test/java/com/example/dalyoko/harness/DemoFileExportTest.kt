package com.example.dalyoko.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoFileExportTest {
    @Test
    fun naturalExportPromptProducesSelfIntroTxtPlan() {
        val plan = planDemoFileExport("写一个自我介绍 导出到txt里面")
        assertNotNull(plan)
        assertEquals("自我介绍.txt", plan!!.first)
        assertTrue(plan.second.contains("自我介绍"))
        assertTrue(plan.second.contains("离线演示"))

        assertEquals("会议纪要.txt", planDemoFileExport("请把内容导出为 会议纪要.txt")?.first)
        assertNull(planDemoFileExport("帮我梳理 N4 笔记"))
        assertNull(planDemoFileExport("帮我看看多氮构型"))
        assertNull(planDemoFileExport("直接回答：1+1=?"))
    }

    @Test
    fun demoProviderCallsFilesWriteForOriginalUserPromptAndSummarizes() = runBlocking {
        val provider = DemoChatModelProvider(chunkDelayMillis = 0L)
        val tools = ToolCatalog.tools.map { it.spec }
        val first = provider.complete(
            ModelRequest(listOf(AgentMessage(AgentRole.USER, "写一个自我介绍 导出到txt里面")), tools),
        )
        assertEquals("files_write", first.toolCalls.single().name)
        val args = Json.parseToJsonElement(first.toolCalls.single().argumentsJson).jsonObject
        assertEquals("自我介绍.txt", args.getValue("path").jsonPrimitive.content)

        val second = provider.complete(
            ModelRequest(
                listOf(
                    AgentMessage(AgentRole.USER, "写一个自我介绍 导出到txt里面"),
                    AgentMessage(AgentRole.ASSISTANT, first.content, toolCalls = first.toolCalls),
                    AgentMessage(AgentRole.TOOL, "已写入", toolCallId = first.toolCalls.single().id),
                ),
                tools,
            ),
        )
        assertTrue(second.toolCalls.isEmpty())
        assertTrue(second.content.contains("自我介绍.txt"))
        assertTrue(second.content.contains("另存为"))
    }
}

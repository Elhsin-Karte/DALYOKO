package com.example.dalyoko.harness

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionProfileAndSandboxRedTest {
    private fun autoWithProfile(p: ExecutionPolicy, spec: ToolSpec, profileKey: String): Boolean {
        val m = try {
            p.javaClass.getMethod("autoApprovesWithProfile", ToolSpec::class.java, String::class.java)
        } catch (e: Exception) {
            throw AssertionError("ExecutionPolicy 缺少 autoApprovesWithProfile(ToolSpec, String) 方法以支持三档审核档位", e)
        }
        return m.invoke(p, spec, profileKey) as Boolean
    }

    @Test
    fun askAllProfileAsksForNonReadOnlyEvenInAutoEdit() {
        val p = ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true)
        assertTrue(autoWithProfile(p, FileReadTool().spec, "ask_all"))
        assertFalse(autoWithProfile(p, FileWriteTool().spec, "ask_all"))
        assertFalse(autoWithProfile(p, FileEditTool().spec, "ask_all"))
        assertFalse(autoWithProfile(p, FileExportTool().spec, "ask_all"))
        assertFalse(autoWithProfile(p, WebFetchTool().spec, "ask_all"))
        assertFalse(autoWithProfile(p, TerminalRunTool().spec, "ask_all"))
    }

    @Test
    fun smartAutoProfileOnlyAsksAtPotentialRiskInAskMode() {
        val p = ExecutionPolicy(AgentPermissionMode.ASK, taskMode = true)
        assertTrue(autoWithProfile(p, FileReadTool().spec, "smart_auto"))
        assertTrue(autoWithProfile(p, FileWriteTool().spec, "smart_auto"))
        assertTrue(autoWithProfile(p, FileEditTool().spec, "smart_auto"))
        assertTrue(autoWithProfile(p, FileExportTool().spec, "smart_auto"))
        assertFalse(autoWithProfile(p, WebFetchTool().spec, "smart_auto"))
        assertFalse(autoWithProfile(p, TerminalRunTool().spec, "smart_auto"))
        assertFalse(autoWithProfile(p, DeviceComposeMessageTool().spec, "smart_auto"))
    }

    @Test
    fun fullAccessProfileFreesFilesTerminalNetworkButKeepsDeviceAndDemoBoundary() {
        val p = ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true)
        assertTrue(autoWithProfile(p, FileWriteTool().spec, "full_access"))
        assertTrue(autoWithProfile(p, WebFetchTool().spec, "full_access"))
        assertTrue(autoWithProfile(p, TerminalRunTool().spec, "full_access"))
        assertFalse("跨应用对外消息类 DEVICE 动作在完全访问下也应保留人工确认", autoWithProfile(p, DeviceComposeMessageTool().spec, "full_access"))

        val demoP = ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true, offlineDemo = true)
        assertFalse("离线演示下完全访问也不得放开联网工具", autoWithProfile(demoP, WebFetchTool().spec, "full_access"))
        assertFalse("离线演示下完全访问也不得放开终端工具", autoWithProfile(demoP, TerminalRunTool().spec, "full_access"))
    }

    @Test
    fun grepGlobWithSlashIsRelativeToBasePathParameter(): Unit = runBlocking {
        val dir = Files.createTempDirectory("grep-glob-base").toFile()
        try {
            val ws = WorkspaceFiles(dir)
            ws.restoreBytes("src/docs/a.md", "needle alpha".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("src/other/b.md", "needle beta".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("docs/top.md", "needle top".toByteArray(Charsets.UTF_8))
            val tool = FileGrepTool { ws }
            val out = tool.execute(buildJsonObject {
                put("query", "needle")
                put("path", "src")
                put("glob", "docs/*.md")
            }.toString())
            val matches = Json.parseToJsonElement(out).jsonObject.getValue("matches").jsonArray
            assertEquals("path=src 且 glob=docs/*.md 时必须匹配 src 下相对路径 docs/*.md，而不是按工作区根错配漏搜", 1, matches.size)
            assertEquals("src/docs/a.md", matches[0].jsonObject.getValue("path").jsonPrimitive.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun filesExportReversibilityIsHonest() {
        val args = buildJsonObject { put("path", "a.pdf") }.toString()
        val rev = describeOperationReversibility("files_export", args, overwrites = true)
        assertFalse("导出文件工具不得被兜底文案描述成只读无副作用", rev.hint.contains("只读操作无副作用"))
        assertTrue("导出工具文案应明确说明导出/覆盖语义", rev.label.contains("导出") || rev.hint.contains("导出"))
    }

    @Test
    fun defaultFollowModeAndGrepWithoutSlashPositiveControl(): Unit = runBlocking {
        assertFalse(ExecutionPolicy(AgentPermissionMode.ASK, taskMode = true).autoApproves(FileWriteTool().spec))
        assertTrue(ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true).autoApproves(FileWriteTool().spec))
        assertTrue(ExecutionPolicy(AgentPermissionMode.ASK, taskMode = true).autoApproves(FileReadTool().spec))
        assertFalse(ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true, offlineDemo = true).isToolExposed("web_fetch", ToolRisk.NETWORK))
        val defaultP = ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true)
        assertTrue(defaultP.autoApproves(FileWriteTool().spec))

        val dir = Files.createTempDirectory("grep-noslash-ctrl").toFile()
        try {
            val ws = WorkspaceFiles(dir)
            ws.restoreBytes("src/a.md", "needle a".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("src/sub/b.md", "needle b".toByteArray(Charsets.UTF_8))
            val out = FileGrepTool { ws }.execute(buildJsonObject {
                put("query", "needle")
                put("path", "src")
                put("glob", "*.md")
            }.toString())
            val matches = Json.parseToJsonElement(out).jsonObject.getValue("matches").jsonArray
            assertEquals(2, matches.size)
        } finally {
            dir.deleteRecursively()
        }
    }
}

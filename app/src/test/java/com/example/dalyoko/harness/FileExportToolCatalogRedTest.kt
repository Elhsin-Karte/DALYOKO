package com.example.dalyoko.harness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileExportToolCatalogRedTest {
    @Test
    fun filesExportRegisteredInCatalogWithWriteRiskAndGuidance() {
        val tool = ToolCatalog.tools.firstOrNull { it.spec.name == "files_export" }
        assertNotNull("工具目录必须注册 files_export，避免模型用 files_write 手搓假 PDF 或 HTML 伪 doc", tool)
        val spec = tool!!.spec
        assertTrue("files_export 必须属于写风险等级", spec.risk == ToolRisk.WRITE)
        val desc = spec.description.lowercase()
        assertTrue("工具描述应说明支持 PDF", desc.contains("pdf"))
        assertTrue("工具描述应说明支持 docx", desc.contains("docx"))
        assertTrue("工具描述应指引不要用 files_write 写 PDF/Word 二进制", desc.contains("files_write"))
        val root = Json { ignoreUnknownKeys = true }.parseToJsonElement(spec.parametersJson).jsonObject
        assertTrue(root["type"]?.jsonPrimitive?.content == "object")
    }

    @Test
    fun filesExportAutoApprovesOnlyInAutoEditAndRespectsPolicy() {
        val tool = ToolCatalog.tools.firstOrNull { it.spec.name == "files_export" }
        assertNotNull("必须先注册 files_export 才能校验权限策略", tool)
        val spec = tool!!.spec
        assertTrue("AUTO_EDIT 下应与 files_write 一样自动放行", ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true).autoApproves(spec))
        assertFalse("ASK 下写工具不应自动放行，仍走权限确认", ExecutionPolicy(AgentPermissionMode.ASK, taskMode = true).autoApproves(spec))
        assertFalse("PLAN 模式不暴露写工具", ExecutionPolicy(AgentPermissionMode.PLAN, taskMode = true).isToolExposed(spec.name, spec.risk))
        assertFalse("CHAT 模式不暴露工具", ExecutionPolicy(AgentPermissionMode.CHAT, taskMode = false).isToolExposed(spec.name, spec.risk))
        assertFalse("设置中禁用后不得暴露", ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true, disabledTools = setOf("files_export")).isToolExposed(spec.name, spec.risk))
        assertTrue("工作区文件工具组应包含 files_export 供检查点授权使用", "files_export" in ContextToolGroups.WORKSPACE_FILES.toolNames)
    }

    @Test
    fun existingFileToolsPolicyPositiveControl() {
        val w = ToolCatalog.tools.firstOrNull { it.spec.name == "files_write" }
        assertNotNull(w)
        assertTrue(ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true).autoApproves(w!!.spec))
        assertFalse(ExecutionPolicy(AgentPermissionMode.ASK, taskMode = true).autoApproves(w.spec))
        val r = ToolCatalog.tools.first { it.spec.name == "files_read" }
        assertTrue(ExecutionPolicy(AgentPermissionMode.ASK, taskMode = true).autoApproves(r.spec))
        assertFalse(ExecutionPolicy(AgentPermissionMode.CHAT, taskMode = false).isToolExposed("files_write", ToolRisk.WRITE))
    }
}

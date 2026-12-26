package com.example.dalyoko.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionPolicyTest {
    private val specs = listOf(
        ToolSpec("files_list", "list", "{}", ToolRisk.READ_ONLY),
        ToolSpec("files_read", "read", "{}", ToolRisk.READ_ONLY),
        ToolSpec("web_fetch", "web", "{}", ToolRisk.NETWORK),
        ToolSpec("files_write", "write", "{}", ToolRisk.WRITE),
        ToolSpec("files_edit", "edit", "{}", ToolRisk.WRITE),
        ToolSpec("terminal_run", "shell", "{}", ToolRisk.EXECUTE),
        ToolSpec("device_open_url", "open", "{}", ToolRisk.DEVICE),
        ToolSpec("ask_user_question", "ask", "{}", ToolRisk.CONTROL),
        ToolSpec("exit_plan_mode", "exit", "{}", ToolRisk.CONTROL),
        ToolSpec("task", "subagent", "{}", ToolRisk.CONTROL),
    )

    @Test
    fun nonTaskChatHasZeroToolsAndNoPromptAcrossLegacyModes() {
        for (legacy in listOf(AgentPermissionMode.ASK, AgentPermissionMode.AUTO_EDIT, AgentPermissionMode.PLAN, AgentPermissionMode.CHAT)) {
            val policy = ExecutionPolicy(requestedMode = legacy, taskMode = false, subagentEnabled = true)
            assertEquals(AgentPermissionMode.CHAT, policy.effectiveMode)
            assertTrue(policy.visibleToolNames(specs).isEmpty())
            assertFalse(policy.systemPromptAllowed())
            assertFalse(policy.autoApproves(specs.first { it.name == "files_write" }))
            assertFalse(policy.autoApproves(specs.first { it.name == "files_read" }))
            assertTrue(policy.childToolNames().isEmpty())
        }
        val explicitChat = ExecutionPolicy(requestedMode = AgentPermissionMode.CHAT, taskMode = true)
        assertEquals(AgentPermissionMode.CHAT, explicitChat.effectiveMode)
        assertTrue(explicitChat.visibleToolNames(specs).isEmpty())
    }

    @Test
    fun planModeExposesOnlyEnabledReadOnlyAskAndExitPlan() {
        val policy = ExecutionPolicy(
            requestedMode = AgentPermissionMode.PLAN,
            taskMode = true,
            disabledTools = setOf("web_fetch"),
            subagentEnabled = true,
        )
        val visible = policy.visibleToolNames(specs)
        assertTrue("files_read" in visible)
        assertTrue("files_list" in visible)
        assertTrue("ask_user_question" in visible)
        assertTrue("exit_plan_mode" in visible)
        assertFalse("web_fetch" in visible)
        assertFalse("files_write" in visible)
        assertFalse("task" in visible)
        assertTrue(policy.systemPromptAllowed())
        assertTrue(policy.autoApproves(specs.first { it.name == "files_read" }))
        assertFalse(policy.autoApproves(specs.first { it.name == "files_write" }))
    }

    @Test
    fun autoEditAutoApprovesOnlyWorkspaceWriteAndShellDeviceStillPrompt() {
        val policy = ExecutionPolicy(requestedMode = AgentPermissionMode.AUTO_EDIT, taskMode = true)
        assertEquals(AgentPermissionMode.AUTO_EDIT, policy.effectiveMode)
        assertTrue(policy.autoApproves(specs.first { it.name == "files_write" }))
        assertTrue(policy.autoApproves(specs.first { it.name == "files_edit" }))
        assertFalse(policy.autoApproves(specs.first { it.name == "terminal_run" }))
        assertFalse(policy.autoApproves(specs.first { it.name == "device_open_url" }))
        assertFalse(policy.autoApproves(specs.first { it.name == "web_fetch" }))
        assertFalse(policy.autoApproves(specs.first { it.name == "task" }))
        assertFalse("task" in policy.visibleToolNames(specs))
        assertTrue("ask_user_question" in policy.visibleToolNames(specs))
    }

    @Test
    fun subagentDefaultOffAndChildToolsAreStrictIntersectionWithoutFallback() {
        val defaultOff = ExecutionPolicy(requestedMode = AgentPermissionMode.ASK, taskMode = true)
        assertTrue(defaultOff.childToolNames().isEmpty())
        assertFalse(defaultOff.subagentAutoApproves())

        val bothDisabled = ExecutionPolicy(
            requestedMode = AgentPermissionMode.ASK,
            taskMode = true,
            disabledTools = setOf("files_list", "files_read"),
            subagentEnabled = true,
        )
        assertTrue(bothDisabled.childToolNames().isEmpty())

        val oneDisabled = ExecutionPolicy(
            requestedMode = AgentPermissionMode.ASK,
            taskMode = true,
            disabledTools = setOf("files_list"),
            subagentEnabled = true,
        )
        assertEquals(setOf("files_read"), oneDisabled.childToolNames())

        val chatPolicy = ExecutionPolicy(
            requestedMode = AgentPermissionMode.CHAT,
            taskMode = true,
            subagentEnabled = true,
        )
        assertTrue(chatPolicy.childToolNames().isEmpty())
    }
}

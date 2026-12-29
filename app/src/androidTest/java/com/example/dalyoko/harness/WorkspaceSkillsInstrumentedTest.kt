package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceSkillsInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun TaskCoordinator.awaitDone(id: String): TaskState {
        val result = withTimeout(20_000) { tasks.first { it[id]?.running == false }.getValue(id) }
        while (busy(id)) kotlinx.coroutines.yield()
        return result
    }

    @Test
    fun agentsMdInjectedOnlyForTaskAndPlainChatKeepsEmptySystemAndTools() = runBlocking {
        val ws = WorkspaceFiles.appWorkspace()
        val agentsFile = File(ws.root, "AGENTS.md")
        val backup = if (agentsFile.exists()) agentsFile.readBytes() else null
        val skillDir = File(ws.root, "skills/inst_demo_${System.currentTimeMillis() % 100000}")
        try {
            ws.writeText("AGENTS.md", "仅测试用规则标记 RULE_TOKEN_123")
            ws.writeText("skills/${skillDir.name}/SKILL.md", "---\ndescription: 测试技能\n---\n技能指令正文")

            val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val container = AppContainer(context, db)
                container.recovered.await()
                container.settingsStore.setDemoMode(false)
                withTimeout(5_000) { while (container.isDemoModeActive()) kotlinx.coroutines.delay(30) }

                var chatSystem: String? = "unset"
                var chatTools: Set<String> = setOf("sentinel")
                val chatProvider = object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        chatSystem = request.messages.firstOrNull { it.role == AgentRole.SYSTEM }?.content
                        chatTools = request.tools.map { it.name }.toSet()
                        return ModelResponse("ok")
                    }
                }
                val chatCoordinator = TaskCoordinator(container, scope, { _, _ -> chatProvider }, { "fake" }, { ToolCatalog.tools })
                val chatId = newId()
                assertTrue(
                    chatCoordinator.start(
                        planTurn(chatId, null, emptyList(), emptyList(), "普通聊天", emptyList(), "mock", "auto", false, permissionMode = AgentPermissionMode.ASK),
                    ),
                )
                assertEquals("COMPLETED", chatCoordinator.awaitDone(chatId).outcome)
                assertEquals(null, chatSystem)
                assertTrue(chatTools.isEmpty())
                chatCoordinator.stop(chatId)

                val seenTools = mutableSetOf<String>()
                var systemText = ""
                var skillBody = ""
                val count = AtomicInteger(0)
                val taskProvider = object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        systemText = request.messages.first { it.role == AgentRole.SYSTEM }.content
                        seenTools.addAll(request.tools.map { it.name })
                        return if (count.incrementAndGet() == 1) {
                            ModelResponse("", toolCalls = listOf(ToolCall("c1", SkillReadTool.TOOL_NAME, """{"name":"${skillDir.name}"}""")))
                        } else {
                            skillBody = request.messages.last { it.role == AgentRole.TOOL }.content
                            ModelResponse("done")
                        }
                    }
                }
                val taskCoordinator = TaskCoordinator(container, scope, { _, _ -> taskProvider }, { "fake" }, { ToolCatalog.tools })
                val taskId = newId()
                assertTrue(
                    taskCoordinator.start(
                        planTurn(taskId, null, emptyList(), emptyList(), "执行任务", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK),
                    ),
                )
                assertEquals("COMPLETED", taskCoordinator.awaitDone(taskId).outcome)
                assertTrue(systemText.contains("RULE_TOKEN_123"))
                assertTrue(seenTools.contains(SkillReadTool.TOOL_NAME))
                assertEquals("技能指令正文", skillBody)
                assertFalse(taskCoordinator.pendingApprovals.value.isNotEmpty())
            } finally {
                scope.cancel()
                db.close()
            }
        } finally {
            if (backup != null) File(ws.root, "AGENTS.md").writeBytes(backup) else agentsFile.delete()
            skillDir.deleteRecursively()
        }
    }
}

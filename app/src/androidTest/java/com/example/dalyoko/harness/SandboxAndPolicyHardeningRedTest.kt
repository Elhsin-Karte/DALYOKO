package com.example.dalyoko.harness

import android.content.Context
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.document.PdfPageTool
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.ApprovalDecision
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.harness.trial.TrialResultVerifier
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SandboxAndPolicyHardeningRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun writeOnePagePdf(file: File, wPt: Int, hPt: Int) {
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(wPt, hPt, 1).create())
            pdf.finishPage(page)
            file.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
    }

    @Test
    fun oversizedNonPdfCheckFileRejectedBySizeCap() {
        val f = File(context.cacheDir, "big-md-" + UUID.randomUUID().toString().take(8) + ".md")
        try {
            val sixMiB = 6 * 1024 * 1024
            f.writeBytes(ByteArray(sixMiB) { 'a'.code.toByte() })
            val out = TrialResultVerifier.checkFile(f, "MD")
            assertTrue("文件存在且可读", out.exists && out.readable)
            assertFalse("超过 4MiB 上限的非 PDF 文件必须直接判不合格，不得全量读入内存解析", out.formatValid)
            assertTrue("详情应说明超过大小上限，实际=" + out.detail, out.detail.contains("上限"))
        } finally {
            f.delete()
        }
    }

    @Test
    fun hugeMediaBoxPageExportScaleRespectsPixelBudgetAndExports() {
        val m = try {
            PdfPageTool::class.java.getMethod("computeExportScale", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        } catch (e: Exception) {
            throw AssertionError("PdfPageTool 必须提供 computeExportScale(Int, Int) 供像素预算裁剪", e)
        }
        val scale = m.invoke(PdfPageTool, 9000, 9000) as Float
        val bw = (9000 * scale).toInt()
        val bh = (9000 * scale).toInt()
        assertTrue("9000x9000 页面缩放系数必须小于 1 以遵守像素预算，实测 scale=" + scale, scale < 1f && scale > 0f)
        assertTrue("缩放后像素总数不得超过预算 12.6M，实测=" + (bw.toLong() * bh), bw.toLong() * bh <= 12_600_000L && bw >= 1 && bh >= 1)

        val src = File(context.cacheDir, "huge-src-" + UUID.randomUUID().toString().take(6) + ".pdf")
        val out = File(context.cacheDir, "huge-out-" + UUID.randomUUID().toString().take(6) + ".pdf")
        try {
            writeOnePagePdf(src, 9000, 9000)
            val bytes = ByteArrayOutputStream()
            PdfPageTool.exportPagesInOrder(listOf(PdfPageTool.PdfPageRef("s", 0)), mapOf("s" to src), bytes)
            out.writeBytes(bytes.toByteArray())
            val pfd = ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY)
            val r = PdfRenderer(pfd)
            try {
                assertEquals(1, r.pageCount)
            } finally {
                r.close()
                pfd.close()
            }
        } catch (t: Throwable) {
            throw AssertionError("超大 MediaBox 单页导出必须受像素预算约束且成功完成：" + t.message, t)
        } finally {
            src.delete()
            out.delete()
        }
    }

    private fun validAskArgs(): String = buildJsonObject {
        put("questions", buildJsonArray {
            add(buildJsonObject {
                put("question", "选哪个方案？")
                put("options", buildJsonArray {
                    add(buildJsonObject { put("label", "A") })
                    add(buildJsonObject { put("label", "B") })
                })
            })
        })
    }.toString()

    private fun malformedDuplicateLabelArgs(): String = buildJsonObject {
        put("questions", buildJsonArray {
            add(buildJsonObject {
                put("question", "选哪个方案？")
                put("options", buildJsonArray {
                    add(buildJsonObject { put("label", "A") })
                    add(buildJsonObject { put("label", "A") })
                })
            })
        })
    }.toString()

    private fun fakeProvider(f: suspend (ModelRequest) -> ModelResponse) = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse = f(request)
    }

    private suspend fun TaskCoordinator.awaitDoneTest(id: String): TaskState {
        val result = withTimeout(15_000) { tasks.first { it[id]?.running == false }.getValue(id) }
        while (busy(id)) delay(20)
        return result
    }

    @Test
    fun malformedAskQuestionDoesNotBlockCorrectedRetryPrompt() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val calls = AtomicInteger(0)
            var lastToolMessages = listOf<String>()
            val provider = fakeProvider { req ->
                val n = calls.incrementAndGet()
                lastToolMessages = req.messages.filter { it.role == AgentRole.TOOL }.map { it.content }
                when (n) {
                    1 -> ModelResponse("", toolCalls = listOf(ToolCall("call_bad", AskUserQuestionTool.TOOL_NAME, malformedDuplicateLabelArgs())))
                    2 -> ModelResponse("", toolCalls = listOf(ToolCall("call_good", AskUserQuestionTool.TOOL_NAME, validAskArgs())))
                    else -> ModelResponse("done")
                }
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { ToolCatalog.tools })
            val id = newId()
            assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "提问修正测试", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            var found = coordinator.pendingApprovals.value.firstOrNull { it.call.id == "call_good" }
            var waited = 0
            while (found == null && waited < 8000) {
                val state = coordinator.tasks.value[id]
                if (state != null && !state.running && calls.get() >= 3) break
                delay(80)
                waited += 80
                found = coordinator.pendingApprovals.value.firstOrNull { it.call.id == "call_good" }
            }
            assertTrue("第一次提问仅参数格式错误（用户根本没看到弹窗），模型修正参数后的第二次 ask_user_question 必须仍能弹窗，实测 calls=" + calls.get(), found != null)
            coordinator.resolveApproval(found!!.id, ApprovalDecision.DENY)
            assertEquals("COMPLETED", coordinator.awaitDoneTest(id).outcome)
            val badRow = db.messageDao().getByConversation(id).firstOrNull { it.toolCallId == "call_bad" }
            assertTrue("call_bad 必须有工具结果行", badRow != null)
            assertTrue("非法参数错误应以 ERROR 返回给模型修正，实际=" + badRow!!.content, badRow.content.startsWith("ERROR:"))
            assertFalse("非法参数错误不得谎称用户已拒绝并禁止再提问，实际=" + badRow.content, badRow.content.contains("Do NOT call ask_user_question again"))
        } finally {
            scope.cancel()
            db.close()
        }
    }

    private suspend fun newRunParents(db: AppDatabase, runId: String, cid: String) {
        db.conversationDao().insert(ConversationEntity(cid, "t", null, "deepseek-flash", 1L, 1L))
        db.agentRunDao().insert(AgentRunEntity(runId, cid, "msg-" + runId, "RUNNING", null, "deepseek-flash", 1L, null, true))
    }

    private suspend fun invokeApprove(
        tc: TaskCoordinator,
        runId: String,
        call: ToolCall,
        spec: ToolSpec,
        livePolicy: AtomicReference<ExecutionPolicy>,
        lastMode: AtomicReference<AgentPermissionMode>,
    ): Boolean {
        val m = TaskCoordinator::class.java.declaredMethods.first { it.name == "approve" && it.parameterTypes.size == 11 }
        m.isAccessible = true
        return suspendCancellableCoroutine { cont ->
            try {
                val r = m.invoke(
                    tc, "conv-" + runId, runId, "msg-" + runId, call, spec, livePolicy, lastMode,
                    AskUserQuestionTool(), null, null, cont,
                )
                if (r !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) {
                    @Suppress("UNCHECKED_CAST")
                    cont.resumeWith(Result.success(r as Boolean))
                }
            } catch (e: java.lang.reflect.InvocationTargetException) {
                cont.resumeWith(Result.failure(e.cause ?: e))
            } catch (e: Throwable) {
                cont.resumeWith(Result.failure(e))
            }
        }
    }

    @Test
    fun enablingOfflineDemoMidRunBlocksNetworkAutoApprove() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, database)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = c.settingsStore
        val oldDemo = settings.demoModeEnabled.first()
        val oldProfile = settings.policySnapshot().approvalProfile
        val oldMode = settings.permissionModeSnapshot().first
        val runId = newId()
        try {
            settings.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
            settings.setToolApprovalProfile("full_access")
            settings.setDemoMode(false)
            newRunParents(database, runId, "conv-" + runId)
            val tc = TaskCoordinator(container = c, scope = scope, provider = { _, _ -> error("not used") },
                loadKey = { "fake" }, loadKeyForProfile = { "fake" }, tools = { emptyList() })
            val livePolicy = AtomicReference(ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true, approvalProfileStorageKey = "full_access"))
            val lastMode = AtomicReference(AgentPermissionMode.AUTO_EDIT)
            val webSpec = WebFetchTool().spec
            // Mid-run user switches offline demo ON after livePolicy was initialized.
            settings.setDemoMode(true)
            val allowed = invokeApprove(
                tc, runId,
                ToolCall("tc-net-offline", "web_fetch", buildJsonObject { put("url", "https://example.com") }.toString()),
                webSpec, livePolicy, lastMode,
            )
            assertFalse("运行中途开启离线演示后，原本 full_access 的联网工具也不得自动放行", allowed)
            assertFalse("同步后 livePolicy 必须反映 offlineDemo 并隐藏 NETWORK 工具", livePolicy.get().isToolExposed("web_fetch", ToolRisk.NETWORK))
        } finally {
            settings.setToolApprovalProfile(oldProfile)
            settings.setDemoMode(oldDemo)
            settings.setPermissionMode(oldMode)
            scope.coroutineContext[Job]?.cancelAndJoin()
            c.appScope.cancel()
            c.appScope.coroutineContext[Job]?.join()
            database.close()
        }
    }

    @Test
    fun smallMarkdownAndA4PdfExportPositiveControl() {
        val f = File(context.cacheDir, "small-md-" + UUID.randomUUID().toString().take(8) + ".md")
        val src = File(context.cacheDir, "a4-src-" + UUID.randomUUID().toString().take(6) + ".pdf")
        try {
            f.writeBytes(("# 标题" + 10.toChar() + "正文内容").toByteArray(Charsets.UTF_8))
            val out = TrialResultVerifier.checkFile(f, "MD")
            assertTrue(out.exists && out.formatValid)
            writeOnePagePdf(src, 595, 842)
            val bytes = ByteArrayOutputStream()
            PdfPageTool.exportPagesInOrder(listOf(PdfPageTool.PdfPageRef("s", 0)), mapOf("s" to src), bytes)
            val outPdf = File(context.cacheDir, "a4-out-" + UUID.randomUUID().toString().take(6) + ".pdf")
            try {
                outPdf.writeBytes(bytes.toByteArray())
                val pfd = ParcelFileDescriptor.open(outPdf, ParcelFileDescriptor.MODE_READ_ONLY)
                val r = PdfRenderer(pfd)
                try {
                    assertEquals(1, r.pageCount)
                    val page = r.openPage(0)
                    try {
                        assertEquals(595, page.width)
                        assertEquals(842, page.height)
                    } finally {
                        page.close()
                    }
                } finally {
                    r.close()
                    pfd.close()
                }
            } finally {
                outPdf.delete()
            }
        } finally {
            f.delete()
            src.delete()
        }
    }

    @Test
    fun explicitUserDenyStillLatchesQuestionDeclinedPositiveControl() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val calls = AtomicInteger(0)
            val toolResults = mutableListOf<String>()
            val provider = fakeProvider { req ->
                val n = calls.incrementAndGet()
                toolResults.addAll(req.messages.filter { it.role == AgentRole.TOOL }.map { it.content })
                when (n) {
                    1 -> ModelResponse("", toolCalls = listOf(ToolCall("call_q1", AskUserQuestionTool.TOOL_NAME, validAskArgs())))
                    2 -> ModelResponse("", toolCalls = listOf(ToolCall("call_q2", AskUserQuestionTool.TOOL_NAME, validAskArgs())))
                    else -> ModelResponse("done")
                }
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { ToolCatalog.tools })
            val id = newId()
            assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "拒绝抑制正对照", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            val first = withTimeout(6_000) { coordinator.pendingApprovals.first { list -> list.isNotEmpty() }.first() }
            coordinator.resolveApproval(first.id, ApprovalDecision.DENY)
            assertEquals("COMPLETED", coordinator.awaitDoneTest(id).outcome)
            assertEquals(3, calls.get())
            val lastTool = db.messageDao().getByConversation(id).filter { it.role == MessageRoles.TOOL }.sortedBy { it.createdAt }
            assertEquals(setOf("call_q1", "call_q2"), lastTool.map { it.toolCallId }.toSet())
            assertTrue("用户明确拒绝后同轮后续提问仍应返回 DECLINED 文案，实际=" + toolResults.joinToString("|"), toolResults.any { it.contains("Do NOT call ask_user_question again") })
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun onlineFullAccessStillAutoApprovesWebFetchPositiveControl() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, database)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = c.settingsStore
        val oldDemo = settings.demoModeEnabled.first()
        val oldProfile = settings.policySnapshot().approvalProfile
        val oldMode = settings.permissionModeSnapshot().first
        val runId = newId()
        try {
            settings.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
            settings.setDemoMode(false)
            settings.setToolApprovalProfile("full_access")
            newRunParents(database, runId, "conv-" + runId)
            val tc = TaskCoordinator(container = c, scope = scope, provider = { _, _ -> error("not used") },
                loadKey = { "fake" }, loadKeyForProfile = { "fake" }, tools = { emptyList() })
            val livePolicy = AtomicReference(ExecutionPolicy(AgentPermissionMode.AUTO_EDIT, taskMode = true, approvalProfileStorageKey = "full_access"))
            val lastMode = AtomicReference(AgentPermissionMode.AUTO_EDIT)
            val allowed = invokeApprove(
                tc, runId,
                ToolCall("tc-net-online", "web_fetch", buildJsonObject { put("url", "https://example.com") }.toString()),
                WebFetchTool().spec, livePolicy, lastMode,
            )
            assertTrue("在线 full_access 下联网工具应正常自动放行", allowed)
        } finally {
            settings.setToolApprovalProfile(oldProfile)
            settings.setDemoMode(oldDemo)
            settings.setPermissionMode(oldMode)
            scope.coroutineContext[Job]?.cancelAndJoin()
            c.appScope.cancel()
            c.appScope.coroutineContext[Job]?.join()
            database.close()
        }
    }
}

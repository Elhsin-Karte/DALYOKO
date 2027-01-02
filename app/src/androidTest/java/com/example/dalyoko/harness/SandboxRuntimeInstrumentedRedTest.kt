package com.example.dalyoko.harness

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.dataStore
import com.example.dalyoko.data.document.DocxCodec
import com.example.dalyoko.data.document.PdfExporter
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.harness.trial.TrialFormatChecks
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SandboxRuntimeInstrumentedRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun runPdfWithTimeout(md: String, timeoutSec: Long): ByteArray {
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
        try {
            val future = ex.submit(Callable {
                val bos = ByteArrayOutputStream()
                PdfExporter.exportMarkdownToPdf(md, "test-title", bos)
                bos.toByteArray()
            })
            return try {
                future.get(timeoutSec, TimeUnit.SECONDS)
            } catch (te: TimeoutException) {
                future.cancel(true)
                throw AssertionError("PDF 分页在 " + timeoutSec + " 秒内未完成，疑似表头超页高陷入死循环")
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun tallTableHeaderPdfPaginationTerminates() {
        val cols = 24
        val longHeader = "中文超长表头字段用于测试窄列多行折行高度是否会导致分页死循环".repeat(4)
        val lf = 10.toChar().toString()
        val headerRow = "| " + List(cols) { longHeader }.joinToString(" | ") + " |"
        val sepRow = "|" + List(cols) { "---" }.joinToString("|") + "|"
        val bodyRow = "| " + List(cols) { "值" + it }.joinToString(" | ") + " |"
        val md = listOf(headerRow, sepRow, bodyRow, bodyRow).joinToString(lf)
        val bytes = runPdfWithTimeout(md, 5)
        assertEquals("%PDF-", String(bytes, 0, 5, Charsets.ISO_8859_1))
        val f = File(context.cacheDir, "tall-header-test-" + UUID.randomUUID().toString().take(6) + ".pdf")
        f.writeBytes(bytes)
        val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        try {
            val pages = renderer.pageCount
            assertTrue("导出页数应在合理范围（1..60），不能失控，实测=" + pages, pages in 1..60)
        } finally {
            renderer.close()
            f.delete()
        }
    }

    private fun newCoordinator(c: AppContainer, scope: CoroutineScope): TaskCoordinator = TaskCoordinator(
        container = c, scope = scope, provider = { _, _ -> error("not used") },
        loadKey = { "fake" }, loadKeyForProfile = { "fake" }, tools = { emptyList() },
    )

    private fun invokeAllowCheck(tc: TaskCoordinator, call: ToolCall, ws: WorkspaceFiles, allow: Set<String>): Boolean {
        val m = TaskCoordinator::class.java.getDeclaredMethod(
            "isWritePathWithinAllowlist", ToolCall::class.java, WorkspaceFiles::class.java, Set::class.java,
        )
        m.isAccessible = true
        return m.invoke(tc, call, ws, allow) as Boolean
    }

    @Test
    fun filesExportAllowlistUsesNormalizedOutputPath(): Unit = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, database)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val wsDir = File(context.cacheDir, "allow-ws-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        try {
            val tc = newCoordinator(c, scope)
            val ws = WorkspaceFiles(wsDir)
            val call = ToolCall("tc-exp-allow", "files_export", buildJsonObject {
                put("format", "pdf")
                put("path", "allow/report")
            }.toString())
            assertTrue("允许目标实际落盘路径 allow/report.pdf 时，无扩展名 path 也应规范化后命中白名单", invokeAllowCheck(tc, call, ws, setOf("allow/report.pdf")))
            assertFalse("只允许写无扩展名原名 allow/report 不得绕过生成白名单外的 allow/report.pdf", invokeAllowCheck(tc, call, ws, setOf("allow/report")))
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            c.appScope.cancel()
            c.appScope.coroutineContext[Job]?.join()
            database.close()
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun filesWriteAllowlistUnchangedPositiveControl(): Unit = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, database)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val wsDir = File(context.cacheDir, "allow-ctrl-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        try {
            val tc = newCoordinator(c, scope)
            val ws = WorkspaceFiles(wsDir)
            val call = ToolCall("tc-write-allow", "files_write", buildJsonObject { put("path", "src/a.txt") }.toString())
            assertTrue(invokeAllowCheck(tc, call, ws, setOf("src/a.txt")))
            assertFalse(invokeAllowCheck(tc, call, ws, setOf("src")))
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            c.appScope.cancel()
            c.appScope.coroutineContext[Job]?.join()
            database.close()
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun docxAcceptanceFormatAndRetryWhitelistSupportRealWord() {
        assertEquals("ExpectedArtifactSpec 必须把 .docx 推断为 DOCX 而不是 TXT", "DOCX", ExpectedArtifactSpec.formatForPath("deliver.docx"))
        val bos = ByteArrayOutputStream()
        DocxCodec.markdownToDocx("# 项目汇报" + 10.toChar() + 10.toChar() + "交付关键词正文", bos, null)
        val bytes = bos.toByteArray()
        val check = TrialFormatChecks.verifyNonPdf("DOCX", bytes)
        assertTrue("DOCX 格式检查必须识别真实 Word ZIP/OOXML 而非按 UTF-8 文本判错：" + check.second, check.first)
        assertTrue("成果补缺白名单必须包含 files_export 才能导出真实 PDF/DOCX", "files_export" in RunAcceptanceManager.RETRY_TOOL_WHITELIST)
    }

    @Test
    fun normalTablePdfAndExistingAcceptanceFormatsPositiveControl() {
        val lf = 10.toChar().toString()
        val rows = mutableListOf("| 名称 | 数量 | 单位 | 备注 |", "|---|---|---|---|")
        for (i in 0 until 180) rows += "| 物料" + i + " | " + (i + 1) + " | 千克 | 正常测试行内容 |"
        val bytes = runPdfWithTimeout(rows.joinToString(lf), 8)
        val f = File(context.cacheDir, "normal-table-" + UUID.randomUUID().toString().take(6) + ".pdf")
        f.writeBytes(bytes)
        val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        try {
            assertTrue("普通多页表应正常分页（实测 " + renderer.pageCount + " 页）", renderer.pageCount >= 2)
        } finally {
            renderer.close()
            f.delete()
        }
        assertEquals("PDF", ExpectedArtifactSpec.formatForPath("a.pdf"))
        assertEquals("MD", ExpectedArtifactSpec.formatForPath("a.md"))
        assertEquals("JSON", ExpectedArtifactSpec.formatForPath("a.json"))
        assertEquals("CSV", ExpectedArtifactSpec.formatForPath("a.csv"))
    }

    private class CountingReadTool(private val onRun: () -> Unit) : Tool {
        override val spec = ToolSpec(name = "files_read", description = "r", parametersJson = "{}", risk = ToolRisk.READ_ONLY)
        override suspend fun execute(argumentsJson: String): String {
            onRun()
            return "file-body"
        }
    }

    @Test
    fun subagentStopsReadingWhenAllowedChildToolsRevokedMidRun(): Unit = runBlocking {
        val allowedRef = AtomicReference<Set<String>>(setOf("files_list", "files_read"))
        val readCount = AtomicInteger(0)
        val readTool = CountingReadTool {
            if (readCount.incrementAndGet() == 1) {
                allowedRef.set(emptySet())
            }
        }
        val callIndex = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val idx = callIndex.incrementAndGet()
                return when (idx) {
                    1 -> ModelResponse(content = "", toolCalls = listOf(ToolCall("tc-sub-1", "files_read", "{}")))
                    2 -> ModelResponse(content = "", toolCalls = listOf(ToolCall("tc-sub-2", "files_read", "{}")))
                    else -> ModelResponse(content = "done")
                }
            }
        }
        val tool = SubagentTaskTool(
            providerFactory = { provider },
            childTools = listOf(readTool),
            timeoutMs = 20_000,
            allowedChildToolNames = { allowedRef.get() },
        )
        val out = tool.execute(buildJsonObject { put("description", "revoke-test"); put("prompt", "read file") }.toString())
        assertEquals("运行中撤销子代理读取权限后，第二次 files_read 不得执行；out=" + out.take(120), 1, readCount.get())
    }

    private suspend fun callSuspendProfileSetter(target: SettingsStore, value: String) {
        val m = try {
            target.javaClass.getMethod("setToolApprovalProfile", String::class.java, kotlin.coroutines.Continuation::class.java)
        } catch (e: Exception) {
            throw AssertionError("SettingsStore 必须提供 suspend fun setToolApprovalProfile(String)", e)
        }
        suspendCancellableCoroutine<Any?> { cont ->
            try {
                val r = m.invoke(target, value, cont)
                if (r !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) {
                    cont.resumeWith(Result.success(r))
                }
            } catch (e: java.lang.reflect.InvocationTargetException) {
                cont.resumeWith(Result.failure(e.cause ?: e))
            } catch (e: Throwable) {
                cont.resumeWith(Result.failure(e))
            }
        }
    }

    private fun snapshotProfileValue(snap: Any): String {
        val m = try {
            snap.javaClass.getMethod("getApprovalProfile")
        } catch (e: Exception) {
            throw AssertionError("PolicySnapshot 必须包含 approvalProfile 字段", e)
        }
        return m.invoke(snap) as String
    }

    @Test
    fun settingsToolApprovalProfilePersistedAndBumpsRevision() = runBlocking {
        val key = stringPreferencesKey("tool_approval_profile")
        val oldRaw = context.dataStore.data.first()[key]
        val s = SettingsStore(context)
        try {
            context.dataStore.edit { it[key] = "follow_mode" }
            val before = s.policySnapshot()
            assertEquals("follow_mode", snapshotProfileValue(before))
            callSuspendProfileSetter(s, "full_access")
            val after = s.policySnapshot()
            assertEquals("full_access", snapshotProfileValue(after))
            assertEquals("切换审核档位必须递增策略 revision 使旧审批失效", before.revision + 1, after.revision)
            callSuspendProfileSetter(s, "smart_auto")
            assertEquals("smart_auto", snapshotProfileValue(s.policySnapshot()))
        } finally {
            context.dataStore.edit { prefs ->
                if (oldRaw == null) prefs.remove(key) else prefs[key] = oldRaw
            }
        }
    }
}

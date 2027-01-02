package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExportLargeArtifactIndexRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newCoordinator(c: AppContainer, scope: CoroutineScope): TaskCoordinator = TaskCoordinator(
        container = c, scope = scope, provider = { _, _ -> error("not used") },
        loadKey = { "fake" }, loadKeyForProfile = { "fake" }, tools = { emptyList() },
    )

    private suspend fun callRecordFile(tc: TaskCoordinator, runId: String, call: ToolCall, customWs: WorkspaceFiles) {
        val m = try {
            TaskCoordinator::class.java.getDeclaredMethod(
                "recordFile", String::class.java, ToolCall::class.java,
                Boolean::class.javaPrimitiveType, WorkspaceFiles::class.java,
                kotlin.coroutines.Continuation::class.java,
            ).apply { isAccessible = true }
        } catch (e: Exception) {
            throw AssertionError("TaskCoordinator 缺少 recordFile(String, ToolCall, Boolean, WorkspaceFiles) 签名", e)
        }
        suspendCancellableCoroutine<Any?> { cont ->
            try {
                val r = m.invoke(tc, runId, call, true, customWs, cont)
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

    private fun cleanDir(path: String, sizeBytes: Int): ByteArray {
        val data = ByteArray(sizeBytes)
        val header = ("%PDF-1.4" + 10.toChar()).toByteArray(Charsets.US_ASCII)
        System.arraycopy(header, 0, data, 0, header.size)
        for (i in header.size until sizeBytes) data[i] = (i % 251).toByte()
        return data
    }

    @Test
    fun exportLargerThanSnapshotCapStillIndexedAndDoesNotThrow(): Unit = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, database)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val wsDir = File(context.cacheDir, "big-exp-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        val runId = "run-big-exp-" + UUID.randomUUID().toString().take(8)
        val outCopy = File(context.filesDir, "trial-results/run-outputs/" + runId)
        val fiveMiB = 5 * 1024 * 1024
        try {
            val tc = newCoordinator(c, scope)
            val ws = WorkspaceFiles(wsDir)
            val cid = "conv-" + runId
            database.conversationDao().insert(com.example.dalyoko.data.local.ConversationEntity(cid, "t", null, "deepseek-flash", 1L, 1L))
            database.agentRunDao().insert(com.example.dalyoko.data.local.AgentRunEntity(runId, cid, "msg-" + runId, "COMPLETED", null, "deepseek-flash", 1L, 2L, true))
            ws.restoreBytes("out/report.pdf", cleanDir("out/report.pdf", fiveMiB))
            val call = ToolCall("tc-big-export", "files_export", buildJsonObject {
                put("format", "pdf")
                put("path", "out/report")
            }.toString())
            try {
                callRecordFile(tc, runId, call, ws)
            } catch (e: Throwable) {
                throw AssertionError("导出产物已生成成功（5MiB < 16MiB 导出上限），产物索引失败不得向 onMessage 抛出异常中断已提交的工具结果轮次：" + e.message, e)
            }
            val rows = database.outputFileDao().getByRun(runId)
            val row = rows.firstOrNull { it.relativePath == "out/report.pdf" }
            assertTrue("超过 4MiB 快照上限的导出 PDF 也必须写入产物索引 output_files，实测 rows=" + rows.size, row != null)
            assertEquals(fiveMiB.toLong(), row!!.sizeBytes)
            assertTrue("持久副本文件必须存在且字节数完整", File(outCopy, "out/report.pdf").let { it.isFile && it.length() == fiveMiB.toLong() })
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            c.appScope.cancel()
            c.appScope.coroutineContext[Job]?.join()
            database.close()
            wsDir.deleteRecursively()
            outCopy.deleteRecursively()
        }
    }

    @Test
    fun normalSmallExportIndexedCorrectly(): Unit = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, database)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val wsDir = File(context.cacheDir, "small-exp-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        val runId = "run-small-exp-" + UUID.randomUUID().toString().take(8)
        val outCopy = File(context.filesDir, "trial-results/run-outputs/" + runId)
        try {
            val tc = newCoordinator(c, scope)
            val ws = WorkspaceFiles(wsDir)
            val cid = "conv-" + runId
            database.conversationDao().insert(com.example.dalyoko.data.local.ConversationEntity(cid, "t", null, "deepseek-flash", 1L, 1L))
            database.agentRunDao().insert(com.example.dalyoko.data.local.AgentRunEntity(runId, cid, "msg-" + runId, "COMPLETED", null, "deepseek-flash", 1L, 2L, true))
            ws.restoreBytes("out/small.pdf", cleanDir("out/small.pdf", 4096))
            val call = ToolCall("tc-small-export", "files_export", buildJsonObject {
                put("format", "pdf")
                put("path", "out/small.pdf")
            }.toString())
            callRecordFile(tc, runId, call, ws)
            val rows = database.outputFileDao().getByRun(runId)
            assertEquals(1, rows.size)
            assertEquals("out/small.pdf", rows.single().relativePath)
            assertEquals(4096L, rows.single().sizeBytes)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            c.appScope.cancel()
            c.appScope.coroutineContext[Job]?.join()
            database.close()
            wsDir.deleteRecursively()
            outCopy.deleteRecursively()
        }
    }
}

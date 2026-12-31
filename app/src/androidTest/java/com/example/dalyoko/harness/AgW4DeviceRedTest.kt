package com.example.dalyoko.harness

import android.text.StaticLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.document.PdfExporter
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.harness.trial.TrialManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgW4DeviceRedTest {

    @Test
    fun bug14NonAtomicSnapshotReplaceMustNotMixStaleFilesIntoNewSnapshot() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tag = "agw4tr_" + UUID.randomUUID().toString().take(8)
        val dbName = "$tag.db"
        val rootDir = File(context.filesDir, tag).apply { mkdirs() }
        val wsRoot = File(rootDir, "ws").apply { mkdirs() }
        val resultRoot = File(rootDir, "results").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db = AppDatabase.build(context, dbName)
        val branchId = "branch_red_1"
        try {
            val manager = TrialManager(
                db = db,
                scope = scope,
                baseWorkspaceProvider = { WorkspaceFiles(wsRoot) },
                runBranchExecutor = { _, _, _ -> throw IllegalStateException("not used in test") },
                trialWorkRootProvider = { File(rootDir, "work") },
                trialResultRootProvider = { resultRoot },
            )
            val finalDir = File(resultRoot, "branch-files/$branchId").apply { mkdirs() }
            File(finalDir, "stale-root.txt").writeText("OLD_STALE_ROOT")
            val lockedDir = File(finalDir, "locked").apply { mkdirs() }
            File(lockedDir, "stale-locked.txt").writeText("OLD_LOCKED_CONTENT")
            lockedDir.setExecutable(true, false)
            lockedDir.setReadable(true, false)
            lockedDir.setWritable(false, false)

            val m = TrialManager::class.java.declaredMethods.first { it.name == "persistBranchSnapshotFiles" }.apply { isAccessible = true }
            val thrown = runCatching { m.invoke(manager, branchId, listOf("new-only.txt" to "NEW_BYTES".toByteArray(Charsets.UTF_8))) }.exceptionOrNull()

            assertEquals("原子替换应成功完成不抛异常，实际异常=$thrown", null, thrown)
            assertTrue("新快照文件应存在", File(finalDir, "new-only.txt").isFile && File(finalDir, "new-only.txt").readText() == "NEW_BYTES")
            assertFalse("旧快照残留根文件不得混入新快照：stale-root.txt 仍在", File(finalDir, "stale-root.txt").exists())
            assertFalse("删除旧目录失败后降级合并导致旧子文件残留混入：locked/stale-locked.txt 仍在", File(lockedDir, "stale-locked.txt").exists())
            val bakLeftovers = File(resultRoot, "branch-files").listFiles()?.filter { it.name.startsWith("$branchId.bak") }.orEmpty()
            assertTrue("替换成功后不应遗留 .bak 备份目录：$bakLeftovers", bakLeftovers.isEmpty())
        } finally {
            scope.cancel()
            runCatching { rootDir.walkTopDown().forEach { if (it.isDirectory) it.setWritable(true, false) } }
            runCatching { rootDir.deleteRecursively() }
            runCatching { db.close() }
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun bug19DeviceOpenUrlRejectsHostlessUrlsBeforeLaunchingActivity() = runBlocking {
        try {
            val tool = DeviceOpenUrlTool()
            for (bad in listOf("https://", "http://", "https:///pathonly")) {
                val r = runCatching { tool.execute("""{"url":"$bad"}""") }
                val ex = r.exceptionOrNull()
                assertTrue("非法无 host URL [$bad] 应在启动 Activity 前抛 IllegalArgumentException（实际返回=${r.getOrNull()} 异常=$ex）", ex is IllegalArgumentException)
            }
        } finally {
            runCatching { InstrumentationRegistry.getInstrumentation().targetContext.startActivity(android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    @Test
    fun bug19LocalNoteReaderRejectsSymlinkEntry() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = File(context.filesDir, "agw4_memo_sym_" + UUID.randomUUID()).apply { mkdirs() }
        try {
            val real = File(dir, "real.txt").apply { writeText("REAL_NOTE_CONTENT") }
            val link = File(dir, "link.txt")
            Files.createSymbolicLink(link.toPath(), real.toPath())
            val bridge = DeviceBridge(context, launcher = { _ -> }, memoDirProvider = { dir })
            val r = runCatching { bridge.readLocalNoteText(link.absolutePath) }
            val ex = r.exceptionOrNull()
            assertTrue("指向真实文件的符号链接笔记应被拒绝（防绕过目录路径检查），实际读到了内容长度=${r.getOrNull()?.length}", ex is IllegalArgumentException)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug19LocalNoteReaderRejectsOversizedNoteBeforeLoading() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = File(context.filesDir, "agw4_memo_size_" + UUID.randomUUID()).apply { mkdirs() }
        try {
            val big = File(dir, "huge.txt").apply { writeBytes(ByteArray(2 * 1024 * 1024) { 'a'.code.toByte() }) }
            val bridge = DeviceBridge(context, launcher = { _ -> }, memoDirProvider = { dir })
            val r = runCatching { bridge.readLocalNoteText(big.absolutePath) }
            val ex = r.exceptionOrNull()
            assertTrue("超大笔记应在全量读入内存前拒绝并抛 IllegalArgumentException，实际返回长度=${r.getOrNull()?.length} 异常=$ex", ex is IllegalArgumentException)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug21WideTableCellLayoutsMustNotExceedColumnWidth() {
        val cols = 30
        val header = (1..cols).joinToString("|") { "列$it" }
        val sep = (1..cols).joinToString("|") { "---" }
        val row = (1..cols).joinToString("|") { "数值$it" }
        val md = "| $header |\n| $sep |\n| $row |\n"

        val m = PdfExporter::class.java.getDeclaredMethod("buildFlows", String::class.java).apply { isAccessible = true }
        val flows = m.invoke(PdfExporter, md) as List<*>
        val rowFlows = flows.filter { it != null && it.javaClass.simpleName == "TableRowFlow" }
        assertTrue("应生成表格行 Flow（实际=${flows.map { it?.javaClass?.simpleName }}）", rowFlows.isNotEmpty())

        val firstRow = rowFlows.first()!!
        val cellsMethod = firstRow.javaClass.declaredMethods.first { it.name == "getCells" }.apply { isAccessible = true }
        val cells = cellsMethod.invoke(firstRow) as List<*>
        assertEquals(cols, cells.size)
        val colW = (595 - 48 - 48) / cols
        for (c in cells) {
            val layout = c as StaticLayout
            assertTrue("30 列宽表的单元格 StaticLayout 宽度（${layout.width}px）不得超过列宽 colW=${colW}px，否则文字互相重叠越界", layout.width <= colW)
        }

        val pdfBytes = ByteArrayOutputStream()
        PdfExporter.exportMarkdownToPdf(md, "宽表测试", pdfBytes)
        assertTrue("导出的 PDF 字节应以 %PDF- 开头", pdfBytes.toByteArray().take(5).toByteArray().contentEquals(byteArrayOf('%'.code.toByte(), 'P'.code.toByte(), 'D'.code.toByte(), 'F'.code.toByte(), '-'.code.toByte())))
    }
}

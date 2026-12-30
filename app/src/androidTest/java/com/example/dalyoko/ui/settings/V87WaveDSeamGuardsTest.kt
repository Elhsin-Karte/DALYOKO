package com.example.dalyoko.ui.settings

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.backup.FullMigrationResult
import com.example.dalyoko.data.backup.FullMigrationStatus
import com.example.dalyoko.harness.BatchCleanupDecision
import com.example.dalyoko.harness.cleanupBatchOnlyIfUnreferenced
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveDSeamGuardsTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun batchCleanupFiveReferenceStatesMatrixOnlyDeletesConfirmedUnreferenced(): Unit = runBlocking {
        val root = File(context.cacheDir, "wD-clean-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            // 1. First query fails -> UNKNOWN kept
            val d1 = File(root, "b1").apply { mkdirs(); File(this, "f.bin").writeText("x") }
            val r1 = cleanupBatchOnlyIfUnreferenced(d1, countTaskRefs = { throw java.io.IOException("db closed") }, countSnapshotRefs = { 0L })
            assertEquals(BatchCleanupDecision.KEPT_UNKNOWN, r1)
            assertTrue("第一查失败绝不能删文件", File(d1, "f.bin").isFile)

            // 2. Second query fails -> UNKNOWN kept
            val d2 = File(root, "b2").apply { mkdirs(); File(this, "f.bin").writeText("x") }
            val r2 = cleanupBatchOnlyIfUnreferenced(d2, countTaskRefs = { 0L }, countSnapshotRefs = { throw java.io.IOException("I/O error") })
            assertEquals(BatchCleanupDecision.KEPT_UNKNOWN, r2)
            assertTrue("第二查失败绝不能删文件", File(d2, "f.bin").isFile)

            // 3. Both fail -> UNKNOWN kept
            val d3 = File(root, "b3").apply { mkdirs(); File(this, "f.bin").writeText("x") }
            val r3 = cleanupBatchOnlyIfUnreferenced(d3, countTaskRefs = { throw java.io.IOException("1") }, countSnapshotRefs = { throw java.io.IOException("2") })
            assertEquals(BatchCleanupDecision.KEPT_UNKNOWN, r3)
            assertTrue(File(d3, "f.bin").isFile)

            // 4. Referenced -> KEPT_REFERENCED
            val d4 = File(root, "b4").apply { mkdirs(); File(this, "f.bin").writeText("x") }
            val r4 = cleanupBatchOnlyIfUnreferenced(d4, countTaskRefs = { 1L }, countSnapshotRefs = { 0L })
            assertEquals(BatchCleanupDecision.KEPT_REFERENCED, r4)
            assertTrue(File(d4, "f.bin").isFile)

            // 5. Confirmed 0 and 0 -> DELETED_UNREFERENCED and directory removed
            val d5 = File(root, "b5").apply { mkdirs(); File(this, "f.bin").writeText("x") }
            val r5 = cleanupBatchOnlyIfUnreferenced(d5, countTaskRefs = { 0L }, countSnapshotRefs = { 0L })
            assertEquals(BatchCleanupDecision.DELETED_UNREFERENCED, r5)
            assertFalse("仅当两查均明确为 0 时才允许删除目录", d5.exists())
            Unit
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun writeFileToUriShaVerifiedPassesRealStrictModeZeroDiskViolationsOnMain(): Unit = runBlocking {
        val src = File(context.cacheDir, "strict-src-${UUID.randomUUID()}.bin").apply { writeBytes(ByteArray(512 * 1024) { (it % 199).toByte() }) }
        val dst = File(context.cacheDir, "strict-dst-${UUID.randomUUID()}.bin")
        val mainIo = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            withContext(Dispatchers.Main) {
                val old = StrictMode.getThreadPolicy()
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().penaltyLog().build())
                try {
                    val r = writeFileToUriShaVerified(
                        src, Uri.fromFile(dst),
                        openOutput = { u ->
                            if (Looper.myLooper() == Looper.getMainLooper()) mainIo.incrementAndGet()
                            object : java.io.FilterOutputStream(java.io.FileOutputStream(dst)) {
                                override fun write(b: ByteArray, off: Int, len: Int) {
                                    if (Looper.myLooper() == Looper.getMainLooper()) mainIo.incrementAndGet()
                                    out.write(b, off, len)
                                }
                            }
                        },
                        openInput = { u ->
                            if (Looper.myLooper() == Looper.getMainLooper()) mainIo.incrementAndGet()
                            object : java.io.FilterInputStream(java.io.FileInputStream(dst)) {
                                override fun read(b: ByteArray, off: Int, len: Int): Int {
                                    if (Looper.myLooper() == Looper.getMainLooper()) mainIo.incrementAndGet()
                                    return `in`.read(b, off, len)
                                }
                            }
                        },
                    )
                    assertTrue(r.reason, r.ok)
                } finally {
                    StrictMode.setThreadPolicy(old)
                }
            }
            assertEquals("StrictMode 开启下主线程磁盘 I/O 次数必须为 0", 0, mainIo.get())
        } finally {
            src.delete()
            dst.delete()
        }
        Unit
    }

    @Test
    fun n37FourSurfaceFormattersAllSurfaceMissingCountsNamesAndLegacyWarnings(): Unit {
        val normal = FullMigrationResult(true, "ok", 10, 200L, 4, externalFileCount = 12, externalMissingCount = 0L)
        val miss = FullMigrationResult(
            true, "ok", 10, 200L, 4, externalFileCount = 9, externalMissingCount = 3L,
            missingExternalNames = listOf("成绩单.pdf", "实验二.zip", "图3.png"),
        )
        val legacy = FullMigrationResult(
            true, "ok", 10, 200L, 4, externalFileCount = 0, externalMissingCount = 5L,
            missingExternalNames = listOf("老附件.pdf"),
            legacyFormatWarning = "该迁移包由旧版本（格式 v1）创建，未包含完整的聊天附件原文件（估算约 5 处可能无法打开）。",
        )

        val expOk = formatFullMigrationExportStatus(normal, savedOk = true)
        assertTrue(expOk.contains("校验"))
        assertFalse("无缺失时不得误报缺失警告：$expOk", expOk.contains("未打包"))

        val expMiss = formatFullMigrationExportStatus(miss, savedOk = true)
        assertTrue("导出界面必须显示 3 个缺失：$expMiss", expMiss.contains("3") && (expMiss.contains("缺失") || expMiss.contains("未能打包")))
        assertTrue("导出界面应列出缺失文件名：$expMiss", expMiss.contains("成绩单.pdf"))

        val verMiss = formatFullMigrationVerifyStatus(miss)
        assertTrue("预检界面必须显示缺失数与文件名：$verMiss", verMiss.contains("3") && verMiss.contains("成绩单.pdf"))

        val verLeg = formatFullMigrationVerifyStatus(legacy)
        assertTrue("预检旧包警告必须透出：$verLeg", verLeg.contains("旧版本") && verLeg.contains("未包含完整"))

        val resMissRehearsal = formatFullMigrationRestoreStatus(miss, rehearsal = true)
        assertTrue("演练结果必须带缺失统计与文件名：$resMissRehearsal", resMissRehearsal.contains("3") && resMissRehearsal.contains("成绩单.pdf"))

        val resLegReal = formatFullMigrationRestoreStatus(legacy, rehearsal = false)
        assertTrue("正式恢复结果必须带旧版本警告：$resLegReal", resLegReal.contains("旧版本") && resLegReal.contains("未包含完整"))

        val expFail = formatFullMigrationExportStatus(FullMigrationResult(false, "配额不足"), savedOk = false)
        assertTrue(expFail.contains("配额不足"))
        val expCopyFail = formatFullMigrationExportStatus(normal, savedOk = false)
        assertTrue(expCopyFail.contains("SHA-256") || expCopyFail.contains("未通过"))
    }
}

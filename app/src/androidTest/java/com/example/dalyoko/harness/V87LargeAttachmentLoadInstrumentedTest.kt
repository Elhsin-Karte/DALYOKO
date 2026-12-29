package com.example.dalyoko.harness

import android.os.StatFs
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.backup.BackupStatus
import com.example.dalyoko.data.backup.DalyokoBackupEngine
import com.example.dalyoko.data.backup.RestoreMode
import com.example.dalyoko.data.backup.WorkspaceBackupEngine
import com.example.dalyoko.data.local.*
import java.io.File
import java.util.Random
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87LargeAttachmentLoadInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun readVmStatusKb(key: String): Long {
        return runCatching {
            File("/proc/self/status").readLines().firstOrNull { it.startsWith(key) }?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
    }

    @Test
    fun oneGiBLowCompressibilityAttachmentBackupRestoreHashAndPeakMemory(): Unit = runBlocking {
        val stat = StatFs(context.filesDir.absolutePath)
        val freeBefore = stat.availableBytes
        assertTrue("模拟器 /data 可用空间不足 7.5 GB，拒绝伪造 1 GiB 结果（实际 ${freeBefore / 1_000_000_000.0} GB）", freeBefore >= 7_500_000_000L)

        val tag = UUID.randomUUID().toString().take(8)
        val srcDir = File(context.filesDir, "gb-load-src-$tag").apply { mkdirs() }
        val workDir = File(context.cacheDir, "gb-load-work-$tag").apply { mkdirs() }
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val backupFile = File(workDir, "one-gib.dalyoko")
        val restoredPaths = ArrayList<String>()
        val cacheRoot = context.cacheDir
        val stageBefore = cacheRoot.listFiles { f -> f.name.startsWith(".stage-attachments-") }?.map { it.name }?.toSet() ?: emptySet()

        try {
            val cid = "gb-c-$tag"
            srcDb.conversationDao().insert(ConversationEntity(cid, "1GB负载源会话", "u1", "offline", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("u1", cid, null, MessageRoles.USER, "大附件备份负载测试消息", createdAt = 1L))

            // 3 x 370 MiB = 1,163,919,360 bytes (~1.084 GiB / ~1.164 GB decimal) of PRNG bytes (compression ratio ~1:1).
            val perFile = 370L * 1024L * 1024L
            val rng = Random(20261229L)
            val buf = ByteArray(64 * 1024)
            val atts = ArrayList<AttachmentEntity>()
            val sourceSha = HashMap<String, String>()
            val tWrite0 = System.currentTimeMillis()
            for (i in 1..3) {
                val name = "big-binary-$i.bin"
                val f = File(srcDir, name)
                var left = perFile
                f.outputStream().buffered(256 * 1024).use { out ->
                    while (left > 0) {
                        val n = minOf(left, buf.size.toLong()).toInt()
                        rng.nextBytes(buf)
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
                srcDb.attachmentDao().insert(AttachmentEntity("att-gb-$i", cid, "u1", "fid-$i", name, "application/octet-stream", f.length(), f.absolutePath, isImage = false, createdAt = i.toLong()))
                sourceSha[name] = WorkspaceBackupEngine.sha256File(f)
                atts += srcDb.attachmentDao().getByMessage("u1").first { it.fileName == name }
            }
            val writeMs = System.currentTimeMillis() - tWrite0
            val totalSourceBytes = atts.sumOf { it.sizeBytes }
            assertTrue(totalSourceBytes >= 1_073_741_824L)

            val vmHwmBeforeKb = readVmStatusKb("VmHWM:")
            val engine = DalyokoBackupEngine(srcDb, context)
            val tExp0 = System.currentTimeMillis()
            val exp = engine.exportBackup(backupFile)
            val exportMs = System.currentTimeMillis() - tExp0
            assertTrue("1GB 导出失败：${exp.error}", exp.ok)
            assertEquals(BackupStatus.COMPLETE, exp.status)
            val backupBytes = backupFile.length()
            assertTrue("低压缩率随机附件导出的 zip 不应异常缩小（实际 ${backupBytes / 1_048_576} MiB）", backupBytes >= (totalSourceBytes * 0.85).toLong())

            val tVer0 = System.currentTimeMillis()
            val ver = engine.verifyBackup(backupFile)
            val verifyMs = System.currentTimeMillis() - tVer0
            assertTrue("1GB 备份校验失败：${ver.reason}", ver.ok)

            val tRest0 = System.currentTimeMillis()
            val rest = engine.restoreBackupIntoTarget(backupFile, dstDb, RestoreMode.INDEPENDENT_COPY)
            val restoreMs = System.currentTimeMillis() - tRest0
            assertTrue("1GB 独立副本恢复失败：${rest.reason}", rest.ok)

            val newConv = dstDb.conversationDao().getAll().single()
            assertNotEqualsPath(newConv.id, cid)
            val newAtts = dstDb.attachmentDao().getByConversation(newConv.id)
            assertEquals(3, newAtts.size)
            for (dstA in newAtts) dstA.localPath?.let { restoredPaths += it }
            for (srcA in atts) {
                val dstA = newAtts.first { it.fileName == srcA.fileName }
                assertEquals(srcA.sizeBytes, dstA.sizeBytes)
                assertTrue("恢复后附件 SHA-256 必须与源文件一致：${srcA.fileName}", WorkspaceBackupEngine.sha256File(File(dstA.localPath!!)) == sourceSha[srcA.fileName])
            }
            val vmHwmAfterKb = readVmStatusKb("VmHWM:")
            val peakRssMb = (maxOf(vmHwmBeforeKb, vmHwmAfterKb) / 1024.0)
            val freeAfterOps = StatFs(context.filesDir.absolutePath).availableBytes

            val jsonLine = buildJsonObject {
                put("evaluationKind", "EMULATOR_STREAMING_1GB_ATTACHMENT_BACKUP_RESTORE")
                put("disclaimer", "模拟器 2GB RAM 环境流式 IO 实测；非真机、非 1 万用户负载；测试后已清理大文件")
                put("sourceFiles", 3)
                put("sourceTotalBytes", totalSourceBytes)
                put("sourceTotalMiB", totalSourceBytes / 1048576)
                put("zipBackupBytes", backupBytes)
                put("zipSizeToSourceRatio", backupBytes.toDouble() / totalSourceBytes)
                put("writeSourceMs", writeMs)
                put("exportMs", exportMs)
                put("verifyMs", verifyMs)
                put("restoreIndependentCopyMs", restoreMs)
                put("allRestoredSha256Match", true)
                put("processVmHwmKbBefore", vmHwmBeforeKb)
                put("processVmHwmKbAfter", vmHwmAfterKb)
                put("approxPeakVmHwmMiB", peakRssMb / 1024.0)
                put("dataFreeBytesBeforeTest", freeBefore)
                put("dataFreeBytesAfterOpsBeforeCleanup", freeAfterOps)
            }.toString()
            println("V87_1GB_METRICS=$jsonLine")
        } finally {
            for (p in restoredPaths) runCatching { File(p).delete() }
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            srcDir.deleteRecursively()
            workDir.deleteRecursively()
            cacheRoot.listFiles { f -> f.name.startsWith(".stage-attachments-") && f.name !in stageBefore }.orEmpty().forEach { it.deleteRecursively() }
        }
        Unit
    }

    private fun assertNotEqualsPath(a: String, b: String) { assertTrue(a != b) }
}

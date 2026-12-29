package com.example.dalyoko.data.backup

import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceBackupEngineReviewJvmTest {
    private fun tempDir(tag: String): File {
        val f = File(System.getProperty("java.io.tmpdir"), "ws-review-$tag-${UUID.randomUUID()}")
        assertTrue(f.mkdirs())
        return f
    }

    @Test
    fun n3DotPartialPrefixedUserFilesAreBackedUpAndRestoredByteExact() = runBlocking {
        val root = tempDir("n3")
        try {
            val src = File(root, "src").apply { mkdirs() }
            val f1 = File(src, "ok.txt").apply { writeBytes("内容一-ok".toByteArray(Charsets.UTF_8)) }
            val f2 = File(src, ".partial-notes/a.txt").apply { parentFile?.mkdirs(); writeBytes("内容二-目录笔记".toByteArray(Charsets.UTF_8)) }
            val f3 = File(src, ".partial-draft").apply { writeBytes("内容三-草稿文件".toByteArray(Charsets.UTF_8)) }

            val zip = File(root, "ws.dalyoko-ws.zip")
            val exp = WorkspaceBackupEngine.exportWorkspaceBackup(zip, src)
            assertTrue("导出失败：${exp.reason}", exp.ok)
            assertEquals("用户 .partial- 前缀文件绝不可被静默跳过", 3, exp.fileCount)

            val ver = WorkspaceBackupEngine.verifyWorkspaceBackup(zip)
            assertTrue(ver.ok)

            val dst = File(root, "restored")
            val res = WorkspaceBackupEngine.restoreWorkspaceBackup(zip, dst)
            assertTrue("恢复失败：${res.reason}", res.ok)

            for (rel in listOf("ok.txt", ".partial-notes/a.txt", ".partial-draft")) {
                val original = File(src, rel)
                val restored = File(dst, rel)
                assertTrue("缺少恢复文件：$rel", restored.isFile)
                assertArrayEquals(original.readBytes(), restored.readBytes())
            }
            assertTrue(f1.exists() && f2.exists() && f3.exists())
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun undeclaredExtraFileEntryInsideZipIsRejectedByVerify() = runBlocking {
        val root = tempDir("extra-entry")
        try {
            val src = File(root, "src").apply { mkdirs() }
            File(src, "ok.txt").writeText("hello")
            val zip = File(root, "ws.zip")
            assertTrue(WorkspaceBackupEngine.exportWorkspaceBackup(zip, src).ok)

            val tampered = File(root, "tampered.zip")
            ZipFile(zip).use { zin ->
                ZipOutputStream(tampered.outputStream()).use { zout ->
                    val en = zin.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        zout.putNextEntry(ZipEntry(e.name))
                        zin.getInputStream(e).use { it.copyTo(zout) }
                        zout.closeEntry()
                    }
                    zout.putNextEntry(ZipEntry("files/undeclared-injected.txt"))
                    zout.write("injected".toByteArray())
                    zout.closeEntry()
                }
            }
            val v = WorkspaceBackupEngine.verifyWorkspaceBackup(tampered)
            assertFalse("未在清单声明的额外文件条目必须拒绝", v.ok)
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    private fun scriptedRename(vararg script: Boolean): (File, File) -> Boolean {
        var idx = 0
        return { from, to ->
            val allow = script.getOrElse(idx++) { true }
            if (allow) from.renameTo(to) else false
        }
    }

    private fun catchReplace(block: () -> Unit): BackupReplaceException {
        try {
            block()
        } catch (e: BackupReplaceException) {
            return e
        }
        throw AssertionError("预期抛出 BackupReplaceException，但未抛出")
    }

    @Test
    fun n4RollbackTwiceFailurePreservesBakAtRecoverablePathAndDistinctStatus() {
        val root = tempDir("n4-ff")
        try {
            val oldBytes = "OLD-VERIFIED-BACKUP-字节".toByteArray(Charsets.UTF_8)
            val newBytes = "NEW-CANDIDATE-字节".toByteArray(Charsets.UTF_8)
            val target = File(root, "target.zip").apply { writeBytes(oldBytes) }
            val tmp = File(root, "candidate.partial.tmp").apply { writeBytes(newBytes) }

            val e = catchReplace {
                WorkspaceBackupEngine.replaceTargetPreservingOld(tmp, target, scriptedRename(true, false, false))
            }
            assertEquals(ReplaceTargetStatus.REPLACED_ROLLBACK_FAILED, e.status)
            assertFalse(e.oldBackupRestored)
            assertFalse("未恢复时绝不可声称已恢复原备份：${e.message}", e.message.orEmpty().contains("已恢复原备份") || e.message.orEmpty().contains("已自动把旧备份恢复"))
            val preservedPath = e.preservedOldBackupPath
            assertTrue("必须给出可恢复的旧副本位置", preservedPath != null && preservedPath.contains(".bak-"))
            val bakFile = File(preservedPath!!)
            assertTrue(bakFile.isFile)
            assertArrayEquals(oldBytes, bakFile.readBytes())
            assertTrue("提示文案必须包含可恢复位置", e.message.orEmpty().contains(bakFile.name))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun n4RollbackSuccessRestoresOriginalPathContentAndReportsDistinctStatus() {
        val root = tempDir("n4-sfs")
        try {
            val oldBytes = "OLD-VERIFIED-BACKUP-字节2".toByteArray(Charsets.UTF_8)
            val newBytes = "NEW-CANDIDATE-字节2".toByteArray(Charsets.UTF_8)
            val target = File(root, "target.zip").apply { writeBytes(oldBytes) }
            val tmp = File(root, "candidate.partial.tmp").apply { writeBytes(newBytes) }

            val e = catchReplace {
                WorkspaceBackupEngine.replaceTargetPreservingOld(tmp, target, scriptedRename(true, false, true))
            }
            assertEquals(ReplaceTargetStatus.REPLACED_ROLLBACK_RESTORED, e.status)
            assertTrue(e.oldBackupRestored)
            assertArrayEquals("原路径内容必须与旧备份完全一致", oldBytes, target.readBytes())
            assertTrue(tmp.isFile)
            assertTrue("成功后不留 .bak 残留", root.listFiles()!!.none { it.name.contains(".bak-") })

            // Third case: first rename fails (成功/失败序列的起点失败) -> original target never moved
            val target2 = File(root, "target2.zip").apply { writeBytes(oldBytes) }
            val tmp2 = File(root, "candidate2.partial.tmp").apply { writeBytes(newBytes) }
            val e2 = catchReplace {
                WorkspaceBackupEngine.replaceTargetPreservingOld(tmp2, target2, scriptedRename(false))
            }
            assertEquals(ReplaceTargetStatus.STAGE_OLD_FAILED, e2.status)
            assertArrayEquals(oldBytes, target2.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun n4ExportOuterWrapperSurfacesExactBakPathAndNeverClaimsUnchangedWhenRollbackFailed() = runBlocking {
        val root = tempDir("n4-outer")
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            File(srcDir, "a.txt").writeText("第一版内容")
            val target = File(root, "keep.dalyoko-ws.zip")
            assertTrue(WorkspaceBackupEngine.exportWorkspaceBackup(target, srcDir).ok)
            val oldBytes = target.readBytes()

            File(srcDir, "b.txt").writeText("第二版新增文件")
            val r = WorkspaceBackupEngine.exportWorkspaceBackup(target, srcDir, renameOp = scriptedRename(true, false, false))
            assertFalse(r.ok)
            assertTrue("外层失败提示必须给出真实可恢复的 .bak 位置：${r.reason}", r.reason.contains(".bak-"))
            assertFalse("旧路径已不在原处时不得笼统声称旧备份在原路径未动：${r.reason}", r.reason.contains("旧备份与源目录未改动"))
            val baks = root.listFiles()!!.filter { it.name.startsWith(target.name + ".bak-") }
            assertEquals("必须且仅有一份完整旧备份 .bak", 1, baks.size)
            assertArrayEquals(oldBytes, baks.first().readBytes())
            assertTrue("该 .bak 仍是完整有效的旧备份", WorkspaceBackupEngine.verifyWorkspaceBackup(baks.first()).ok)
            assertEquals("源目录未被改动", 2, srcDir.listFiles()!!.size)
        } finally {
            root.deleteRecursively()
        }
        Unit
    }
}

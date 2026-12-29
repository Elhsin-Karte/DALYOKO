package com.example.dalyoko.data.backup

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.WorkspaceEntity
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V861ReviewFixesExtendedInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun seed(srcDb: AppDatabase, ws: File, convId: String = "rev-conv") {
        srcDb.conversationDao().insert(ConversationEntity(convId, "审查修复会话", "a1", "deepseek-chat", 100L, 200L))
        srcDb.messageDao().insertAll(listOf(
            MessageEntity("u1-$convId", convId, null, MessageRoles.USER, "问题正文", createdAt = 110L),
            MessageEntity("a1", convId, "u1-$convId", MessageRoles.ASSISTANT, "回答正文", createdAt = 120L),
        ))
        File(ws, "ok.txt").apply { parentFile?.mkdirs(); writeText("工作区原文内容", Charsets.UTF_8) }
    }

    @Test
    fun n2PreferenceFailurePartialSuccessRetryOnlyReadBackAndCancellation(): Unit = runBlocking {
        val settings = SettingsStore(context)
        val prevModel = settings.defaultModel.first()
        val prevStrict = settings.strictBudgetMode.first()
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "n2-fix-$tag").apply { mkdirs() }
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            seed(srcDb, File(work, "ws-src"))
            settings.setDefaultModel("n2-source-model-value")
            settings.setStrictBudgetMode(true)
            val zip = File(work, "src.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, File(work, "ws-src"), settings, context).ok)

            settings.setDefaultModel("n2-target-before-model")
            settings.setStrictBudgetMode(false)

            FullMigrationEngine.preferenceRestoreOverrideForTest = { _, _ -> throw java.io.IOException("注入偏好磁盘写入 IOException") }
            val r = FullMigrationEngine.restoreFullMigration(zip, dstDb, File(work, "ws-dst"), settings, applyPreferences = true)
            assertFalse("偏好写失败绝不能报告完整成功", r.ok)
            assertEquals(FullMigrationStatus.PARTIAL_PREFERENCES_FAILED, r.status)
            assertTrue(r.databaseAndWorkspaceRestored)
            assertTrue(r.failedPreferenceKeys.isNotEmpty())
            assertTrue("部分成功提示须说明库与文件已导入：${r.reason}", r.reason.contains("部分成功") && r.reason.contains("已完整导入"))
            assertEquals("数据库行已真实导入", 2, dstDb.messageDao().getByConversation("rev-conv").size)
            assertTrue("工作区文件已真实导入", File(work, "ws-dst/ok.txt").isFile)
            assertEquals("偏好未生效应保持目标原值", "n2-target-before-model", settings.defaultModel.first())

            // Retry ONLY preferences: DB and workspace must not be touched again (non-empty DB would reject full restore)
            FullMigrationEngine.preferenceRestoreOverrideForTest = null
            val retry = FullMigrationEngine.retryFullMigrationPreferences(zip, dstDb, settings)
            assertTrue("偏好重试应成功：${retry.reason}", retry.ok)
            assertEquals(FullMigrationStatus.COMPLETE, retry.status)
            assertEquals("n2-source-model-value", settings.defaultModel.first())
            assertTrue(settings.strictBudgetMode.first())
            assertEquals("重试后表行数不变", 1, dstDb.conversationDao().getAll().size)
            assertEquals(2, dstDb.messageDao().getByConversation("rev-conv").size)

            // Read-back mismatch must also be reported as partial failure, not silent success
            val dstDbB = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                FullMigrationEngine.preferenceRestoreOverrideForTest = { st, _ -> st.restoreWhitelistedPreferences(mapOf("default_model" to "str:wrong-value")) }
                val rb = FullMigrationEngine.restoreFullMigration(zip, dstDbB, File(work, "ws-dst-b"), settings, applyPreferences = true)
                assertFalse("回读值与源不一致必须判为部分失败", rb.ok)
                assertEquals(FullMigrationStatus.PARTIAL_PREFERENCES_FAILED, rb.status)
            } finally {
                dstDbB.close()
            }

            // CancellationException must propagate upward (never swallowed into ok=false or ignored)
            FullMigrationEngine.preferenceRestoreOverrideForTest = { _, _ -> throw CancellationException("test-cancel-restore") }
            val dstDbC = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                var propagated = false
                try {
                    FullMigrationEngine.restoreFullMigration(zip, dstDbC, File(work, "ws-dst-c"), settings, applyPreferences = true)
                } catch (ce: CancellationException) {
                    assertEquals("test-cancel-restore", ce.message)
                    propagated = true
                }
                assertTrue("restoreFullMigration 中偏好写入抛出的 CancellationException 必须向上传播", propagated)

                var propagatedRetry = false
                try {
                    FullMigrationEngine.retryFullMigrationPreferences(zip, dstDbC, settings)
                } catch (ce: CancellationException) {
                    propagatedRetry = true
                }
                assertTrue("retryFullMigrationPreferences 中的 CancellationException 必须向上传播", propagatedRetry)
            } finally {
                dstDbC.close()
            }
        } finally {
            FullMigrationEngine.preferenceRestoreOverrideForTest = null
            runCatching { settings.setDefaultModel(prevModel) }
            runCatching { settings.setStrictBudgetMode(prevStrict) }
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            work.deleteRecursively()
        }
    }

    @Test
    fun migrationRollbackPreservesExternalWritesAndDeletesOnlyUnchangedSelfFiles(): Unit = runBlocking {
        val settings = SettingsStore(context)
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "mig-rb-$tag").apply { mkdirs() }
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb2 = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val wsSrc = File(work, "ws-src")
        val wsTarget = File(work, "ws-target")
        val wsTarget2 = File(work, "ws-target2")
        try {
            seed(srcDb, wsSrc)
            File(wsSrc, "sub/b.txt").apply { parentFile?.mkdirs(); writeText("B-原始未改文件", Charsets.UTF_8) }
            val zip = File(work, "bundle.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, settings, context).ok)

            FullMigrationEngine.beforeDbCommitHookForTest = {
                File(wsTarget, "unrelated.txt").writeText("外部并发新增 unrelated", Charsets.UTF_8)
                File(wsTarget, "extra/keep.txt").apply { parentFile?.mkdirs(); writeText("外部并发新增子目录文件", Charsets.UTF_8) }
                File(wsTarget, "ok.txt").writeText("外部修改了迁移后的 ok.txt 内容", Charsets.UTF_8)
                throw IllegalStateException("注入：工作区发布后数据库提交前失败")
            }
            val r = FullMigrationEngine.restoreFullMigration(zip, dstDb, wsTarget, settings, applyPreferences = false)
            assertFalse(r.ok)
            assertEquals(FullMigrationStatus.FAILED, r.status)
            assertEquals("数据库事务必须完整回滚 0 行", 0, dstDb.conversationDao().getAll().size)
            assertEquals("外部写入 unrelated.txt 必须完整保留", "外部并发新增 unrelated", File(wsTarget, "unrelated.txt").readText(Charsets.UTF_8))
            assertEquals("外部新增子目录文件必须完整保留", "外部并发新增子目录文件", File(wsTarget, "extra/keep.txt").readText(Charsets.UTF_8))
            assertEquals("被外部修改过的迁移文件不得擅自删除", "外部修改了迁移后的 ok.txt 内容", File(wsTarget, "ok.txt").readText(Charsets.UTF_8))
            assertFalse("本次创建且未被外部修改的 sub/b.txt 应被回滚清理", File(wsTarget, "sub/b.txt").exists())
            assertTrue(r.preservedFilesDuringRollback.contains("unrelated.txt"))
            assertTrue(r.preservedFilesDuringRollback.contains("ok.txt"))
            assertTrue("提示须如实说明保留了外部文件：${r.reason}", r.reason.contains("保留") && r.reason.contains("unrelated.txt"))

            // Clean failure without external writes: target dir did not exist before -> removed completely
            FullMigrationEngine.beforeDbCommitHookForTest = {
                throw IllegalStateException("仅数据库失败，无外部写入")
            }
            val r2 = FullMigrationEngine.restoreFullMigration(zip, dstDb2, wsTarget2, settings, applyPreferences = false)
            assertFalse(r2.ok)
            assertFalse("无外部写入且目标原本不存在时，回滚后目标目录应完全清理", wsTarget2.exists())
            assertTrue(r2.preservedFilesDuringRollback.isEmpty())
            assertEquals(0, dstDb2.conversationDao().getAll().size)
        } finally {
            FullMigrationEngine.beforeDbCommitHookForTest = null
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            runCatching { dstDb2.close() }
            work.deleteRecursively()
        }
    }

    @Test
    fun defaultWorkspaceSeedRowCompatibleAndUserWorkspaceRejected(): Unit = runBlocking {
        val settings = SettingsStore(context)
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "mig-wsseed-$tag").apply { mkdirs() }
        val srcDb = AppDatabase.build(context, "mig-src-seed-$tag.db")
        val dstDb = AppDatabase.build(context, "mig-dst-seed-$tag.db")
        val dstDbUserWs = AppDatabase.build(context, "mig-dst-userws-$tag.db")
        val wsSrc = File(work, "ws-src")
        try {
            seed(srcDb, wsSrc)
            val srcWsCount = srcDb.openHelper.writableDatabase.query("SELECT COUNT(*) FROM workspaces").use { c -> c.moveToFirst(); c.getInt(0) }
            assertTrue("AppDatabase.build 应通过回调预置默认工作区行", srcWsCount >= 1)
            val dstWsCount = dstDb.openHelper.writableDatabase.query("SELECT COUNT(*) FROM workspaces").use { c -> c.moveToFirst(); c.getInt(0) }
            assertEquals("目标库也应有系统预置的默认工作区行", srcWsCount, dstWsCount)

            val zip = File(work, "seeded.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, settings, context).ok)
            assertTrue("含默认工作区系统行的包应通过校验", FullMigrationEngine.verifyFullMigration(zip, dstDb).ok)
            val r = FullMigrationEngine.restoreFullMigration(zip, dstDb, File(work, "ws-dst"), settings, applyPreferences = false)
            assertTrue("带系统默认工作区行的目标库应允许恢复且不发生主键冲突：${r.reason}", r.ok)
            assertEquals(1, dstDb.conversationDao().getAll().size)
            val dstWsCountAfter = dstDb.openHelper.writableDatabase.query("SELECT COUNT(*) FROM workspaces").use { c -> c.moveToFirst(); c.getInt(0) }
            assertEquals(srcWsCount, dstWsCountAfter)

            // User-created extra workspace in target must be treated as non-empty
            dstDbUserWs.openHelper.writableDatabase.execSQL("INSERT INTO workspaces (id, name, createdAt) VALUES ('user-custom-ws', '用户自定义工作区', 99)")
            val r2 = FullMigrationEngine.restoreFullMigration(zip, dstDbUserWs, File(work, "ws-dst2"), settings, applyPreferences = false)
            assertFalse("目标库有用户自建工作区时不能视为空库", r2.ok)
            assertTrue(r2.reason.contains("workspaces"))
            assertEquals(0, dstDbUserWs.conversationDao().getAll().size)
        } finally {
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            runCatching { dstDbUserWs.close() }
            runCatching { context.deleteDatabase("mig-src-seed-$tag.db") }
            runCatching { context.deleteDatabase("mig-dst-seed-$tag.db") }
            runCatching { context.deleteDatabase("mig-dst-userws-$tag.db") }
            work.deleteRecursively()
        }
    }

    @Test
    fun exportConcurrentWorkspaceOrPreferenceChangeAbortsAndPreservesOldTargetZip(): Unit = runBlocking {
        val settings = SettingsStore(context)
        val prevModel = settings.defaultModel.first()
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "mig-cons-$tag").apply { mkdirs() }
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val wsSrc = File(work, "ws-src")
        try {
            seed(srcDb, wsSrc)
            val bigFile = File(wsSrc, "big.txt").apply { writeText("0123456789".repeat(5000)) }
            val targetZip = File(work, "consistency.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(targetZip, srcDb, wsSrc, settings, context).ok)
            val oldSha = WorkspaceBackupEngine.sha256File(targetZip)

            FullMigrationEngine.afterSnapshotBeforeZipHookForTest = {
                bigFile.appendText("外部并发追加内容")
            }
            val r1 = FullMigrationEngine.exportFullMigration(targetZip, srcDb, wsSrc, settings, context)
            assertFalse("导出期间工作区文件被修改必须中止，不能产出跨时点拼接包", r1.ok)
            assertTrue("失败原因应说明并发修改/一致性：${r1.reason}", r1.reason.contains("并发修改") || r1.reason.contains("一致性"))
            assertEquals("已存在的旧备份目标文件字节不得被改变", oldSha, WorkspaceBackupEngine.sha256File(targetZip))

            FullMigrationEngine.afterSnapshotBeforeZipHookForTest = {
                settings.setDefaultModel("changed-mid-export-pref")
            }
            val r2 = FullMigrationEngine.exportFullMigration(targetZip, srcDb, wsSrc, settings, context)
            assertFalse("导出期间白名单偏好被并发修改也必须中止", r2.ok)
            assertEquals(oldSha, WorkspaceBackupEngine.sha256File(targetZip))
            assertTrue("临时 .partial 与表暂存目录必须全部清理", work.listFiles()!!.none { it.name.contains(".partial-") || it.name.startsWith(".fullmig-tables-") })

            // Normal export after mutation settles succeeds again
            FullMigrationEngine.afterSnapshotBeforeZipHookForTest = null
            assertTrue(FullMigrationEngine.exportFullMigration(targetZip, srcDb, wsSrc, settings, context).ok)
        } finally {
            FullMigrationEngine.afterSnapshotBeforeZipHookForTest = null
            runCatching { settings.setDefaultModel(prevModel) }
            runCatching { srcDb.close() }
            work.deleteRecursively()
        }
    }

    @Test
    fun largeMessagesTableExportVerifyRestoreRoundTripViaStreamingStageFiles(): Unit = runBlocking {
        val settings = SettingsStore(context)
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "mig-bigmsg-$tag").apply { mkdirs() }
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val wsSrc = File(work, "ws-src")
        val wsDst = File(work, "ws-dst")
        try {
            srcDb.conversationDao().insert(ConversationEntity("big-conv", "大表会话", null, "deepseek-chat", 1L, 1L))
            val body = "甲".repeat(1800)
            val batch = ArrayList<MessageEntity>(5000)
            for (i in 0 until 5_000) {
                batch += MessageEntity("bm-$i", "big-conv", null, MessageRoles.USER, "$i-$body", createdAt = i.toLong())
            }
            batch.chunked(500).forEach { srcDb.messageDao().insertAll(it) }

            val zip = File(work, "bigmsg.zip")
            val exp = FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, settings, context)
            assertTrue("大表流式暂存导出应成功：${exp.reason}", exp.ok)
            assertTrue("大表回读校验应成功", FullMigrationEngine.verifyFullMigration(zip, dstDb).ok)
            val rest = FullMigrationEngine.restoreFullMigration(zip, dstDb, wsDst, settings, applyPreferences = false)
            assertTrue("大表恢复应成功：${rest.reason}", rest.ok)
            assertEquals(5_000, dstDb.messageDao().getByConversation("big-conv").size)
        } finally {
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            work.deleteRecursively()
        }
    }

    private fun unusedWsType(t: WorkspaceEntity): String = t.id
}

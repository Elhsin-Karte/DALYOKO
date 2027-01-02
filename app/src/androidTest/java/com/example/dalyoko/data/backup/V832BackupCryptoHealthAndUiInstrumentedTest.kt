package com.example.dalyoko.data.backup

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.ui.settings.BackupRestoreDialog
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V832BackupCryptoHealthAndUiInstrumentedTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private suspend fun seedSource(name: String): Pair<AppDatabase, File> {
        val db = AppDatabase.build(context, name)
        val dir = File(context.cacheDir, "v832-bsrc-${UUID.randomUUID()}").apply { mkdirs() }
        db.conversationDao().insert(ConversationEntity("c-enc", "加密测试会话", "m3", "deepseek-flash", 1L, 3L))
        db.messageDao().insertAll(
            listOf(
                MessageEntity("m1", "c-enc", null, MessageRoles.USER, "普通提问", createdAt = 1L),
                MessageEntity("m2", "c-enc", "m1", MessageRoles.ASSISTANT, "ENC_CANARY_CHAT_SECRET_4242 绝密剧情设定", createdAt = 2L),
                MessageEntity("m3", "c-enc", "m2", MessageRoles.USER, "继续问题", createdAt = 3L),
            ),
        )
        val f = File(dir, "secret-data.bin").apply { writeBytes(byteArrayOf(9, 8, 7, 6, 5, 4)) }
        db.attachmentDao().insert(AttachmentEntity("a-enc", "c-enc", "m1", "f1", "secret-data.bin", "application/octet-stream", 6L, f.absolutePath, createdAt = 4L))
        return db to dir
    }

    @Test
    fun encryptedBackupServiceRoundTripRestoresExactContentAndHidesPlaintext() = runBlocking {
        val name1 = "enc-src-${UUID.randomUUID()}.db"
        val (srcDb, workDir) = seedSource(name1)
        val name2 = "enc-dst-${UUID.randomUUID()}.db"
        val dstDb = AppDatabase.build(context, name2)
        val outDir = File(context.cacheDir, "enc-out-${UUID.randomUUID()}").apply { mkdirs() }
        val healthStore = BackupHealthStore(context).also { it.clear() }
        try {
            val destEnc = File(outDir, "final.dalyoko.enc")
            val pwd = "my-vault-pass-2026".toCharArray()
            val summary = exportChatBackupToStreams(
                context = context, db = srcDb, workTmpDir = File(outDir, "work").apply { mkdirs() },
                openOutput = { destEnc.outputStream() }, openInput = { destEnc.inputStream() },
                encryptPassword = pwd, healthStore = healthStore,
            )
            assertTrue("加密备份导出服务应成功：${summary.reason}", summary.ok)
            assertTrue(summary.encrypted)
            assertTrue("目标加密文件应完成回读校验", summary.destinationVerified)
            assertEquals(1, summary.attachmentCount)
            assertTrue(DalyokoBackupCrypto.isEncryptedBackupFile(destEnc))
            val rawEncStr = String(destEnc.readBytes(), Charsets.ISO_8859_1)
            assertFalse("目标加密文件不得包含明文聊天哨兵", rawEncStr.contains("ENC_CANARY_CHAT_SECRET_4242"))

            val storedHealth = healthStore.load()
            assertNotNull("加密备份成功落盘回读验证后必须写入备份健康记录", storedHealth)
            assertTrue(storedHealth!!.encrypted)
            assertTrue(storedHealth.integrityVerifiedAtDestination)

            // Wrong password must fail and never touch source or target DBs.
            val wrongPlain = File(outDir, "wrong-dec.dalyoko").apply { writeText("PRE_EXISTING") }
            val wrong = DalyokoBackupCrypto.decryptEncryptedToPlain(destEnc, wrongPlain, "wrong-vault-pass-0000".toCharArray())
            assertFalse(wrong.ok)
            assertEquals("PRE_EXISTING", wrongPlain.readText())

            val decFile = File(outDir, "decrypted-valid.dalyoko")
            val dec = DalyokoBackupCrypto.decryptEncryptedToPlain(destEnc, decFile, "my-vault-pass-2026".toCharArray())
            assertTrue(dec.ok)
            val engine = DalyokoBackupEngine(srcDb, context)
            val verify = engine.verifyBackup(decFile)
            assertTrue("解密后的内部备份应通过引擎校验：${verify.reason}", verify.ok)
            val restore = engine.restoreBackupIntoTarget(decFile, dstDb, RestoreMode.MERGE_ORIGINAL_IDS)
            assertTrue("解密后的备份应完整恢复：${restore.reason}", restore.ok)
            assertEquals(3, dstDb.messageDao().getByConversation("c-enc").size)
            assertTrue(dstDb.messageDao().getByConversation("c-enc").any { it.content.contains("ENC_CANARY_CHAT_SECRET_4242") })
            assertEquals(1, dstDb.attachmentDao().getByConversation("c-enc").size)
        } finally {
            healthStore.clear()
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            context.deleteDatabase(name1)
            context.deleteDatabase(name2)
            workDir.deleteRecursively()
            outDir.deleteRecursively()
        }
    }

    @Test
    fun unencryptedExportVerifiesTargetAndFailedReadbackDoesNotRefreshHealth() = runBlocking {
        val name1 = "unenc-src-${UUID.randomUUID()}.db"
        val (srcDb, workDir) = seedSource(name1)
        val outDir = File(context.cacheDir, "unenc-out-${UUID.randomUUID()}").apply { mkdirs() }
        val healthStore = BackupHealthStore(context).also { it.clear() }
        try {
            val dest = File(outDir, "good.dalyoko")
            val okSummary = exportChatBackupToStreams(
                context = context, db = srcDb, workTmpDir = File(outDir, "work1").apply { mkdirs() },
                openOutput = { dest.outputStream() }, openInput = { dest.inputStream() },
                encryptPassword = null, healthStore = healthStore,
            )
            assertTrue("未加密导出应成功：${okSummary.reason}", okSummary.ok)
            assertFalse(okSummary.encrypted)
            assertTrue(okSummary.destinationVerified)
            assertTrue(DalyokoBackupEngine(srcDb, context).verifyBackup(dest).ok)
            val h1 = healthStore.load()
            assertNotNull(h1)
            assertTrue(h1!!.integrityVerifiedAtDestination)
            val firstSuccessTime = h1.lastSuccessAtMs
            assertTrue(firstSuccessTime > 0L)

            Thread.sleep(30)
            val dest2 = File(outDir, "corrupted-at-dst.dalyoko")
            val badSummary = exportChatBackupToStreams(
                context = context, db = srcDb, workTmpDir = File(outDir, "work2").apply { mkdirs() },
                openOutput = { dest2.outputStream() },
                openInput = { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) },
                encryptPassword = null, healthStore = healthStore,
            )
            assertFalse("目标回读不一致时必须整体报告导出校验失败", badSummary.ok)
            assertEquals("最终目标位置未通过回读校验时绝不能刷新上次成功备份时间！", firstSuccessTime, healthStore.load()!!.lastSuccessAtMs)
        } finally {
            healthStore.clear()
            runCatching { srcDb.close() }
            context.deleteDatabase(name1)
            workDir.deleteRecursively()
            outDir.deleteRecursively()
        }
    }

    @Test
    fun backupDialogShowsFriendlyTermsDetailsToggleHealthCardAndEncryptionControls() {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        try {
            composeRule.setContent {
                com.example.dalyoko.ui.theme.DalyokoTheme(darkTheme = false) {
                    BackupRestoreDialog(container = container, onClose = {})
                }
            }
            composeRule.onNodeWithText("创建聊天备份").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("保存后将自动检查文件是否完整", substring = true).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("选择备份文件并先检查完整性", substring = true).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("查看详细信息").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("备份健康状态").performScrollTo().assertIsDisplayed()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithText("上次成功备份：", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("上次成功备份：", substring = true).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("未纳入备份的工作区文件", substring = true).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("密码加密备份", substring = true).performScrollTo().assertIsDisplayed()

            composeRule.onNodeWithText("查看详细信息").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("一致性事务快照", substring = true).performScrollTo().assertIsDisplayed()
        } finally {
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            kotlinx.coroutines.runBlocking { container.appScope.coroutineContext[kotlinx.coroutines.Job]?.let { it.cancelAndJoin() } }
            runCatching { db.close() }
        }
    }

    @Test
    fun unencryptedExportSummaryReportsPartialCoverageWithFriendlyLabel() = runBlocking {
        val name1 = "part-src-${UUID.randomUUID()}.db"
        val (srcDb, workDir) = seedSource(name1)
        val outDir = File(context.cacheDir, "part-out-${UUID.randomUUID()}").apply { mkdirs() }
        val healthStore = BackupHealthStore(context).also { it.clear() }
        try {
            val missingPath = File(workDir, "missing-extra.bin").absolutePath
            srcDb.attachmentDao().insert(
                AttachmentEntity("a-missing", "c-enc", "m1", "f2", "missing-extra.bin", "application/octet-stream", 20L, missingPath, createdAt = 5L),
            )
            val dest = File(outDir, "partial.dalyoko")
            val summary = exportChatBackupToStreams(
                context = context, db = srcDb, workTmpDir = File(outDir, "work").apply { mkdirs() },
                openOutput = { dest.outputStream() }, openInput = { dest.inputStream() },
                encryptPassword = null, healthStore = healthStore,
            )
            assertTrue(summary.ok)
            assertTrue("有 1 个附件缺失时必须标记 partialCoverage", summary.partialCoverage)
            assertEquals(1, summary.missingAttachments.size)
            assertEquals("a-missing", summary.missingAttachments.first().id)
            val st = healthStore.load()!!
            assertEquals("部分备份同样按目标回读结果记录健康状态（1 个文件已打包）", st.attachmentCount >= 1L, true)
        } finally {
            healthStore.clear()
            runCatching { srcDb.close() }
            context.deleteDatabase(name1)
            workDir.deleteRecursively()
            outDir.deleteRecursively()
        }
    }
}

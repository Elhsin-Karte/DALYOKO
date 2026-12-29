package com.example.dalyoko.harness

import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.importer.DeepSeekExportImporter
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.listLeafSummaries
import com.example.dalyoko.data.local.reconstructBranchPath
import androidx.compose.material3.MaterialTheme
import com.example.dalyoko.ui.chat.BudgetChoiceDialog
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StrictAttachmentBudgetUiAndExampleInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun strictUnboundedDialogShowsSpecificGuidanceWithoutMisleadingShrinkOrTopUp() {
        var dismissed = false
        composeRule.setContent {
            MaterialTheme {
                BudgetChoiceDialog(
                    error = BudgetExceededException(
                        "NO_UPPER_BOUND_STRICT",
                        "严格预算模式下无法可靠估算文档/图片/远程附件的 Token 上界，已暂停发送。",
                        "run:r-ui", 1_000_000L, 900_000L,
                    ),
                    onStopAndKeep = {}, onShrinkScope = {}, onAddBudget = {},
                    onDismiss = { dismissed = true },
                )
            }
        }
        composeRule.onNodeWithText("严格预算保护：已在上传前暂停").assertIsDisplayed()
        composeRule.onNodeWithText("远程文件 ID 很短", substring = true).assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("缩减范围（最近 20 条并重新预览）").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("本次追加预算").fetchSemanticsNodes().size)
        composeRule.onNodeWithText("关闭").performClick()
        assertTrue(dismissed)
    }

    @Test
    fun readmeExampleZipImportsTwoConversationsAndBranchesCleanly(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val tmpZip = File(context.cacheDir, "sample-deepseek-export-test-${System.currentTimeMillis()}.zip")
        try {
            testAssets.open("sample-deepseek-export.zip").use { input ->
                tmpZip.outputStream().use { out -> input.copyTo(out) }
            }
            val importer = DeepSeekExportImporter(context, db, SettingsStore(context))
            val summary = importer.importFromUri(Uri.fromFile(tmpZip))
            assertEquals(0, summary.failed)
            assertTrue(summary.failures.isEmpty())
            assertEquals(2, summary.conversations)
            assertEquals(0, summary.attachments)

            val convs = db.conversationDao().getAll()
            assertEquals(2, convs.size)
            val c1 = convs.first { it.title == "合成示例：理想稀溶液与拉乌尔定律" }
            val c2 = convs.first { it.title == "合成示例：期末复习计划" }
            val r1 = db.messageDao().getByConversation(c1.id)
            val r2 = db.messageDao().getByConversation(c2.id)
            assertEquals(6, r1.size)
            assertEquals(4, r2.size)
            assertEquals(0, summary.messages - 10)

            val leaves = listLeafSummaries(r1, c1.currentLeafId)
            assertEquals(2, leaves.size)
            val currentBranch = reconstructBranchPath(r1, c1.currentLeafId)
            assertEquals(4, currentBranch.size)
            assertTrue(currentBranch.last().content.contains("不能。溶质也有挥发性时"))

            val idOf = r1.associate { it.sourceMessageId to it.id }
            val m105 = r1.first { it.sourceMessageId == "105" }
            assertEquals(idOf["102"], m105.parentId)
            assertEquals(idOf["101"], r1.first { it.sourceMessageId == "102" }.parentId)
            assertEquals(null, r1.first { it.sourceMessageId == "101" }.parentId)
        } finally {
            tmpZip.delete()
            db.close()
        }
    }
}

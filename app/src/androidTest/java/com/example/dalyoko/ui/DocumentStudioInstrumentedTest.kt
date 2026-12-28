package com.example.dalyoko.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.document.DocxCodec
import com.example.dalyoko.data.document.PdfExporter
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.ui.studio.DocumentStudioScreen
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentStudioInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun studioLoadsMarkdownEditsUndoesPreviewsAndSavesDocxToWorkspace() {
        val ws = WorkspaceFiles.appWorkspace()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val inputRel = "studio-test-input.md"
        val outputRel = "studio-test-saved.docx"
        ws.restoreBytes(inputRel, "# 原标题\n\n正文内容".toByteArray(Charsets.UTF_8))
        ws.deleteFile(outputRel)
        try {
            val container = AppContainer(context, db)
            composeRule.setContent {
                DocumentStudioScreen(container = container, initialWorkspacePath = inputRel, onBack = {})
            }
            composeRule.waitUntil(timeoutMillis = 8_000) {
                composeRule.onAllNodesWithText("# 原标题", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("导出 PDF").assertIsDisplayed()
            composeRule.onNodeWithText("导出 Word").assertIsDisplayed()
            composeRule.onNodeWithText("存到工作区").assertIsDisplayed()

            composeRule.onNodeWithText("加粗").performClick()
            composeRule.waitUntil(timeoutMillis = 3_000) {
                composeRule.onAllNodesWithText("**加粗文字**", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("撤销").performClick()
            composeRule.waitUntil(timeoutMillis = 3_000) {
                composeRule.onAllNodesWithText("**加粗文字**", substring = true).fetchSemanticsNodes().isEmpty()
            }

            composeRule.onNodeWithText("实时预览").performClick()
            composeRule.onNodeWithText("原标题").assertIsDisplayed()
            composeRule.onNodeWithText("编辑 Markdown").performClick()

            composeRule.onNodeWithText("存到工作区").performClick()
            composeRule.onNodeWithText("保存到 App 工作区").assertIsDisplayed()
            composeRule.onNodeWithText(inputRel).performTextReplacement(outputRel)
            composeRule.onNodeWithText("保存").performClick()

            composeRule.waitUntil(timeoutMillis = 8_000) {
                runCatching { ws.resolve(outputRel).isFile }.getOrDefault(false)
            }
            Thread.sleep(300)
            val saved = ws.readBytesIfExists(outputRel)!!
            val readBack = DocxCodec.readToMarkdown(ByteArrayInputStream(saved))
            assertTrue("expected heading in saved docx: $readBack", readBack.contains("# 原标题"))
            assertTrue("expected body in saved docx: $readBack", readBack.contains("正文内容"))
        } finally {
            ws.deleteFile(inputRel)
            ws.deleteFile(outputRel)
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            db.close()
        }
    }

    @Test
    fun studioPdfModeLoadsPagesDeletesAndResets() {
        val ws = WorkspaceFiles.appWorkspace()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val pdfRel = "studio-test-multi.pdf"
        val out = ByteArrayOutputStream()
        val longMd = buildString {
            appendLine("# PDF 页面管理测试")
            appendLine()
            repeat(140) { appendLine("第 $it 行内容，用于撑出多页 PDF 以便测试删页与页序调整功能。") }
        }
        PdfExporter.exportMarkdownToPdf(longMd, "pdf-test", out)
        ws.restoreBytes(pdfRel, out.toByteArray())
        try {
            val container = AppContainer(context, db)
            composeRule.setContent {
                DocumentStudioScreen(container = container, initialWorkspacePath = pdfRel, onBack = {})
            }
            composeRule.waitUntil(timeoutMillis = 10_000) {
                composeRule.onAllNodesWithText("导出为新 PDF", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("合并 PDF…").assertIsDisplayed()
            composeRule.onNodeWithText("插入文本页…").assertIsDisplayed()

            composeRule.onAllNodesWithText("删除")[0].performClick()
            composeRule.waitUntil(timeoutMillis = 3_000) {
                composeRule.onAllNodesWithText("有未导出修改", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("重置页序").performClick()
            composeRule.waitUntil(timeoutMillis = 3_000) {
                composeRule.onAllNodesWithText("有未导出修改", substring = true).fetchSemanticsNodes().isEmpty()
            }
            assertFalse(composeRule.onAllNodesWithText("有未导出修改", substring = true).fetchSemanticsNodes().isNotEmpty())
        } finally {
            ws.deleteFile(pdfRel)
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            db.close()
        }
    }
}

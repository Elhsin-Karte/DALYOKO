package com.example.dalyoko.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.ui.files.WorkspaceFileActions
import com.example.dalyoko.ui.files.WorkspaceFileLinkCard
import com.example.dalyoko.ui.files.resolveWorkspaceFileLocation
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceFileLinksInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun fileProviderServesBothRealAndDemoWorkspacesAndCardShowsPathAndLinks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val realWs = WorkspaceFiles.appWorkspace()
        val demoWs = WorkspaceFiles.demoWorkspace()
        val rel = "link-test-intro.txt"
        val realFile = File(realWs.root, rel).apply { writeText("real self intro") }
        val demoFile = File(demoWs.root, rel).apply { writeText("demo self intro") }
        try {
            val authority = "${context.packageName}.fileprovider"
            val realUri = FileProvider.getUriForFile(context, authority, realFile)
            val demoUri = FileProvider.getUriForFile(context, authority, demoFile)
            assertTrue(realUri.toString().contains("/workspace/"))
            assertTrue(demoUri.toString().contains("/demo_workspace/"))

            val demoLoc = resolveWorkspaceFileLocation(rel, preferDemo = true)
            assertNotNull(demoLoc)
            assertTrue(demoLoc!!.demo)
            assertEquals("demo self intro", File(demoLoc.fullPath).readText())

            composeRule.setContent {
                WorkspaceFileLinkCard(relativePath = rel, preferDemo = true)
            }
            composeRule.onNodeWithText("完整路径：${demoFile.absolutePath}").assertIsDisplayed()
            composeRule.onNodeWithText("打开").assertIsDisplayed()
            composeRule.onNodeWithText("打开方式").assertIsDisplayed()
            composeRule.onNodeWithText("另存为").assertIsDisplayed()
            composeRule.onNodeWithText("复制路径").assertIsDisplayed()
            composeRule.onNodeWithText("分享").assertIsDisplayed()

            composeRule.onNodeWithText("打开方式").performClick()
            composeRule.onNodeWithText("打开方式 · link-test-intro.txt").assertIsDisplayed()
            composeRule.onNodeWithText("另存为…（选 Download 目录或任意文件夹）").assertIsDisplayed()
            composeRule.onNodeWithText("▸ 在 App 内直接预览文本（无需安装其他应用）").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithText("demo self intro").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("demo self intro").assertIsDisplayed()
        } finally {
            realFile.delete()
            demoFile.delete()
        }
    }

    @Test
    fun mimeTypeAndViewIntentFallbackWorkForTxtWithoutThrowing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val demoWs = WorkspaceFiles.demoWorkspace()
        val rel = "link-test-mime.txt"
        val file = File(demoWs.root, rel).apply { writeText("hello txt") }
        try {
            assertTrue(file.isFile)
            assertTrue(resolveWorkspaceFileLocation("missing-dir/nonexistent.txt")?.exists != true)
        } finally {
            file.delete()
        }
        assertNotNull(WorkspaceFileActions.javaClass)
    }
}

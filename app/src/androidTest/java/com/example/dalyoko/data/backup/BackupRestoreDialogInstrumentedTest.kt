package com.example.dalyoko.data.backup

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.ui.settings.BackupRestoreDialog
import kotlinx.coroutines.cancel
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupRestoreDialogInstrumentedTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun dialogRendersBackupAndVerifiedRestoreEntryPoints() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        try {
            composeRule.setContent {
                com.example.dalyoko.ui.theme.DalyokoTheme(darkTheme = false) {
                    BackupRestoreDialog(container = container, onClose = {})
                }
            }
            composeRule.onNodeWithText(".dalyoko 聊天记录完整备份与恢复", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("绝不导出 API Key", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("不读取应用凭据库", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("选择位置导出 .dalyoko", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("选择 .dalyoko 备份文件并先校验完整性", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("关闭").assertIsDisplayed()
            assertTrue(container.database.isOpen)
        } finally {
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            container.appScope.cancel()
            db.close()
        }
    }
}

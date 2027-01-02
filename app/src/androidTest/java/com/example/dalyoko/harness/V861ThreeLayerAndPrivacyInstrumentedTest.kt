package com.example.dalyoko.harness

import android.os.Bundle
import android.view.WindowManager
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.MainActivity
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.backup.*
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V861ThreeLayerAndPrivacyInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun workspaceBackupRoundTripZipSlipNonEmptyTargetAndQuotaProtection(): Unit = runBlocking {
        val work = File(context.cacheDir, "ws-eng-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val src = File(work, "src").apply { mkdirs() }
            val f1 = File(src, "实验报告 最终版.txt").apply { writeText("实验成果正文12345\n".repeat(20), Charsets.UTF_8) }
            val f2 = File(src, "data/原始测量.csv").apply { parentFile?.mkdirs(); writeText("x,y\n1,2\n", Charsets.UTF_8) }
            val f3 = File(src, "notes/附录.md").apply { parentFile?.mkdirs(); writeText("# 附录\n参考文献", Charsets.UTF_8) }
            val expected = mapOf(
                "实验报告 最终版.txt" to WorkspaceBackupEngine.sha256File(f1),
                "data/原始测量.csv" to WorkspaceBackupEngine.sha256File(f2),
                "notes/附录.md" to WorkspaceBackupEngine.sha256File(f3),
            )
            val zip = File(work, "out.dalyoko-ws.zip")
            val exp = WorkspaceBackupEngine.exportWorkspaceBackup(zip, src)
            assertTrue("导出失败：${exp.reason}", exp.ok)
            assertEquals(3, exp.fileCount)
            assertTrue(WorkspaceBackupEngine.verifyWorkspaceBackup(zip).ok)

            val dst = File(work, "restored-ws")
            val rest = WorkspaceBackupEngine.restoreWorkspaceBackup(zip, dst)
            assertTrue("恢复失败：${rest.reason}", rest.ok)
            for ((rel, sha) in expected) {
                val rf = File(dst, rel)
                assertTrue(rf.isFile)
                assertEquals(sha, WorkspaceBackupEngine.sha256File(rf))
            }
            val again = WorkspaceBackupEngine.restoreWorkspaceBackup(zip, dst)
            assertFalse("非空目录再次恢复必须被拒绝", again.ok)
            assertEquals(expected.getValue("实验报告 最终版.txt"), WorkspaceBackupEngine.sha256File(File(dst, "实验报告 最终版.txt")))

            // Zip-slip malicious archive: manifest path ../evil.txt must be rejected.
            val evilZip = File(work, "evil.dalyoko-ws.zip")
            val evilBytes = "pwn".toByteArray()
            val evilSha = WorkspaceBackupEngine.sha256File(f3).let { _ ->
                java.security.MessageDigest.getInstance("SHA-256").digest(evilBytes).joinToString("") { "%02x".format(it) }
            }
            ZipOutputStream(evilZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("files/../evil.txt")); zos.write(evilBytes); zos.closeEntry()
                val manifest = buildJsonObject {
                    put("kind", WorkspaceBackupEngine.KIND); put("formatVersion", 1)
                    put("files", buildJsonArray { add(buildJsonObject { put("path", "../evil.txt"); put("size", evilBytes.size); put("sha256", evilSha) }) })
                }.toString()
                zos.putNextEntry(ZipEntry(WorkspaceBackupEngine.MANIFEST_ENTRY)); zos.write(manifest.toByteArray(Charsets.UTF_8)); zos.closeEntry()
            }
            assertFalse(WorkspaceBackupEngine.verifyWorkspaceBackup(evilZip).ok)
            val evilTarget = File(work, "evil-target")
            val evilRest = WorkspaceBackupEngine.restoreWorkspaceBackup(evilZip, evilTarget)
            assertFalse(evilRest.ok)
            assertFalse(File(work, "evil.txt").exists())

            // Quota exhaustion must never destroy pre-existing valid backup target.
            val oldBackup = File(work, "old-protected.dalyoko-ws.zip")
            assertTrue(WorkspaceBackupEngine.exportWorkspaceBackup(oldBackup, src).ok)
            val oldShaBefore = WorkspaceBackupEngine.sha256File(oldBackup)
            val smallSrc = File(work, "small-src").apply { mkdirs() }
            File(smallSrc, "a.bin").writeBytes(ByteArray(4_096) { (it % 251).toByte() })
            val quotaRes = WorkspaceBackupEngine.exportWorkspaceBackup(oldBackup, smallSrc, simulateQuotaBytes = 64L)
            assertFalse(quotaRes.ok)
            assertEquals(oldShaBefore, WorkspaceBackupEngine.sha256File(oldBackup))
            assertTrue(WorkspaceBackupEngine.verifyWorkspaceBackup(oldBackup).ok)
            assertEquals(0, work.listFiles { f -> f.name.contains(".partial-") }.orEmpty().size)
        } finally {
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun pinDisableFilterCompactAndEditablePreviewAndEditPersist(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        var vm: ChatViewModel? = null
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!container.isDemoModeActive()) delay(30) }
            val cid = "pin-filt-c"
            val msgs = listOf(
                MessageEntity("u1", cid, null, MessageRoles.USER, "提问1 背景内容", createdAt = 1),
                MessageEntity("a1", cid, "u1", MessageRoles.ASSISTANT, "回答1 背景内容", createdAt = 2),
                MessageEntity("u2", cid, "a1", MessageRoles.USER, "提问2 背景内容", createdAt = 3),
                MessageEntity("a2", cid, "u2", MessageRoles.ASSISTANT, "回答2 背景内容", createdAt = 4),
            )
            db.conversationDao().insert(ConversationEntity(cid, "固定事实过滤", "a2", "offline", 1L, 1L))
            db.messageDao().insertAll(msgs)
            db.contextPinDao().upsert(ContextPinEntity("pin-a", cid, "约束_ALPHA_12345", "u1", "a2", 10L))
            db.contextPinDao().upsert(ContextPinEntity("pin-b", cid, "约束_BETA_67890", "u2", "a2", 11L))

            val model = ChatViewModel(container, cid, fresh = false)
            vm = model
            model.updatePinText("pin-b", "约束_BETA_更新版")
            withTimeout(5_000) { while (db.contextPinDao().getByConversation(cid).first { it.id == "pin-b" }.text != "约束_BETA_更新版") delay(40) }

            model.setPinDisabled("pin-a", true)
            withTimeout(5_000) { while ("pin-a" !in container.settingsStore.disabledContextPinIds.first()) delay(40) }

            val preview = model.computePreviewBundle().first.rootUserText
            assertTrue("编辑器预览应包含已编辑的新固定文本", preview.contains("约束_BETA_更新版"))
            assertFalse("编辑器预览不得包含已失效固定事实", preview.contains("约束_ALPHA_12345"))

            model.compactContext()
            withTimeout(20_000) {
                while (model.compacting.value || db.contextCheckpointMetaDao().getLatestForConversation(cid) == null) delay(60)
            }
            assertEquals(null, model.localError.value)
            val leaf = db.conversationDao().get(cid)!!.currentLeafId
            val rootText = reconstructPath(db.messageDao().getByConversation(cid), leaf).first().content
            assertTrue("普通压缩根消息应包含未失效固定事实", rootText.contains("约束_BETA_更新版"))
            assertFalse("普通压缩根消息不得包含已失效固定事实", rootText.contains("约束_ALPHA_12345"))

            model.setPinDisabled("pin-a", false)
            withTimeout(5_000) { while ("pin-a" in container.settingsStore.disabledContextPinIds.first()) delay(40) }
        } finally {
            vm?.let { runCatching { it.viewModelScope.cancel() } }
            runCatching { container.settingsStore.setDemoMode(prevDemo) }
            delay(150)
            db.close()
        }
        Unit
    }

    @Test
    fun flagSecureWindowFlagFollowsPreferenceFlowAndWhitelistExcludesSecrets(): Unit = runBlocking {
        val settings = (context.applicationContext as com.example.dalyoko.DalyokoApplication).container.settingsStore
        val prevFlag = settings.privacySecureScreenEnabled.first()
        val prevStrict = settings.strictBudgetMode.first()
        val apiKeyStore = (context.applicationContext as com.example.dalyoko.DalyokoApplication).container.apiKeyStore
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            settings.setPrivacySecureScreenEnabled(false)
            settings.setStrictBudgetMode(true)
            apiKeyStore.save("sk-canary-wl-778899", DEEPSEEK_PROFILE_ID)
            val exported = settings.exportWhitelistedPreferences()
            assertEquals("bool:true", exported["strict_budget_mode"])
            val allSerialized = exported.toString()
            assertFalse(allSerialized.contains("sk-canary"))
            assertFalse(allSerialized.contains("provider_profiles"))
            for ((k, v) in exported) {
                when (k) {
                    "context_window_tokens", "max_output_tokens_budget" ->
                        assertTrue(v.startsWith("int:") && v.removePrefix("int:").toIntOrNull() != null)
                    else -> assertFalse(k.lowercase().contains("key") || k.lowercase().contains("token"))
                }
            }

            scenario = ActivityScenario.launch(MainActivity::class.java)
            Thread.sleep(600)
            settings.setPrivacySecureScreenEnabled(true)
            withTimeout(5_000) {
                var found = false
                while (!found) {
                    scenario!!.onActivity { activity: MainActivity -> found = (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0 }
                    if (!found) delay(50)
                }
            }
            settings.setPrivacySecureScreenEnabled(false)
            withTimeout(5_000) {
                var cleared = false
                while (!cleared) {
                    scenario!!.onActivity { activity: MainActivity -> cleared = (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) == 0 }
                    if (!cleared) delay(50)
                }
            }
        } finally {
            runCatching { scenario?.close() }
            runCatching { settings.setPrivacySecureScreenEnabled(prevFlag) }
            runCatching { settings.setStrictBudgetMode(prevStrict) }
            runCatching { apiKeyStore.clear(DEEPSEEK_PROFILE_ID) }
        }
        Unit
    }
}

package com.example.dalyoko.harness

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgW3StartupAndTerminalSeamTest {

    @Test
    fun startupRecoveryCompletesAfterDbRecoveryAndInitialSettingsLoaded() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = SettingsStore(context)
        val prevDemo = settings.demoModeEnabled.first()
        val customId = "agst_" + System.currentTimeMillis().toString().takeLast(8)
        val profile = ProviderProfile(id = customId, type = ProviderType.OPENAI_COMPAT, label = "启动测试档案", baseUrl = "https://example.com/v1/", defaultModel = "m1")
        val dbName = "agw3_start_${UUID.randomUUID()}.db"
        val db = AppDatabase.build(context, dbName)
        var container: AppContainer? = null
        try {
            settings.setDemoMode(true)
            settings.upsertProviderProfile(profile)
            val c = AppContainer(context, database = db)
            container = c
            withTimeout(25_000) { c.awaitStartupRecoveryForTest() }
            c.recovered.await()
            assertEquals(true, c.isDemoModeActive())
            assertEquals("启动恢复完成时已加载持久化的自定义服务商列表", profile.label, c.profileForIdOrNull(customId)?.label)
        } finally {
            container?.appScope?.cancel()
            runCatching { settings.deleteProviderProfile(customId) }
            runCatching { settings.setDemoMode(prevDemo) }
            runCatching { db.close() }
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun terminalCancellationAlsoTerminatesSpawnedBackgroundLoop() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tag = "agw3canc" + System.currentTimeMillis()
        val dir = File(context.filesDir, "agw3_cancel_$tag").apply { mkdirs() }
        val ws = WorkspaceFiles(dir)
        val hbName = "hb_$tag.log"
        val hbFile = File(dir, hbName)
        val cmd = "( i=0; while [ \$i -lt 120 ]; do echo x >> '$hbName'; i=\$((i+1)); sleep 0.05; done ) & echo started; sleep 30"
        try {
            val tool = TerminalRunTool(timeoutMillis = 25_000L, workspaceProvider = { ws })
            val job = launch { tool.execute("""{"command":${JsonPrimitive(cmd)}}""") }
            withTimeout(4_000) { while (!hbFile.exists() || hbFile.length() == 0L) delay(30) }
            job.cancelAndJoin()
            delay(200L)
            val s1 = if (hbFile.exists()) hbFile.length() else 0L
            delay(700L)
            val s2 = if (hbFile.exists()) hbFile.length() else 0L
            assertTrue("取消前心跳应已开始写入", s1 > 0L)
            assertEquals("协程取消后派生的后台循环子进程仍继续写文件", s1, s2)
        } finally {
            runCatching {
                ProcessBuilder("/system/bin/sh", "-c", "pkill -f $tag 2>/dev/null; pkill -f $hbName 2>/dev/null; true").start().waitFor(3, TimeUnit.SECONDS)
            }
            dir.deleteRecursively()
        }
    }
}

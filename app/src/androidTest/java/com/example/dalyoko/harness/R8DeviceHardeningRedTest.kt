package com.example.dalyoko.harness

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ApiKeyStore
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.KeyLoadFailureKind
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R8DeviceHardeningRedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun r8Bug1QuickExitDoesNotRunRedundantTreeKillScansOrSleep() = runBlocking {
        val dir = File(context.cacheDir, "r8-term-quick-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            val ws = WorkspaceFiles(dir)
            val tool = TerminalRunTool(timeoutMillis = 10_000L, workspaceProvider = { ws })
            tool.execute("""{"command":"echo warmup"}""")
            TerminalRunTool.procScanCountForTest.set(0)
            TerminalRunTool.treeKillSleepCountForTest.set(0)
            val out = tool.execute("""{"command":"echo ok"}""")
            val scans = TerminalRunTool.procScanCountForTest.get()
            val sleeps = TerminalRunTool.treeKillSleepCountForTest.get()
            assertTrue("正常 echo 命令应成功退出，实际=$out", out.startsWith("exit=0\n"))
            assertEquals("正常快速退出在 finally 不得再做进程树 sleep(40)", 0, sleeps)
            assertTrue("正常快速退出最多保留 1 次残留子进程检查扫描，不得叠加 finally 树杀双扫描，实际扫描=$scans 次", scans <= 1)
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }

    private class FakeTrackingProcess : Process() {
        val streamClosed = BooleanArray(3)
        var timedWaitCalled = false
        var timedWaitTimeoutMs: Long = -1L

        private val outStream = object : ByteArrayOutputStream() {
            override fun close() {
                streamClosed[0] = true
                super.close()
            }
        }
        private val inStream = object : ByteArrayInputStream(ByteArray(0)) {
            override fun close() {
                streamClosed[1] = true
                super.close()
            }
        }
        private val errStream = object : ByteArrayInputStream(ByteArray(0)) {
            override fun close() {
                streamClosed[2] = true
                super.close()
            }
        }

        override fun getOutputStream(): OutputStream = outStream
        override fun getInputStream(): InputStream = inStream
        override fun getErrorStream(): InputStream = errStream
        override fun waitFor(): Int {
            timedWaitCalled = true
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            timedWaitCalled = true
            timedWaitTimeoutMs = unit.toMillis(timeout)
            return true
        }
        override fun exitValue(): Int = 0
        override fun destroy() {}
        override fun isAlive(): Boolean = false
    }

    @Test
    fun r8Bug1SpawnedKillHelperWaitsAndClosesAllStreams() {
        val fake = FakeTrackingProcess()
        TerminalRunTool.killPidSafely(
            999_999,
            spawnExternalKill = { fake },
            isPidRunning = { true },
        )
        assertTrue("spawn 的 kill 子进程必须 waitFor 回收，不得留下僵尸进程", fake.timedWaitCalled)
        assertTrue("所有标准输入/输出/错误流必须关闭防 FD 泄漏，实际=${fake.streamClosed.toList()}", fake.streamClosed.all { it })
        Unit
    }

    @Test
    fun r8Bug4DeleteTreeDoesNotFollowSymlinkOutsideAndCleansNonWritableSubdirs() = runBlocking {
        withContext(Dispatchers.IO) {
            val tag = "r8-del-" + UUID.randomUUID().toString().take(8)
            val rootDir = File(context.filesDir, tag).apply { mkdirs() }
            val outsideDir = File(rootDir.parentFile, tag + "-outside").apply { mkdirs() }
            val sentinel = File(outsideDir, "keep-sentinel.txt").apply { writeText("KEEP_ME_OUTSIDE") }
            val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val wsRoot = File(rootDir, "ws").apply { mkdirs() }
                val resultRoot = File(rootDir, "results").apply { mkdirs() }
                val mgr = com.example.dalyoko.harness.trial.TrialManager(
                    db = db,
                    scope = scope,
                    baseWorkspaceProvider = { WorkspaceFiles(wsRoot) },
                    runBranchExecutor = { _, _, _ -> throw IllegalStateException("not used") },
                    trialWorkRootProvider = { File(rootDir, "work") },
                    trialResultRootProvider = { resultRoot },
                )
                val tree = File(resultRoot, "branch-delete-test").apply { mkdirs() }
                val lockedSub = File(tree, "lockedSub").apply { mkdirs() }
                File(lockedSub, "inner.txt").writeText("INNER")
                File(tree, "normal.txt").writeText("NORMAL")
                val linkDir = File(tree, "linkToOutside")
                Files.createSymbolicLink(linkDir.toPath(), outsideDir.toPath())
                lockedSub.setWritable(false, true)

                val m = com.example.dalyoko.harness.trial.TrialManager::class.java.declaredMethods
                    .first { it.name == "makeTreeWritableAndDelete" }.apply { isAccessible = true }
                m.invoke(mgr, tree)

                assertTrue("符号链接指向的外部目录文件绝不可被递归删除", sentinel.isFile && sentinel.readText() == "KEEP_ME_OUTSIDE")
                assertFalse("目标删除树必须完整删除（含只读子目录内容），残留=${tree.listFiles()?.toList()}", tree.exists())
                assertTrue("外部目录本身应仍存在", outsideDir.isDirectory)
            } finally {
                scope.cancel()
                runCatching { rootDir.walkTopDown().forEach { it.setWritable(true, true) } }
                runCatching { rootDir.deleteRecursively() }
                runCatching { outsideDir.deleteRecursively() }
                runCatching { db.close() }
            }
        }
        Unit
    }

    private fun stringPrefsProxy(value: String): SharedPreferences =
        Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getString" -> value
                "contains" -> true
                else -> null
            }
        } as SharedPreferences

    @Test
    fun lowApiKeyStoreLoadDoesNotSwallowVirtualMachineError() = runBlocking {
        withContext(Dispatchers.IO) {
            val store = ApiKeyStore(context)
            val pid = "r8err" + UUID.randomUUID().toString().replace("-", "").take(8)
            store.prefsOverrideForTest = stringPrefsProxy("AAAA")
            store.keyForLoadHookForTest = { throw OutOfMemoryError("injected-vm-error-for-catch-test") }
            val ex = runCatching { store.load(pid) }.exceptionOrNull()
            assertTrue("OutOfMemoryError/VirtualMachineError 必须向上传播不得被吞成普通读取失败，实际异常=$ex", ex is OutOfMemoryError)
            assertEquals(KeyLoadFailureKind.NONE, store.lastLoadFailureKind(pid))
        }
        Unit
    }

    @Test
    fun lowApiKeyStoreLoadStillCatchesTransientExceptionControl() = runBlocking {
        withContext(Dispatchers.IO) {
            val store = ApiKeyStore(context)
            val pid = "r8exc" + UUID.randomUUID().toString().replace("-", "").take(8)
            store.prefsOverrideForTest = stringPrefsProxy("AAAA")
            store.keyForLoadHookForTest = { throw IllegalStateException("simulated-transient-keystore-error") }
            val out = store.load(pid)
            assertNull("普通异常仍按降级读取失败返回 null（不崩溃）", out)
            assertTrue(store.lastLoadFailureKind(pid) != KeyLoadFailureKind.NONE)
        }
        Unit
    }

    @Test
    fun lowQueueAttachmentHashReadFailureShowsReadFailedNotModified() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val dir = File(context.cacheDir, "r8-l5-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        val f = File(dir, "unreadable-note.txt").apply { writeText("HASH_CONTENT_12345") }
        var coord: TaskCoordinator? = null
        try {
            c.recovered.await()
            s.setDemoMode(true)
            kotlinx.coroutines.withTimeout(5_000) { while (!c.isDemoModeActive()) kotlinx.coroutines.delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            val cid = UUID.randomUUID().toString()
            db.conversationDao().insert(ConversationEntity(cid, "L5哈希读取文案", null, "deepseek-chat", 1L, 1L))

            val stamp = AttachmentStamp(
                id = "st-unread",
                fileName = f.name,
                localPath = f.absolutePath,
                sizeBytes = f.length(),
                sha256 = sha256Hex(f),
                isImage = false,
                remoteFileId = null,
            )
            val base = c.sendSnapshotManager.createQueuedSnapshot(
                conversationId = cid,
                draftText = "检查附件读取错误文案",
                draftAttachments = emptyList(),
                model = "deepseek-chat",
                thinking = "low",
                permissionMode = AgentPermissionMode.CHAT,
                profileId = DEEPSEEK_PROFILE_ID,
                previousRunId = null,
                expectedLeaf = null,
            )
            db.sendSnapshotDao().upsert(base.copy(attachmentManifestJson = encodeAttachmentStamps(listOf(stamp))))

            assertTrue("前置：文件先 chmod 不可读后 open 必须失败", f.setReadable(false, false) || !f.canRead())
            assertFalse("前置条件：chmod 后文件确实不可读（保证 hash 抛 I/O 错）", f.canRead())

            val fakeCoord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                        ModelResponse("不应启动模型")
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            coord = fakeCoord
            val drainer = ChatQueueDrainer(c, scope)
            val started = drainer.sendSnapshotNow(base.id, fakeCoord)
            assertFalse("附件哈希读取失败应保持 fail-closed 不启动发送", started)
            val review = drainer.pendingManualDiffReview.value
            assertNotNull("差异确认弹窗数据应已发布", review)
            val item = review!!.diffs.firstOrNull { it.field == "attachment:st-unread" }
            assertNotNull("应有该附件的差异项，实际 diffs=${review.diffs}", item)
            assertTrue(
                "哈希读取失败文案应说明读取失败而非误报内容已修改，实际 after=${item!!.after}",
                item.after.contains("读取失败") && !item.after.contains("内容已修改"),
            )
        } finally {
            f.setReadable(true, false)
            runCatching { c.appScope.cancel() }
            runCatching { scope.cancel() }
            runCatching { s.setDemoMode(prevDemo) }
            runCatching { s.selectActiveProvider(prevProvider, prevModel) }
            runCatching { db.close() }
            dir.deleteRecursively()
        }
        Unit
    }
}

package com.example.dalyoko.harness

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.BUILT_IN_DEEPSEEK_PROFILE
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.dataStore
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.PersistentDraftDao
import com.example.dalyoko.data.local.PersistentDraftEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.FileSnapshotEntity
import com.example.dalyoko.data.local.encodeToolCalls
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SimilarPatternIntegrityInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Suppress("UNCHECKED_CAST")
    private fun restorePref(prefs: MutablePreferences, key: Preferences.Key<*>, value: Any?) {
        if (value != null) prefs[key as Preferences.Key<Any>] = value
    }

    private suspend fun restoreDataStoreSnapshot(snapshot: Map<Preferences.Key<*>, Any>) {
        context.dataStore.edit { prefs ->
            prefs.clear()
            snapshot.forEach { (k, v) -> restorePref(prefs, k, v) }
        }
    }

    private fun testProfile(id: String, model: String = "model-$id") = ProviderProfile(
        id = id, type = ProviderType.OPENAI_COMPAT, label = "测试 $id",
        baseUrl = "https://$id.example.com/v1", defaultModel = model,
    )

    private fun testRule(id: String) = PriceRule(
        ruleId = id, providerMatch = "OPENAI_COMPAT", modelPattern = "model-*",
        currency = "CNY", cacheMissMicrosPerMillion = 2_000_000L, outputMicrosPerMillion = 8_000_000L,
        fxRateToCny = "1",
    )

    @Test
    fun settingsCorruptProfilesNeverOverwrittenByModelChangeUpsertOrDelete(): Unit = runBlocking {
        val snapshot = context.dataStore.data.first().asMap()
        val settings = SettingsStore(context)
        val key = stringPreferencesKey("provider_profiles_json")
        val pA = testProfile("tp-a-integrity")
        val pB = testProfile("tp-b-integrity")
        val pC = testProfile("tp-c-integrity")
        try {
            settings.upsertProviderProfile(pA)
            settings.upsertProviderProfile(pB)
            settings.selectActiveProvider(pA.id, pA.defaultModel)
            assertEquals(2, settings.providerProfiles.first().count { it.id.startsWith("tp-") })

            val corruptRaw = "{\"broken\": ["
            context.dataStore.edit { it[key] = corruptRaw }

            val r1 = runCatching { settings.setDefaultModel("model-switched") }
            assertTrue("底层配置 JSON 损坏时 setDefaultModel 必须拒绝静默重写", r1.isFailure)
            assertEquals("setDefaultModel 不得把损坏的 profiles 原文覆盖成空数组", corruptRaw, context.dataStore.data.first()[key])

            val r2 = runCatching { settings.upsertProviderProfile(pC) }
            assertTrue("底层配置 JSON 损坏时 upsertProviderProfile 必须中止而不是清空其他服务商", r2.isFailure)
            assertEquals(corruptRaw, context.dataStore.data.first()[key])

            val r3 = runCatching { settings.deleteProviderProfile(pB.id) }
            assertTrue("底层配置 JSON 损坏时 deleteProviderProfile 必须中止而不是写回空表", r3.isFailure)
            assertEquals(corruptRaw, context.dataStore.data.first()[key])
        } finally {
            restoreDataStoreSnapshot(snapshot)
        }
    }

    @Test
    fun settingsCorruptPriceRulesNeverOverwrittenByUpsertOrDelete(): Unit = runBlocking {
        val snapshot = context.dataStore.data.first().asMap()
        val settings = SettingsStore(context)
        val key = stringPreferencesKey("custom_price_rules_json")
        try {
            settings.upsertCustomPriceRule(testRule("rule-a-integrity"))
            settings.upsertCustomPriceRule(testRule("rule-b-integrity"))

            val corruptRaw = "not-a-json-array"
            context.dataStore.edit { it[key] = corruptRaw }

            val r1 = runCatching { settings.upsertCustomPriceRule(testRule("rule-c-integrity")) }
            assertTrue("价目规则 JSON 损坏时新增必须中止而不是覆盖为单条", r1.isFailure)
            assertEquals(corruptRaw, context.dataStore.data.first()[key])

            val r2 = runCatching { settings.deleteCustomPriceRule("rule-a-integrity") }
            assertTrue("价目规则 JSON 损坏时删除单条必须中止而不是清空全部", r2.isFailure)
            assertEquals(corruptRaw, context.dataStore.data.first()[key])
        } finally {
            restoreDataStoreSnapshot(snapshot)
        }
    }

    @Test
    fun sendSnapshotCorruptAttachmentManifestBlocksValidateAndBuildPlan(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        val af = File(context.cacheDir, "snap-att-${UUID.randomUUID()}.txt").apply { writeText("attachment payload") }
        val cid = "snap-int-${UUID.randomUUID().toString().take(8)}"
        try {
            settings.setDemoMode(true)
            val conv = ConversationEntity(cid, "附件快照会话", null, BUILT_IN_DEEPSEEK_PROFILE.defaultModel, 1L, 1L)
            db.conversationDao().insert(conv)
            val attId = UUID.randomUUID().toString()
            val att = AttachmentEntity(
                id = attId, conversationId = cid, messageId = "draft", fileId = attId,
                fileName = af.name, mimeType = "text/plain", sizeBytes = af.length(),
                localPath = af.absolutePath, isImage = false, createdAt = System.currentTimeMillis(),
            )
            val plan = planTurn(
                id = cid, conversation = conv, all = emptyList(), attachments = listOf(att),
                text = "请分析附件", drafts = listOf(att), model = BUILT_IN_DEEPSEEK_PROFILE.defaultModel,
                thinking = "off", taskMode = false, permissionMode = AgentPermissionMode.CHAT,
                providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val snap = container.sendSnapshotManager.createFromPlan(plan, status = SendSnapshotStatuses.QUEUED)

            // Positive control: untouched valid manifest still passes and keeps attachment.
            val okReason = container.sendSnapshotManager.validate(snap.id, checkBranchAnchor = false, checkActiveProfile = false)
            assertNull("合法快照不应被新校验误伤：$okReason", okReason)
            val okPlan = container.sendSnapshotManager.buildPlanForSnapshot(snap)
            assertTrue("合法快照构建计划必须保留附件", okPlan.selectedFiles.isNotEmpty())

            for (corrupt in listOf("{not-json", "", "{}", "null")) {
                val badSnap = snap.copy(attachmentManifestJson = corrupt)
                db.sendSnapshotDao().upsert(badSnap)
                val reason = container.sendSnapshotManager.validate(badSnap.id, checkBranchAnchor = false, checkActiveProfile = false)
                assertNotNull("附件清单损坏 ($corrupt) 绝不能通过准入校验当成无附件消息发送", reason)
                val built = runCatching { container.sendSnapshotManager.buildPlanForSnapshot(badSnap) }
                assertTrue("附件清单损坏 ($corrupt) 时 buildPlanForSnapshot 必须抛错拒绝漏发附件", built.isFailure)
            }
        } finally {
            settings.setDemoMode(prevDemo)
            container.appScope.cancel()
            db.close()
            af.delete()
        }
    }

    @Test
    fun turnPlanCorruptToolCallsJsonRefusesInsteadOfDroppingToolResults(): Unit = runBlocking {
        fun buildPlan(toolJson: String?) = TurnPlan(
            conversationId = "c-tc", expectedLeaf = "u1", isNew = false,
            preferredModel = BUILT_IN_DEEPSEEK_PROFILE.defaultModel, thinking = "off", taskMode = true,
            path = listOf(
                MessageEntity("u0", "c-tc", null, MessageRoles.USER, "读一下文件", createdAt = 1L),
                MessageEntity("a1", "c-tc", "u0", MessageRoles.ASSISTANT, "", toolCallsJson = toolJson, reasoningContent = "思考", createdAt = 2L),
                MessageEntity("t1", "c-tc", "a1", MessageRoles.TOOL, "文件正文结果", toolCallId = "call_1", createdAt = 3L),
                MessageEntity("u1", "c-tc", "t1", MessageRoles.USER, "继续总结", createdAt = 4L),
            ),
            files = emptyList(), insertUser = false, permissionMode = AgentPermissionMode.AUTO_EDIT,
        )

        val validPlan = buildPlan(encodeToolCalls(listOf(ToolCall("call_1", "files_read", "{}"))))
        val validOut = validPlan.toRequestMessages { _, _ -> "unused" }
        assertTrue(validOut.any { it.role == AgentRole.TOOL && it.toolCallId == "call_1" })

        val badPlan = buildPlan("{corrupt-tool-calls")
        val res = runCatching { badPlan.toRequestMessages { _, _ -> "unused" } }
        assertTrue("toolCallsJson 损坏时绝不能解码成空 toolCalls 再丢弃后续 TOOL 结果发送", res.isFailure)
        assertTrue("抛出信息应明确指向工具调用记录损坏：${res.exceptionOrNull()?.message}",
            res.exceptionOrNull()?.message.orEmpty().contains("工具调用"))
    }

    @Test
    fun rollbackMissingPreImageBytesNeverTruncatesOriginalFile() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "rb-integrity-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            db.conversationDao().insert(ConversationEntity("c-rb1", "t", null, "m", 1L, 1L))
            db.agentRunDao().insert(AgentRunEntity(id = "rb1", conversationId = "c-rb1", userMessageId = "m-rb1", status = RunStatuses.COMPLETED, modelId = "m", startedAt = 1L))
            ws.restoreBytes("doc.txt", "CURRENT_GOOD_BYTES".toByteArray(Charsets.UTF_8))
            db.fileSnapshotDao().insertIgnore(
                FileSnapshotEntity(
                    id = "snap-null-pre", runId = "rb1", relativePath = "doc.txt",
                    existedBefore = true, content = null, createdAt = 1L,
                ),
            )
            val res = FileRollbackManager(db) { ws }.rollback("rb1")
            assertEquals("existedBefore=true 但快照字节为 null 时绝不能写 0 字节覆盖原文件",
                "CURRENT_GOOD_BYTES", String(ws.readBytesIfExists("doc.txt")!!, Charsets.UTF_8))
            assertEquals(0, res.restored)
            assertTrue(res.errors.isNotEmpty())
            assertNull("未成功恢复的快照不得标记为已回滚", db.fileSnapshotDao().getForPath("rb1", "doc.txt")?.rolledBackAt)

            // Positive control: intact snapshot restores exact bytes and marks rolled back.
            db.conversationDao().insert(ConversationEntity("c-rb2", "t", null, "m", 1L, 1L))
            db.agentRunDao().insert(AgentRunEntity(id = "rb2", conversationId = "c-rb2", userMessageId = "m-rb2", status = RunStatuses.COMPLETED, modelId = "m", startedAt = 1L))
            ws.restoreBytes("ok.txt", "EDITED_CONTENT".toByteArray(Charsets.UTF_8))
            db.fileSnapshotDao().insertIgnore(
                FileSnapshotEntity(
                    id = "snap-ok-pre", runId = "rb2", relativePath = "ok.txt",
                    existedBefore = true, content = "ORIGINAL_PRE".toByteArray(Charsets.UTF_8), createdAt = 1L,
                ),
            )
            db.fileOperationDao().insertIgnore(
                com.example.dalyoko.data.local.FileOperationEntity(
                    id = "op-rb2-ok", runId = "rb2", conversationId = "c-rb2",
                    workspaceKey = ws.root.canonicalPath, relativePath = "ok.txt", toolName = "files_write",
                    existedBefore = true, preHash = sha256HexBytes("ORIGINAL_PRE".toByteArray(Charsets.UTF_8)),
                    expectedPostHash = sha256HexBytes("EDITED_CONTENT".toByteArray(Charsets.UTF_8)),
                    actualPostHash = sha256HexBytes("EDITED_CONTENT".toByteArray(Charsets.UTF_8)),
                    commitState = FileCommitState.COMMITTED, createdAt = 1L, updatedAt = 1L, snapshotId = "snap-ok-pre",
                ),
            )
            val okRes = FileRollbackManager(db) { ws }.rollback("rb2")
            assertEquals(1, okRes.restored)
            assertEquals("ORIGINAL_PRE", String(ws.readBytesIfExists("ok.txt")!!, Charsets.UTF_8))
            assertNotNull(db.fileSnapshotDao().getForPath("rb2", "ok.txt")?.rolledBackAt)
        } finally {
            runCatching { db.close() }
            rootDir.deleteRecursively()
        }
    }

    private class FakeDraftDao : PersistentDraftDao {
        val rows = ConcurrentHashMap<String, PersistentDraftEntity>()
        val getCalls = AtomicInteger(0)
        val upsertCalls = AtomicInteger(0)
        val deletedKeys = ConcurrentLinkedQueue<String>()
        var getHandler: (suspend (Int, String) -> PersistentDraftEntity?)? = null
        var upsertHandler: (suspend (PersistentDraftEntity) -> Unit)? = null

        fun peek(id: String): PersistentDraftEntity? = rows[id]

        override suspend fun upsert(entity: PersistentDraftEntity) {
            upsertCalls.incrementAndGet()
            val h = upsertHandler
            if (h != null) h(entity) else rows[entity.conversationId] = entity
        }

        override suspend fun get(conversationId: String): PersistentDraftEntity? {
            val n = getCalls.incrementAndGet()
            val h = getHandler
            return if (h != null) h(n, conversationId) else rows[conversationId]
        }

        override fun observe(conversationId: String): Flow<PersistentDraftEntity?> = flowOf(rows[conversationId])
        override suspend fun getAll(): List<PersistentDraftEntity> = rows.values.toList()
        override suspend fun delete(conversationId: String) {
            deletedKeys.add(conversationId)
            rows.remove(conversationId)
        }
    }

    private fun makeStagedFileAttachment(tag: String): Pair<AttachmentEntity, File> {
        val f = File(context.cacheDir, "draft-att-${tag}-${UUID.randomUUID()}.txt").apply { writeText("draft payload $tag") }
        val id = "draft-att-$tag"
        return AttachmentEntity(
            id = id, conversationId = "", messageId = "", fileId = "restored-$id",
            fileName = f.name, mimeType = "text/plain", sizeBytes = f.length(),
            localPath = f.absolutePath, isImage = false, createdAt = 1L,
        ) to f
    }

    @Test
    fun draftSlowRestoreNeverDeletedByInitialEmptyDebounceSave() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val fake = FakeDraftDao()
        val store = PersistentDraftStore(fake)
        val key = "draft-slow-${UUID.randomUUID().toString().take(8)}"
        val (att, file) = makeStagedFileAttachment("slow")
        val stagedJson = PersistentDraftStore.serializeStaged(listOf(att))
        fake.rows[key] = PersistentDraftEntity(key, "磁盘上的完整草稿正文", stagedJson, null, 1L)
        fake.getHandler = { _, id ->
            delay(500)
            fake.rows[id]
        }
        var vm: ChatViewModel? = null
        try {
            vm = ChatViewModel(container, key, fresh = false, draftStoreOverride = store)
            delay(950)
            assertFalse("初始空草稿防抖落盘绝不能删除磁盘草稿", fake.deletedKeys.contains(key))
            assertNotNull("磁盘草稿行必须仍然存在", fake.peek(key))
            assertEquals("磁盘上的完整草稿正文", vm.draft.value)
            assertEquals(listOf(att.id), vm.staged.value.map { it.id })
        } finally {
            vm?.viewModelScope?.cancel()
            container.appScope.cancel()
            db.close()
            file.delete()
        }
    }

    @Test
    fun draftRestoreUsesSingleSnapshotNeverMixesTextAndAttachmentsFromDifferentVersions() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val fake = FakeDraftDao()
        val store = PersistentDraftStore(fake)
        val key = "draft-mix-${UUID.randomUUID().toString().take(8)}"
        val (attA, fileA) = makeStagedFileAttachment("A")
        val (attB, fileB) = makeStagedFileAttachment("B")
        val rowA = PersistentDraftEntity(key, "版本A文本", PersistentDraftStore.serializeStaged(listOf(attA)), null, 1L)
        val rowB = PersistentDraftEntity(key, "版本B文本", PersistentDraftStore.serializeStaged(listOf(attB)), null, 2L)
        fake.rows[key] = rowA
        fake.getHandler = { n, _ -> if (n == 1) rowA else rowB }
        var vm: ChatViewModel? = null
        try {
            vm = ChatViewModel(container, key, fresh = false, draftStoreOverride = store)
            withTimeoutOrNull(2_000) { while (vm.draft.value.isBlank()) delay(25) }
            delay(350)
            assertEquals("草稿文本与暂存附件必须来自同一次数据库快照读取，不得分两次查库跨版本混拼", 1, fake.getCalls.get())
            assertEquals("版本A文本", vm.draft.value)
            assertEquals(listOf(attA.id), vm.staged.value.map { it.id })
        } finally {
            vm?.viewModelScope?.cancel()
            container.appScope.cancel()
            db.close()
            fileA.delete()
            fileB.delete()
        }
    }

    @Test
    fun draftFlushOlderSlowWriteCannotOverwriteNewerDraftOutOfOrder() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val fake = FakeDraftDao()
        val store = PersistentDraftStore(fake)
        val key = "draft-order-${UUID.randomUUID().toString().take(8)}"
        fake.rows[key] = PersistentDraftEntity(key, "", "[]", null, 1L)
        fake.upsertHandler = { entity ->
            if (entity.text == "OLD_SLOW") delay(350) else delay(10)
            fake.rows[entity.conversationId] = entity
        }
        var vm: ChatViewModel? = null
        try {
            vm = ChatViewModel(container, key, fresh = false, draftStoreOverride = store)
            withTimeoutOrNull(2_000) { while (fake.getCalls.get() == 0) delay(20) }
            delay(100)

            withContext(Dispatchers.Main) {
                vm.draft.value = "OLD_SLOW"
                vm.flushDraftToDisk()
                vm.draft.value = "NEW_FAST"
                vm.flushDraftToDisk()
            }

            withTimeoutOrNull(3_000) { while (fake.upsertCalls.get() < 2) delay(25) }
            delay(650)
            assertEquals("先调用的慢写绝不能覆盖后调用的新草稿", "NEW_FAST", fake.peek(key)?.text)
        } finally {
            vm?.viewModelScope?.cancel()
            container.appScope.cancel()
            db.close()
        }
    }
}

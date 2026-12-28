package com.example.dalyoko.harness

import android.content.ContentValues
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ArtifactDeliveryChannels
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.FileSnapshotEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunAcceptanceStatuses
import com.example.dalyoko.data.local.RunArtifactStatuses
import com.example.dalyoko.data.local.TrialBranchEntity
import com.example.dalyoko.data.local.TrialFileChangeEntity
import com.example.dalyoko.data.local.TrialGroupEntity
import com.example.dalyoko.ui.chat.RunAcceptanceSheet
import com.example.dalyoko.ui.settings.DataIntegrityAuditDialog
import com.example.dalyoko.ui.theme.DalyokoTheme
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * V8.1 cross-module integration tests: real Room DB + real filesystem WorkspaceFiles +
 * real RunAcceptanceManager / FileSearchTools / DataIntegrityAudit, plus real Compose UI flow.
 */
@RunWith(AndroidJUnit4::class)
class V81AcceptanceAndSearchIntegrationTest {
    @get:Rule val composeRule = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private suspend fun seedRun(db: AppDatabase, runId: String, cid: String) {
        db.conversationDao().insert(ConversationEntity(cid, "V8.1 集成会话", "u-$runId", "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity("u-$runId", cid, null, MessageRoles.USER, "生成验收文件", model = "deepseek-flash", createdAt = 1L, status = "COMPLETED"))
        db.agentRunDao().insert(AgentRunEntity(runId, cid, "u-$runId", "COMPLETED", null, "deepseek-flash", 1L, 2L, true))
    }

    private fun newWs(tag: String): WorkspaceFiles =
        WorkspaceFiles(File(context.cacheDir, "v81-$tag-${UUID.randomUUID()}").apply { mkdirs() })

    private fun newAcceptanceManager(
        db: AppDatabase, ws: WorkspaceFiles,
        executor: suspend (TurnPlan) -> MissingRunExecOutcome = { MissingRunExecOutcome("COMPLETED", "stub") },
    ) = RunAcceptanceManager(db = db, workspaceProvider = { _ -> ws }, runMissingExecutor = executor)

    private fun writeValidPdf(file: File, text: String) {
        val doc = PdfDocument()
        val page = doc.startPage(PdfDocument.PageInfo.Builder(400, 300, 1).create())
        page.canvas.drawText(text, 20f, 100f, Paint())
        doc.finishPage(page)
        FileOutputStream(file).use { doc.writeTo(it) }
        doc.close()
    }

    @Test
    fun bug11_addExternalItemViaUiPreservesOriginalKeywordsMinCharsAndFailureCount(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val ws = newWs("b11-ui")
        val runId = "b11-run"
        val cid = "b11-conv"
        try {
            container.recovered.await()
            seedRun(db, runId, cid)
            ws.restoreBytes("report.md", ("这是一篇格式合格且足够长但完全不讨论指定主题的文章正文。".repeat(8) + "\n").toByteArray())
            container.runAcceptanceManager.declareExpectations(
                runId = runId,
                specs = listOf(ExpectedArtifactSpec("相对论报告", "report.md", "MD", listOf("相对论效应"), minChars = 50)),
                workspaceRootPath = ws.root.absolutePath,
                budgetPoolKey = "pool-b11",
            )
            val origRow = db.runAcceptanceDao().getItems(runId).single()
            assertEquals(RunArtifactStatuses.CONTENT_UNQUALIFIED, origRow.status)
            db.runAcceptanceDao().updateItem(origRow.copy(consecutiveFailures = 1, lastAttemptFingerprint = "prev-fp-keep"))

            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    RunAcceptanceSheet(container, conversationId = cid, initialRunId = runId, onClose = {})
                }
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("内容不合格").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(hasSetTextAction()).performScrollTo().performTextInput("external-note.txt")
            composeRule.onNodeWithText("添加外部项").performScrollTo().performClick()

            val settled = withTimeoutOrNull(6_000) {
                while (true) {
                    val rows = db.runAcceptanceDao().getItems(runId)
                    if (rows.size == 2 && rows.any { it.relativePath == "external-note.txt" }) break
                    delay(80)
                }
                true
            }
            assertTrue("添加外部项后数据库应包含原有项与新外部项两行", settled == true)
            val rows = db.runAcceptanceDao().getItems(runId)
            val origAfter = rows.first { it.relativePath == "report.md" }
            assertTrue("添加外部项绝不能丢失原有关键词：${origAfter.conditionJson}", origAfter.conditionJson.contains("相对论效应"))
            assertTrue("添加外部项绝不能把 minChars=50 重置为默认值：${origAfter.conditionJson}", origAfter.conditionJson.contains("50"))
            assertEquals("添加外部项不得重置原有项连续失败计数", 1, origAfter.consecutiveFailures)
            assertEquals("添加外部项不得清空原有失败指纹", "prev-fp-keep", origAfter.lastAttemptFingerprint)
            assertEquals("原报告内容未变化，添加外部项后仍应因缺少关键词而不合格", RunArtifactStatuses.CONTENT_UNQUALIFIED, origAfter.status)
            val extRow = rows.first { it.relativePath == "external-note.txt" }
            assertEquals(ArtifactDeliveryChannels.EXTERNAL_APP, extRow.deliveryChannel)
            assertEquals(RunArtifactStatuses.PENDING_USER_CONFIRM, extRow.status)
        } finally {
            container.appScope.cancel()
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug12_pdfKeywordRequirementNotAutoPassedAndHashBoundUserConfirmWorks(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("b12-pdf")
        var modelCalls = 0
        try {
            seedRun(db, "b12-run", "b12-conv")
            val pdfFile = File(ws.root, "report.pdf")
            writeValidPdf(pdfFile, "Declaration of Independence text without required keywords")
            val manager = newAcceptanceManager(db, ws) { modelCalls++; MissingRunExecOutcome("COMPLETED", "r") }
            val s = manager.declareExpectations(
                "b12-run",
                listOf(ExpectedArtifactSpec("镧系收缩报告", "report.pdf", "PDF", listOf("镧系收缩"), minChars = 100)),
                workspaceRootPath = ws.root.absolutePath,
            )
            assertEquals("PDF 格式合格但未验证正文关键词时不得直接判 DELIVERED", "CONTENT_UNVERIFIED", s.items.single().status)
            assertEquals(0, s.spec.deliveredCount)
            assertNotEquals(RunAcceptanceStatuses.VERIFIED_ALL, s.spec.status)
            assertNotEquals("全部达标 · 1/1", s.statusLabel)

            val retry = manager.retryMissingItems("b12-run", userTriggered = true)
            assertFalse("PDF 仅待人工核对正文时不应自动发起模型补缺", retry.executed)
            assertEquals(0, modelCalls)

            // Simulate explicit user confirmation bound to exact file hash via existing row fields.
            val cur = db.runAcceptanceDao().getItems("b12-run").single()
            val curSha = sha(pdfFile.readBytes())
            db.runAcceptanceDao().updateItem(cur.copy(userConfirmedAt = System.currentTimeMillis(), actualSha256 = curSha))
            val confirmed = manager.verifyRun("b12-run")
            assertEquals(RunArtifactStatuses.DELIVERED, confirmed.items.single().status)
            assertEquals("全部达标 · 1/1", confirmed.statusLabel)

            // Changing the PDF bytes after user confirmation must invalidate stale confirmation.
            writeValidPdf(pdfFile, "Completely replaced PDF bytes after confirmation")
            val afterModify = manager.verifyRun("b12-run")
            assertEquals("人工确认后文件被替换则确认必须失效，不得自动判达标", "CONTENT_UNVERIFIED", afterModify.items.single().status)
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug13_corruptConditionJsonNeverDowngradesStandardAndBlocksRetryPrompt(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("b13-cond")
        var modelCalls = 0
        try {
            seedRun(db, "b13-run", "b13-conv")
            ws.restoreBytes("quantum.md", "量子化学入门笔记，正文长度适中。".toByteArray())
            val manager = newAcceptanceManager(db, ws) { modelCalls++; MissingRunExecOutcome("COMPLETED", "r") }
            val s = manager.declareExpectations(
                "b13-run",
                listOf(ExpectedArtifactSpec("量子报告", "quantum.md", "MD", listOf("量子化学", "相对论效应"), minChars = 3000)),
                workspaceRootPath = ws.root.absolutePath,
            )
            assertEquals(RunArtifactStatuses.CONTENT_UNQUALIFIED, s.items.single().status)

            val corruptInputs = listOf(
                "{\"requiredSubstrings\": [\"量子化学\",",
                "{\"requiredSubstrings\": [], \"minChars\": -100}",
                "[\"not-object\"]",
                "",
            )
            for (badJson in corruptInputs) {
                val cur = db.runAcceptanceDao().getItems("b13-run").single()
                db.runAcceptanceDao().updateItem(cur.copy(conditionJson = badJson))
                val v = manager.verifyRun("b13-run")
                assertEquals("损坏/非法的验收条件 ($badJson) 必须标 INVALID_CONDITION，绝不能降级为无关键词/minChars=1", "INVALID_CONDITION", v.items.single().status)
                assertEquals(0, v.spec.deliveredCount)
                assertNotEquals("全部达标 · 1/1", v.statusLabel)

                val retry = manager.retryMissingItems("b13-run", userTriggered = true)
                assertFalse("条件损坏项不得自动构建补缺提示词调用模型", retry.executed)
                assertEquals("INVALID_CONDITION 项不应触发任何模型请求", 0, modelCalls)
            }
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug17_grepSearchesUpTo256KiBNotCappedAt64KiB(): Unit = runBlocking {
        val ws = newWs("b17-grep")
        try {
            val headKw = "NEEDLE_HEAD_QZX"
            val tailKw = "NEEDLE_TAIL_QZX"
            val fillerLine = "填充行内容用于拉长文件体积达到128KiB以上以便验证跨模块搜索上限 abcdefghijklmnopqrstuvwxyz\n"
            val sb = StringBuilder()
            sb.append("$headKw 位于首行\n")
            while (sb.toString().toByteArray(Charsets.UTF_8).size < 128 * 1024) sb.append(fillerLine)
            sb.append("末行关键词在这里：$tailKw\n")
            ws.restoreBytes("large.md", sb.toString().toByteArray(Charsets.UTF_8))
            val size = File(ws.root, "large.md").length()
            assertTrue(size in (100 * 1024L)..(250 * 1024L))

            val grep = FileGrepTool { ws }
            val headRes = kotlinx.serialization.json.Json.parseToJsonElement(
                grep.execute("""{"query":"$headKw","path":"large.md"}"""),
            ).jsonObject
            assertEquals("128KiB 文件头部关键词必须能搜到（不得被 64KiB 预览上限截断跳过）", 1, headRes["returned"]!!.jsonPrimitive.content.toInt())

            val tailRes = kotlinx.serialization.json.Json.parseToJsonElement(
                grep.execute("""{"query":"$tailKw","path":"large.md"}"""),
            ).jsonObject
            assertEquals("128KiB 文件末尾关键词必须能搜到", 1, tailRes["returned"]!!.jsonPrimitive.content.toInt())
        } finally {
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug18_grepLongLineSnippetCentersOnMatchAndReportsColumn(): Unit = runBlocking {
        val ws = newWs("b18-snip")
        try {
            val kw = "RelativisticAnchor"
            val prefix = "a".repeat(800)
            val suffix = "b".repeat(1000 - 800 - kw.length)
            ws.restoreBytes("longline.txt", "$prefix$kw$suffix\n".toByteArray())
            val out = kotlinx.serialization.json.Json.parseToJsonElement(
                FileGrepTool { ws }.execute("""{"query":"$kw","path":"longline.txt"}"""),
            ).jsonObject
            assertEquals(1, out["returned"]!!.jsonPrimitive.content.toInt())
            val m = out["matches"]!!.jsonArray.single().jsonObject
            val snippet = m["text"]!!.jsonPrimitive.content
            assertTrue("1000 字符长行第 800 字符处命中时，返回片段必须包含命中关键词本身：$snippet", snippet.contains(kw))
            val col = m["column"]?.jsonPrimitive?.content?.toIntOrNull()
            assertEquals("返回结果必须标明 1-based 匹配列号（第 801 列）", 801, col)
        } finally {
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug19_retryCircuitBreakerSurvivesUnchangedRedeclareAndUnrelatedItems(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("b19-stop")
        var modelCalls = 0
        val prompts = mutableListOf<String>()
        try {
            seedRun(db, "b19-run", "b19-conv")
            val spec1 = ExpectedArtifactSpec("顽固报告", "stubborn.md", "MD", listOf("关键术语XYZ"), minChars = 50)
            val executor: suspend (TurnPlan) -> MissingRunExecOutcome = { plan ->
                modelCalls++
                prompts.add(plan.path.last().content)
                File(plan.customWorkspaceRoot ?: ws.root.absolutePath, "stubborn.md").writeText("还是不对的内容\n")
                MissingRunExecOutcome("COMPLETED", "rr-$modelCalls")
            }
            val manager = newAcceptanceManager(db, ws, executor)
            manager.declareExpectations(
                "b19-run", listOf(spec1), inputSeed = "seed-fixed-1",
                workspaceRootPath = ws.root.absolutePath,
            )

            assertTrue(manager.retryMissingItems("b19-run").executed)
            assertEquals(1, modelCalls)
            assertTrue(manager.retryMissingItems("b19-run").executed)
            assertEquals(2, modelCalls)
            val r3 = manager.retryMissingItems("b19-run")
            assertFalse(r3.executed)
            assertTrue(r3.stopped)
            assertEquals(2, modelCalls)

            // Re-declaring IDENTICAL conditions must not launder failure streak back to zero.
            manager.declareExpectations(
                "b19-run", listOf(spec1), inputSeed = "seed-fixed-1",
                workspaceRootPath = ws.root.absolutePath,
            )
            val rowAfterRedeclare = db.runAcceptanceDao().getItems("b19-run").single { it.relativePath == "stubborn.md" }
            assertEquals("条件未变化的重声明不得清零连续失败次数", 2, rowAfterRedeclare.consecutiveFailures)
            val r4 = manager.retryMissingItems("b19-run")
            assertFalse("重声明相同条件后仍处熔断态，不得重新发起模型请求", r4.executed)
            assertTrue(r4.stopped)
            assertEquals("相同输入连续两次失败后第三次/重声明后均不得调用模型", 2, modelCalls)

            // Adding another missing item must not reset item1's per-item fingerprint/counter, and prompt must not include item1.
            val spec2 = ExpectedArtifactSpec("第二份缺失", "second.md", "MD", listOf("关键词二"), minChars = 20)
            manager.declareExpectations(
                "b19-run", listOf(spec1, spec2), inputSeed = "seed-fixed-1",
                workspaceRootPath = ws.root.absolutePath,
            )
            prompts.clear()
            val r5 = manager.retryMissingItems("b19-run")
            assertTrue("第二项仍允许补缺（仅未被熔断项进入补缺）", r5.executed)
            assertEquals(3, modelCalls)
            assertTrue("给模型的补缺提示词只能包含未熔断的新缺失项 second.md，严禁夹带已熔断的 stubborn.md", prompts.single().contains("second.md") && !prompts.single().contains("stubborn.md"))
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug21_readRangeDistinguishesFileEofFromRequestedRangeEnd(): Unit = runBlocking {
        val ws = newWs("b21-range")
        try {
            val content = (1..10).joinToString("\n") { "行$it" }
            ws.restoreBytes("ten.txt", content.toByteArray())
            val tool = FileReadRangeTool { ws }
            val json = kotlinx.serialization.json.Json

            val r1 = json.parseToJsonElement(tool.execute("""{"path":"ten.txt","startLine":2,"endLine":5}""")).jsonObject
            assertEquals(4, r1["lines"]!!.jsonArray.size)
            assertFalse("仅到达请求的 endLine=5 但文件共 10 行时 eof 必须为 false（不能同时 eof=true 又给 nextStartLine=6）", r1["eof"]!!.jsonPrimitive.content.toBoolean())
            assertEquals(6, r1["nextStartLine"]!!.jsonPrimitive.content.toInt())

            val r2 = json.parseToJsonElement(tool.execute("""{"path":"ten.txt","startLine":6,"endLine":10}""")).jsonObject
            assertTrue("到达第 10 行文件末尾时 eof 必须为 true", r2["eof"]!!.jsonPrimitive.content.toBoolean())
            val nextEl = r2["nextStartLine"]!!
            assertTrue("eof=true 时 nextStartLine 必须为 null", nextEl is JsonNull || nextEl.jsonPrimitive.content == "null")

            // Invariant matrix: eof iff nextStartLine is null.
            val cases = listOf(
                """{"path":"ten.txt","startLine":1,"limit":3}""",
                """{"path":"ten.txt","startLine":9,"limit":3}""",
                """{"path":"ten.txt","startLine":10}""",
                """{"path":"ten.txt","startLine":12}""",
                """{"path":"ten.txt","startLine":2,"endLine":2}""",
            )
            for (c in cases) {
                val o = json.parseToJsonElement(tool.execute(c)).jsonObject
                val eof = o["eof"]!!.jsonPrimitive.content.toBoolean()
                val n = o["nextStartLine"]!!
                val nextNull = n is JsonNull || n.jsonPrimitive.content == "null"
                assertEquals("不变量 eof == (nextStartLine == null) 被破坏于 $c -> $o", eof, nextNull)
            }
        } finally {
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug22_verifyRunDoesNotOverwriteConcurrentConditionUpdateOrNewItemAndResurrectDeleted(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("b22-race")
        try {
            seedRun(db, "b22-run", "b22-conv")
            val specs = (0 until 50).map { i ->
                // 2 MiB per file written in 64 KiB chunks (low RAM, byte-identical content: 'A' * 2MiB + '\n', under 4 MiB cap).
                val target = File(ws.root, "f$i.txt")
                target.parentFile?.mkdirs()
                java.io.FileOutputStream(target).use { out ->
                    val chunk = ByteArray(64 * 1024) { 'A'.code.toByte() }
                    repeat(32) { out.write(chunk) }
                    out.write('\n'.code)
                }
                ExpectedArtifactSpec("大文件$i", "f$i.txt", "TXT")
            }
            val manager = newAcceptanceManager(db, ws)
            manager.declareExpectations("b22-run", specs, workspaceRootPath = ws.root.absolutePath)
            val beforeItems = db.runAcceptanceDao().getItems("b22-run").sortedBy { it.relativePath }
            val targetRow = beforeItems.first { it.relativePath == "f0.txt" }
            val deletedRow = beforeItems.first { it.relativePath == "f1.txt" }

            val verifyJob = async(Dispatchers.Default) { manager.verifyRun("b22-run") }
            delay(200)
            assertTrue("核验任务应在并发修改前已开始读取快照", verifyJob.isActive)

            val newCond = "{\"requiredSubstrings\":[\"CONCURRENT_NEW_KW_ZZ\"],\"minChars\":1}"
            db.runAcceptanceDao().updateItem(targetRow.copy(conditionJson = newCond, updatedAt = System.currentTimeMillis()))
            val extraId = "extra-concurrent-item-${UUID.randomUUID().toString().take(6)}"
            db.runAcceptanceDao().upsertItems(
                listOf(
                    targetRow.copy(
                        id = extraId, relativePath = "extra-new.txt", label = "并发新增外部项",
                        deliveryChannel = ArtifactDeliveryChannels.EXTERNAL_APP, status = "PENDING_USER_CONFIRM",
                    ),
                ),
            )
            db.openHelper.writableDatabase.execSQL("DELETE FROM run_expected_artifacts WHERE id = ?", arrayOf(deletedRow.id))
            assertTrue("确认并发修改完成时 verifyRun 仍在评估，确实形成读-写交错窗口", verifyJob.isActive)

            verifyJob.await()
            val afterTarget = db.runAcceptanceDao().getItem(targetRow.id)
            assertEquals("并发写入的新验收条件不得被后台过期 verifyRun 快照覆盖回旧条件", newCond, afterTarget?.conditionJson)
            assertEquals(RunArtifactStatuses.CONTENT_UNQUALIFIED, afterTarget?.status)
            assertTrue(afterTarget?.detail.orEmpty().contains("CONCURRENT_NEW_KW_ZZ"))
            assertNotNull("并发新增的验收项不得丢失", db.runAcceptanceDao().getItem(extraId))
            assertNull("已被并发删除的旧验收项不得被过期 verifyRun 的 upsert 复活", db.runAcceptanceDao().getItem(deletedRow.id))

            val dbRows = db.runAcceptanceDao().getItems("b22-run")
            assertEquals("spec.expectedCount 必须与实际 DB 行数一致（不能按过期快照计数）", dbRows.size, db.runAcceptanceDao().getSpec("b22-run")!!.expectedCount)
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    private fun fillNotNullDefaultsWithDb(db: AppDatabase, table: String, cv: ContentValues) {
        db.openHelper.readableDatabase.query("PRAGMA table_info($table)").use { c ->
            val nameIdx = c.getColumnIndexOrThrow("name")
            val typeIdx = c.getColumnIndexOrThrow("type")
            val notNullIdx = c.getColumnIndexOrThrow("notnull")
            while (c.moveToNext()) {
                val col = c.getString(nameIdx)
                if (cv.containsKey(col) || c.getInt(notNullIdx) == 0) continue
                val t = (c.getString(typeIdx) ?: "").uppercase()
                when {
                    "INT" in t -> cv.put(col, 1L)
                    "REAL" in t || "FLOA" in t || "DOUB" in t -> cv.put(col, 1.0)
                    "BLOB" in t -> cv.put(col, byteArrayOf(1))
                    else -> cv.put(col, "s")
                }
            }
        }
    }

    @Test
    fun dataIntegrityAuditReadOnlyDetectsSeededIssuesAndLeavesDataUntouched(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("audit-int")
        try {
            seedRun(db, "au-run", "au-conv")
            val attFile = File(ws.root, "real-att.txt").apply { writeText("attachment-bytes") }
            db.attachmentDao().insert(
                AttachmentEntity(
                    id = "att-real", conversationId = "au-conv", messageId = "u-au-run", fileId = "att-real",
                    fileName = "real-att.txt", mimeType = "text/plain", sizeBytes = attFile.length(),
                    localPath = attFile.absolutePath, isImage = false, createdAt = 1L,
                ),
            )
            ws.restoreBytes("ok.md", "# 合格\n完整正文内容\n".toByteArray())
            val m = newAcceptanceManager(db, ws)
            m.declareExpectations("au-run", listOf(ExpectedArtifactSpec("合格文件", "ok.md", "MD", listOf("完整正文"))), workspaceRootPath = ws.root.absolutePath)

            val audit = DataIntegrityAudit(db)
            val cleanReport = audit.runAudit()
            assertEquals("自检必须包含 8 个检查维度（含父链环路检测）", 8, cleanReport.results.size)
            val nonPassClean = cleanReport.results.filter { it.severity != AuditSeverities.PASS }
            assertTrue("健康基线数据下 8 项检查应全部 PASS，异常：$nonPassClean", nonPassClean.isEmpty())

            // Seed corruptions across all 8 dimensions (test-only synthetic data in in-memory DB).
            db.messageDao().insert(MessageEntity("m-orphan", "au-conv", "ghost-parent-id-not-exist", MessageRoles.USER, "孤儿消息", createdAt = 2L))
            db.messageDao().insert(MessageEntity("cyc-audit-a", "au-conv", null, MessageRoles.USER, "环A", createdAt = 2L))
            db.messageDao().insert(MessageEntity("cyc-audit-b", "au-conv", "cyc-audit-a", MessageRoles.USER, "环B", createdAt = 2L))
            db.openHelper.writableDatabase.execSQL("UPDATE messages SET parentId = 'cyc-audit-b' WHERE id = 'cyc-audit-a'")
            db.openHelper.writableDatabase.execSQL("UPDATE conversations SET currentLeafId = ? WHERE id = ?", arrayOf("ghost-leaf-id", "au-conv"))
            db.attachmentDao().insert(
                AttachmentEntity(
                    id = "att-missing", conversationId = "au-conv", messageId = "u-au-run", fileId = "att-missing",
                    fileName = "missing-att.txt", sizeBytes = 10L, localPath = File(ws.root, "not-exist.bin").absolutePath,
                    isImage = false, createdAt = 1L,
                ),
            )
            db.fileSnapshotDao().insertIgnore(FileSnapshotEntity("snap-missing", "au-run", "gone.txt", true, null, 1L, null))

            val cv = ContentValues()
            cv.put("attemptId", "att-reserved-1")
            cv.put("settlementState", "RESERVED")
            fillNotNullDefaultsWithDb(db, "usage_ledger_entries", cv)
            db.openHelper.writableDatabase.insert("usage_ledger_entries", SQLiteDatabase.CONFLICT_REPLACE, cv)

            db.agentRunDao().insert(AgentRunEntity("run-stuck", "au-conv", "u-au-run", "RUNNING", null, "deepseek-flash", 1L, null, true))
            db.trialGroupDao().upsert(TrialGroupEntity("tg-audit", "au-conv", "u-au-run", "pool", 1000L, 5, "自检组", 1L))
            db.trialBranchDao().upsert(
                TrialBranchEntity("tb-audit", "tg-audit", "A", "tc-audit", "指令", "RUNNING", null, "", null, 0L, null, 1L, 1L),
            )
            db.trialFileChangeDao().upsert(TrialFileChangeEntity("tfc-bad", "tb-audit", "bad.txt", "MODIFIED", null, "{broken-segments", 1L))
            val condRow = db.runAcceptanceDao().getItems("au-run").single()
            db.runAcceptanceDao().updateItem(condRow.copy(conditionJson = "{corrupt-condition"))

            val report = audit.runAudit()
            assertEquals(8, report.results.size)
            for (r in report.results) {
                assertTrue("8 类问题播种后每一项都应检出非 PASS：${r.key} -> $r", r.severity != AuditSeverities.PASS)
                assertTrue("计数必须 >=1：${r.key}", r.count >= 1)
            }
            assertTrue(report.hasIssues)

            // Read-only proof: audit must NOT repair/delete/overwrite any seeded anomaly or file.
            val afterReport = audit.runAudit()
            assertEquals(report.results.map { Triple(it.key, it.severity, it.count) }, afterReport.results.map { Triple(it.key, it.severity, it.count) })
            assertNotNull(db.messageDao().get("m-orphan"))
            assertEquals("{corrupt-condition", db.runAcceptanceDao().getItems("au-run").single { it.id == condRow.id }.conditionJson)
            assertEquals("{broken-segments", db.trialFileChangeDao().getForPath("tb-audit", "bad.txt")!!.segmentsJson)
            assertEquals("RUNNING", db.agentRunDao().get("run-stuck")!!.status)
            assertEquals(10L, db.attachmentDao().getByMessage("u-au-run").first { it.id == "att-missing" }.sizeBytes)
            assertTrue("真实附件文件未被自检触碰", attFile.readText() == "attachment-bytes")
            assertTrue(report.readOnlyNote.contains("只读") && report.readOnlyNote.contains("未修改"))
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun dataIntegrityAuditDialogDisplaysReadOnlyReportItems() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        try {
            container.recovered.await()
            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    DataIntegrityAuditDialog(container = container, onClose = {})
                }
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("消息树", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("关闭").assertIsDisplayed()
            assertTrue(composeRule.onAllNodesWithText("差异", substring = true).fetchSemanticsNodes().isNotEmpty())
            assertTrue(composeRule.onAllNodesWithText("验收", substring = true).fetchSemanticsNodes().isNotEmpty())
            assertTrue("界面须明确说明只读未修改", composeRule.onAllNodesWithText("未修改", substring = true).fetchSemanticsNodes().isNotEmpty())
        } finally {
            container.appScope.cancel()
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            db.close()
        }
    }
}

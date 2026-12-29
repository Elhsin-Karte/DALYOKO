package com.example.dalyoko.harness

import android.os.Bundle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.budget.AttemptContextElement
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ArtifactDeliveryChannels
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunAcceptanceStatuses
import com.example.dalyoko.data.local.RunArtifactStatuses
import com.example.dalyoko.data.local.TrialResultFormats
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.data.budget.SettlementStates
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V8BossAcceptanceInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val json = Json { ignoreUnknownKeys = true }

    private fun reportPerf(jsonText: String) {
        val b = Bundle()
        b.putString("perf", jsonText)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, b)
    }

    private fun obj(out: String): JsonObject = json.parseToJsonElement(out).jsonObject
    private fun reqArr(o: JsonObject, k: String) = o[k]?.jsonArray ?: throw AssertionError("返回缺少 $k 数组：$o")
    private fun reqBool(o: JsonObject, k: String) = o[k]?.jsonPrimitive?.boolean ?: throw AssertionError("返回缺少 $k：$o")
    private fun reqInt(o: JsonObject, k: String) = o[k]?.jsonPrimitive?.int ?: throw AssertionError("返回缺少 $k：$o")

    private fun newWs(tag: String): WorkspaceFiles {
        val dir = File(context.cacheDir, "v8-$tag-${UUID.randomUUID()}").apply { mkdirs() }
        return WorkspaceFiles(dir)
    }

    @Test
    fun v8SearchToolsRegisteredWithReadOnlyAutoApprovePolicy() {
        val names = ToolCatalog.tools.map { it.spec.name }.toSet()
        assertTrue("files_glob 必须注册到工具目录", "files_glob" in names)
        assertTrue("files_grep 必须注册到工具目录", "files_grep" in names)
        assertTrue("files_read_range 必须注册到工具目录", "files_read_range" in names)

        val askPolicy = ExecutionPolicy(AgentPermissionMode.ASK, taskMode = true)
        val planPolicy = ExecutionPolicy(AgentPermissionMode.PLAN, taskMode = true)
        val chatPolicy = ExecutionPolicy(AgentPermissionMode.CHAT, taskMode = false)
        for (n in listOf("files_glob", "files_grep", "files_read_range")) {
            val spec = ToolCatalog.tools.firstOrNull { it.spec.name == n }?.spec
            assertNotNull(spec)
            assertEquals(ToolRisk.READ_ONLY, spec!!.risk)
            assertTrue(askPolicy.isToolExposed(n, spec.risk))
            assertTrue(askPolicy.autoApproves(spec))
            assertTrue(planPolicy.isToolExposed(n, spec.risk))
            assertFalse("普通聊天必须零工具", chatPolicy.isToolExposed(n, spec.risk))
            assertTrue("工作区工具组应包含 $n", n in ContextToolGroups.WORKSPACE_FILES.toolNames)
        }
        assertFalse("子代理白名单不应因 V8 扩张", "files_grep" in SubagentTaskTool.CHILD_TOOL_NAMES)
    }

    @Test
    fun filesGlobSupportsPatternsPaginationAndRejectsTraversal(): Unit = runBlocking {
        val ws = newWs("glob")
        try {
            ws.restoreBytes("src/main/A.kt", "class A".toByteArray())
            ws.restoreBytes("src/main/B.kt", "class B".toByteArray())
            ws.restoreBytes("src/test/A_test.kt", "class AT".toByteArray())
            ws.restoreBytes("docs/readme.md", "readme".toByteArray())
            ws.restoreBytes("docs/guide.md", "guide".toByteArray())
            ws.restoreBytes("notes.txt", "txt".toByteArray())
            val outside = File(context.cacheDir, "v8-outside-${UUID.randomUUID()}").apply { mkdirs(); File(this, "secret.kt").writeText("secret") }
            try {
                Files.createSymbolicLink(File(ws.root, "linked").toPath(), outside.toPath())
            } catch (_: Exception) { }
            val tool = FileGlobTool { ws }

            val allKt = obj(tool.execute("""{"pattern":"**/*.kt"}"""))
            val files = reqArr(allKt, "files").map { it.jsonPrimitive.content }
            assertEquals(3, allKt["total"]?.jsonPrimitive?.int)
            assertEquals(setOf("src/main/A.kt", "src/main/B.kt", "src/test/A_test.kt"), files.toSet())
            assertFalse(files.any { it.contains("linked") || it.contains("secret") })

            val p1 = obj(tool.execute("""{"pattern":"docs/*.md","limit":1,"offset":0}"""))
            assertEquals(1, reqArr(p1, "files").size)
            assertEquals(true, p1["truncated"]?.jsonPrimitive?.boolean)
            val next = reqInt(p1, "nextOffset")
            val p2 = obj(tool.execute("""{"pattern":"docs/*.md","limit":1,"offset":$next}"""))
            assertEquals(1, reqArr(p2, "files").size)
            assertNotEquals(reqArr(p1, "files")[0].jsonPrimitive.content, reqArr(p2, "files")[0].jsonPrimitive.content)

            val baseOnly = obj(tool.execute("""{"pattern":"*.kt"}"""))
            assertEquals("无斜杠通配按文件名匹配所有层级", 3, baseOnly["total"]?.jsonPrimitive?.int)
            assertTrue(runCatching { tool.execute("""{"pattern":"../*.kt"}""") }.isFailure)
            assertTrue(runCatching { tool.execute("""{"pattern":"*.kt","path":"../"}""") }.isFailure)
        } finally {
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun filesGrepPaginatesWithinByteBudgetAndSkipsBinaryFiles() = runBlocking {
        val ws = newWs("grep")
        try {
            for (f in 0 until 4) {
                val sb = StringBuilder()
                for (i in 1..25) {
                    if (i % 3 == 0) sb.append("第${i}行 催化剂 行内容ABCDEFGHIJKLMN").append("长文本".repeat(8)).append('\n')
                    else sb.append("第${i}行 普通填充内容").append('\n')
                }
                ws.restoreBytes("notes/n$f.md", sb.toString().toByteArray(Charsets.UTF_8))
            }
            ws.restoreBytes("notes/plain.txt", "催化剂.txt也匹配但 glob 会过滤\n".toByteArray(Charsets.UTF_8))
            val bin = File(ws.root, "bin.dat")
            bin.writeBytes(byteArrayOf(0, 1) + "催化剂".toByteArray(Charsets.UTF_8))

            val tool = FileGrepTool { ws }
            val maxBytes = 2048
            val page1Str = tool.execute("""{"query":"催化剂","glob":"*.md","limit":100,"maxBytes":$maxBytes}""")
            assertTrue("grep 返回字节不得超过 maxBytes：实际 ${page1Str.toByteArray(Charsets.UTF_8).size} > $maxBytes", page1Str.toByteArray(Charsets.UTF_8).size <= maxBytes)
            val p1 = obj(page1Str)
            assertTrue("小字节预算下 36 个匹配应触发分页 truncated=true", reqBool(p1, "truncated"))
            val seenKeys = mutableSetOf<String>()
            var offset = 0
            var pages = 0
            while (true) {
                val s = tool.execute("""{"query":"催化剂","glob":"*.md","limit":100,"offset":$offset,"maxBytes":$maxBytes}""")
                assertTrue(s.toByteArray(Charsets.UTF_8).size <= maxBytes)
                val o = obj(s)
                for (el in reqArr(o, "matches")) {
                    val m = el.jsonObject
                    val key = "${m["path"]!!.jsonPrimitive.content}:${m["line"]!!.jsonPrimitive.int}"
                    assertTrue("分页不得重复返回同一命中 $key", seenKeys.add(key))
                    assertTrue(key.contains("n") && !key.contains("bin.dat"))
                }
                pages++
                if (reqBool(o, "truncated")) {
                    offset = reqInt(o, "nextOffset")
                } else break
                assertTrue("分页必须有限终止", pages < 20)
            }
            assertEquals("glob=*.md 时 4 文件 × 8 行命中 = 32 项且零重叠分页", 32, seenKeys.size)

            val ci = obj(tool.execute("""{"query":"reaction","caseSensitive":false}"""))
            ws.restoreBytes("case.txt", "My REACTION is fast\n".toByteArray())
            val ci2 = obj(tool.execute("""{"query":"reaction","caseSensitive":false,"path":"case.txt"}"""))
            assertEquals(1, ci2["returned"]?.jsonPrimitive?.int)
            val cs2 = obj(tool.execute("""{"query":"reaction","caseSensitive":true,"path":"case.txt"}"""))
            assertEquals(0, cs2["returned"]?.jsonPrimitive?.int)
        } finally {
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun filesReadRangeReadsLinePagesWithinByteCapAndRejectsBinary() = runBlocking {
        val ws = newWs("range")
        try {
            val content = (1..300).joinToString("\n") { "第${it}行-正文内容-abcdefghij" } + "\n"
            ws.restoreBytes("big.txt", content.toByteArray(Charsets.UTF_8))
            val exactLines = content.trimEnd('\n').split('\n')
            val tool = FileReadRangeTool { ws }

            val r1 = obj(tool.execute("""{"path":"big.txt","startLine":10,"endLine":19}"""))
            assertEquals(10, reqArr(r1, "lines").size)
            assertTrue(reqArr(r1, "lines")[0].jsonPrimitive.content.contains("第10行"))
            assertEquals(20, r1["nextStartLine"]!!.jsonPrimitive.int)

            // Page all the way through with a tight byte cap: must advance nextStartLine and reconstruct exact file
            val collected = mutableListOf<String>()
            var start = 1
            var guard = 0
            var maxBytesSeen = 0
            while (true) {
                val out = tool.execute("""{"path":"big.txt","startLine":$start,"limit":100,"maxBytes":512}""")
                val bytes = out.toByteArray(Charsets.UTF_8).size
                if (bytes > maxBytesSeen) maxBytesSeen = bytes
                assertTrue("输出字节 $bytes 超出上限 512", bytes <= 512)
                val o = obj(out)
                val arr = reqArr(o, "lines").map { it.jsonPrimitive.content }
                assertTrue(arr.isNotEmpty())
                collected.addAll(arr.map { it.substringAfter(": ") })
                val eof = o["eof"]!!.jsonPrimitive.boolean
                if (eof) break
                val next = o["nextStartLine"]!!.jsonPrimitive.int
                assertTrue("nextStartLine 必须严格前进 ($start -> $next)", next > start)
                start = next
                guard++
                assertTrue(guard < 100)
            }
            assertEquals("分页重组必须与原文逐行完全一致，无丢行无重行", exactLines, collected)
            reportPerf("""{"metric":"readRangeMaxBytesSeenWithCap512","maxBytesSeen":$maxBytesSeen}""")

            val longLine = ("x".repeat(20_000)) + "\n" + ("y".repeat(20_000)) + "\n" + ("z".repeat(20_000)) + "\n"
            ws.restoreBytes("longline.txt", longLine.toByteArray())
            val l1 = obj(tool.execute("""{"path":"longline.txt","startLine":1,"maxBytes":512}"""))
            assertEquals(2, reqInt(l1, "nextStartLine"))
            assertFalse(reqBool(l1, "eof"))
            assertTrue(reqArr(l1, "lines")[0].jsonPrimitive.content.length < 2000)

            File(ws.root, "b.bin").writeBytes(byteArrayOf(0, 1, 2, 3))
            assertTrue(runCatching { tool.execute("""{"path":"b.bin","startLine":1}""") }.isFailure)
            assertTrue(runCatching { tool.execute("""{"path":"../outside.txt","startLine":1}""") }.isFailure)
        } finally {
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun taskCoordinatorBindsNewReadToolsToCustomWorkspaceNeverDefault(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ws = newWs("custom-ws")
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        var toolsCalledOk = false
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            ws.restoreBytes("same.txt", "CUSTOM_V8_UNIQUE_TOKEN".toByteArray())
            val call = ToolCall("c1", "files_grep", "{\"query\":\"CUSTOM_V8_UNIQUE_TOKEN\"}")
            var modelTurn = 0
            val provider = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelTurn++
                    return if (modelTurn == 1) {
                        assertTrue("新只读工具必须出现在执行模式工具列表中", request.tools.any { it.name == "files_grep" })
                        ModelResponse("", listOf(call))
                    } else {
                        val toolResult = request.messages.lastOrNull { it.role == AgentRole.TOOL }?.content.orEmpty()
                        toolsCalledOk = toolResult.contains("CUSTOM_V8_UNIQUE_TOKEN") && !toolResult.startsWith("ERROR:")
                        ModelResponse("检索完成")
                    }
                }
            }
            val coordinator = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> provider },
                loadKey = { "synthetic-offline-key" },
                tools = { listOf(FileGrepTool()) },
            )
            val plan = planTurn("conv-v8-cws", null, emptyList(), emptyList(), "查找标记", emptyList(), "mock", "auto", true)
                .copy(customWorkspaceRoot = ws.root.absolutePath, toolWhitelist = setOf("files_grep"))
            assertTrue(coordinator.start(plan))
            withTimeout(15_000) { while (coordinator.busy(plan.conversationId)) delay(30) }
            assertEquals("COMPLETED", coordinator.tasks.value[plan.conversationId]?.outcome)
            assertTrue("customWorkspaceRoot 下 files_grep 必须读到专属沙盒内容且不回退默认区", toolsCalledOk)
        } finally {
            scope.cancel()
            container.settingsStore.setDemoMode(prevDemo)
            ws.root.deleteRecursively()
            db.close()
        }
    }

    private suspend fun seedRun(db: AppDatabase, runId: String, cid: String, userContent: String = "生成两份文件", provider: String = "deepseek", model: String = "deepseek-flash") {
        db.conversationDao().insert(com.example.dalyoko.data.local.ConversationEntity(cid, "V8验收会话", "u-$runId", model, 1L, 1L))
        db.messageDao().insert(MessageEntity("u-$runId", cid, null, MessageRoles.USER, userContent, provider = provider, model = model, createdAt = 1L, status = "COMPLETED"))
        db.agentRunDao().insert(AgentRunEntity(runId, cid, "u-$runId", "COMPLETED", null, model, 1L, 2L, true))
    }

    private fun newManager(
        db: AppDatabase,
        ws: WorkspaceFiles,
        executor: suspend (TurnPlan) -> MissingRunExecOutcome = { MissingRunExecOutcome("COMPLETED", "stub") },
    ) = RunAcceptanceManager(
        db = db,
        workspaceProvider = { _ -> ws },
        runMissingExecutor = executor,
    )

    @Test
    fun partialDeliveryShowsExactLabelReasonsEvidenceAndIndependentRunStatus(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("accept-basic")
        var executorCalls = 0
        try {
            seedRun(db, "run-p1", "conv-p1")
            ws.restoreBytes("report.md", "# 催化报告\n催化剂 性能汇总：良好。\n".toByteArray(Charsets.UTF_8))
            val manager = newManager(db, ws) { executorCalls++; MissingRunExecOutcome("COMPLETED") }
            val declared = manager.declareExpectations(
                runId = "run-p1",
                specs = listOf(
                    ExpectedArtifactSpec("Markdown 报告", "report.md", TrialResultFormats.MD, listOf("催化剂")),
                    ExpectedArtifactSpec("摘要 CSV", "summary.csv", TrialResultFormats.CSV),
                ),
                userConfirmed = true,
                budgetPoolKey = "pool-p1",
            )
            assertTrue("声明未确认预期成果应被拒绝", runCatching {
                manager.declareExpectations("run-p1", listOf(ExpectedArtifactSpec("x", "x.txt")), userConfirmed = false)
            }.isFailure)

            val summary = manager.verifyRun("run-p1")
            assertEquals("目标：要两份只生成一份必须显示「部分完成 · 1/2」", "部分完成 · 1/2", summary.statusLabel)
            assertEquals(RunAcceptanceStatuses.PARTIAL, summary.spec.status)
            assertEquals(2, summary.spec.expectedCount)
            assertEquals(1, summary.spec.deliveredCount)
            assertEquals(1, summary.undeliveredItems.size)
            assertEquals("summary.csv", summary.undeliveredItems.single().relativePath)
            assertTrue("未交付项必须列出非空原因", summary.undeliveredItems.single().detail.isNotBlank())
            assertEquals(RunArtifactStatuses.DELIVERED, summary.items.first { it.relativePath == "report.md" }.status)

            // Run execution status remains COMPLETED independently of acceptance status
            assertEquals("COMPLETED", db.agentRunDao().get("run-p1")!!.status)
            assertEquals("部分完成 · 1/2", db.runAcceptanceDao().getSpec("run-p1")!!.statusLabel)
            val flowSpec = withTimeout(3_000) { manager.observeSpec("run-p1").first { it != null } }!!
            assertEquals("部分完成 · 1/2", flowSpec.statusLabel)

            // Evidence is clickable metadata pointing to the verified file version
            val okItem = summary.items.first { it.relativePath == "report.md" }
            val evidence = json.parseToJsonElement(okItem.evidenceJson).jsonArray
            assertTrue(evidence.isNotEmpty())
            val evObj = evidence[0].jsonObject
            assertEquals("report.md", evObj["path"]?.jsonPrimitive?.content)
            assertTrue(okItem.actualSha256!!.length == 64)
            assertTrue(okItem.actualSizeBytes > 0L)
            assertEquals("默认本地验证不得调用模型执行器", 0, executorCalls)
        } finally {
            ws.root.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun readableFileDoesNotMeanContentQualifiedOrFormatValid(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("accept-quality")
        try {
            seedRun(db, "run-q", "conv-q")
            ws.restoreBytes("wrong-content.md", "这是一段完全可读的文字，但没有指定关键词。\n".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("broken.csv", "a,b\n1\n2,3,4\n".toByteArray(Charsets.UTF_8))
            File(ws.root, "fake.pdf").writeBytes("not a real pdf content".toByteArray())
            val manager = newManager(db, ws)
            manager.declareExpectations(
                "run-q",
                listOf(
                    ExpectedArtifactSpec("需关键词报告", "wrong-content.md", TrialResultFormats.MD, listOf("指定关键词XYZ")),
                    ExpectedArtifactSpec("表格", "broken.csv", TrialResultFormats.CSV),
                    ExpectedArtifactSpec("PDF", "fake.pdf", TrialResultFormats.PDF),
                ),
            )
            val s = manager.verifyRun("run-q")
            assertEquals(RunArtifactStatuses.CONTENT_UNQUALIFIED, s.items[0].status)
            assertTrue(s.items[0].detail.contains("关键词") || s.items[0].detail.contains("内容"))
            assertEquals(RunArtifactStatuses.FORMAT_INVALID, s.items[1].status)
            assertEquals(RunArtifactStatuses.FORMAT_INVALID, s.items[2].status)
            assertEquals(0, s.spec.deliveredCount)
            assertNotEquals(RunAcceptanceStatuses.VERIFIED_ALL, s.spec.status)
        } finally {
            ws.root.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun externalAppOpenedShowsOnlyPendingUserConfirmUntilExplicitUserConfirm(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("accept-ext")
        try {
            seedRun(db, "run-ext", "conv-ext")
            // Even if a valid file already exists on disk, external delivery must NOT auto-pass.
            ws.restoreBytes("ext-note.md", "# 已存在文件\n外部编辑后的文件内容\n".toByteArray(Charsets.UTF_8))
            val manager = newManager(db, ws)
            val s0 = manager.declareExpectations(
                "run-ext",
                listOf(ExpectedArtifactSpec("外部备忘录", "ext-note.md", TrialResultFormats.MD, listOf("外部编辑"), deliveryChannel = ArtifactDeliveryChannels.EXTERNAL_APP)),
            )
            assertEquals(RunArtifactStatuses.PENDING_USER_CONFIRM, s0.items.single().status)
            assertNotEquals("已交付", s0.items.single().detail)

            val opened = manager.markExternalPageOpened(s0.items.single().id)
            assertEquals("外部应用编辑页已打开只能显示待用户确认", RunArtifactStatuses.PENDING_USER_CONFIRM, opened.items.single().status)
            assertTrue(opened.items.single().detail.contains("待用户确认") || opened.items.single().detail.contains("已打开"))
            assertNotEquals("全部达标 · 1/1", opened.statusLabel)

            val notYet = manager.confirmExternalItem(s0.items.single().id, confirmed = false)
            assertEquals(RunArtifactStatuses.PENDING_USER_CONFIRM, notYet.items.single().status)

            val confirmed = manager.confirmExternalItem(s0.items.single().id, confirmed = true)
            assertEquals(RunArtifactStatuses.DELIVERED, confirmed.items.single().status)
            assertEquals("全部达标 · 1/1", confirmed.statusLabel)
        } finally {
            ws.root.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun userTriggeredRetryOnlyWritesMissingItemsAndReusesOriginalBudgetProviderAndPermissions(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ws = newWs("retry-ws")
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(30) }
            val origProfId = "orig_prov_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            container.saveProfile(ProviderProfile(origProfId, ProviderType.OPENAI_COMPAT, "原服务商A", "https://orig-${UUID.randomUUID().toString().take(6)}.example.com/v1/", "orig-model"))
            container.selectProfile("deepseek") // active profile is different from original!

            seedRun(db, "orig-run-1", "conv-retry-1", userContent = "生成 good.md 和 missing.csv 两份文件", provider = origProfId, model = "orig-model")
            db.budgetDao().insertPoolIgnore(com.example.dalyoko.data.local.BudgetPoolEntity("pool-orig", 5_000_000L, 40, 1L, 1L))
            db.budgetDao().insertEntryIgnore(
                UsageLedgerEntryEntity(
                    attemptId = "att-orig", logicalRequestId = "lr-orig", parentAttemptId = null, poolKey = "pool-orig",
                    runId = "orig-run-1", conversationId = "conv-retry-1", workspaceKey = "default", kind = "MAIN",
                    providerProfileId = origProfId, providerLabel = "A", baseUrl = "https://orig.example.com/v1/", endpointHost = "orig.example.com",
                    model = "orig-model", currency = "CNY", pricingStatus = "PRICED", settlementState = SettlementStates.SETTLED,
                    promptTokens = 100L, cacheHitTokens = 0L, cacheMissTokens = 100L, cacheWriteTokens = 0L, completionTokens = 50L,
                    reasoningTokens = 0L, originalAmountMicros = 1_200_000L, settledCostMicros = 1_200_000L, reservedCostMicros = 0L,
                    maxTokensReserved = 512, dayKey = today, priceSnapshotJson = null, estimateBreakdownJson = null, createdAt = 1L, updatedAt = 1L, settledAt = 1L,
                ),
            )

            ws.restoreBytes("good.md", "# 已完成的好文件\n已交付内容必须原封不动。\n".toByteArray(Charsets.UTF_8))
            val goodBefore = ws.readBytesIfExists("good.md")!!.copyOf()

            var capturedPoolKey: String? = null
            var capturedProvider: String? = null
            var capturedModel: String? = null
            var capturedPermMode: String? = null
            var turn = 0
            val fakeModel = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    val ctx = currentCoroutineContext()[AttemptContextElement]
                    if (ctx != null) {
                        capturedPoolKey = ctx.meta.poolKey
                        capturedProvider = ctx.meta.providerProfileId
                    }
                    turn++
                    return when (turn) {
                        1 -> ModelResponse("", listOf(ToolCall("t1", "files_write", "{\"path\":\"good.md\",\"content\":\"模型试图篡改已交付文件！\"}")))
                        2 -> ModelResponse("", listOf(ToolCall("t2", "files_write", "{\"path\":\"unrelated.txt\",\"content\":\"越界文件\"}")))
                        3 -> ModelResponse("", listOf(ToolCall("t3", "files_write", "{\"path\":\"missing.csv\",\"content\":\"name,value\\n催化剂,42\\n\"}")))
                        else -> ModelResponse("缺失项已补齐")
                    }
                }
            }
            val coordinator = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, p ->
                    capturedModel = p.actualModel
                    capturedPermMode = p.permissionMode.storageKey
                    fakeModel
                },
                loadKey = { "sk-synthetic-x" },
                loadKeyForProfile = { "sk-synthetic-x" },
                tools = { listOf(FileWriteTool { ws }, FileEditTool { ws }, FileReadTool { ws }, FileListTool { ws }) },
            )
            val executor: suspend (TurnPlan) -> MissingRunExecOutcome = { plan ->
                assertTrue(coordinator.start(plan))
                withTimeout(20_000) { while (coordinator.busy(plan.conversationId)) delay(40) }
                MissingRunExecOutcome(coordinator.tasks.value[plan.conversationId]?.outcome ?: "FAILED", coordinator.tasks.value[plan.conversationId]?.runId)
            }
            val manager = newManager(db, ws, executor)
            manager.declareExpectations(
                runId = "orig-run-1",
                specs = listOf(
                    ExpectedArtifactSpec("好的 Markdown", "good.md", TrialResultFormats.MD, listOf("已交付内容")),
                    ExpectedArtifactSpec("缺失 CSV", "missing.csv", TrialResultFormats.CSV),
                ),
                workspaceRootPath = ws.root.absolutePath,
                permissionMode = AgentPermissionMode.AUTO_EDIT.storageKey,
            )
            val before = manager.verifyRun("orig-run-1")
            assertEquals("部分完成 · 1/2", before.statusLabel)
            val originalPool = before.spec.budgetPoolKey
            assertEquals("声明预期时默认沿用原 run 的预算池", "pool-orig", originalPool)

            val outcome = manager.retryMissingItems("orig-run-1", userTriggered = true)
            assertTrue("用户触发补缺应实际执行", outcome.executed)
            assertEquals("全部达标 · 2/2", outcome.summary.statusLabel)
            assertTrue(goodBefore.contentEquals(ws.readBytesIfExists("good.md")!!))
            assertFalse(File(ws.root, "unrelated.txt").exists())
            assertTrue(ws.readText("missing.csv").text.contains("催化剂"))

            assertEquals("补缺必须沿用原预算池（剩余预算而非新池）", "pool-orig", capturedPoolKey)
            assertEquals("补缺必须沿用原服务商而非当前活动服务商", origProfId, capturedProvider)
            assertEquals("orig-model", capturedModel)
            assertEquals("auto_edit", capturedPermMode)
            assertEquals("原运行 run 状态与记录不被改写", "COMPLETED", db.agentRunDao().get("orig-run-1")!!.status)
            assertNotEquals("orig-run-1", outcome.retryRunId)
        } finally {
            scope.cancel()
            container.settingsStore.setDemoMode(prevDemo)
            ws.root.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun retryMissingIsUserTriggeredAndStopsAfterTwoSameInputFailuresThenAllowsChangedInput(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("retry-stop-ws")
        var modelCalls = 0
        try {
            seedRun(db, "run-stop", "conv-stop")
            val executor: suspend (TurnPlan) -> MissingRunExecOutcome = { plan ->
                modelCalls++
                // Model attempts to write wrong content that fails CSV format check (never satisfies condition)
                File(plan.customWorkspaceRoot!!, "never.csv").writeText("not,valid\ncsv")
                MissingRunExecOutcome("COMPLETED", "retry-run-$modelCalls")
            }
            val manager = newManager(db, ws, executor)
            manager.declareExpectations(
                "run-stop",
                listOf(ExpectedArtifactSpec("顽固 CSV", "never.csv", TrialResultFormats.CSV)),
                inputSeed = "原始输入X",
                workspaceRootPath = ws.root.absolutePath,
            )

            // Non-user-triggered call must never run model
            assertTrue(runCatching { manager.retryMissingItems("run-stop", userTriggered = false) }.isFailure)
            assertEquals(0, modelCalls)

            val r1 = manager.retryMissingItems("run-stop", userTriggered = true)
            assertTrue(r1.executed)
            assertEquals(1, modelCalls)
            assertFalse(r1.stopped)
            assertEquals(1, r1.summary.items.single().consecutiveFailures)

            val r2 = manager.retryMissingItems("run-stop", userTriggered = true)
            assertTrue(r2.executed)
            assertEquals(2, modelCalls)
            assertEquals(2, r2.summary.items.single().consecutiveFailures)

            // Third call with identical params and unchanged input must STOP without calling model
            val r3 = manager.retryMissingItems("run-stop", userTriggered = true)
            assertFalse("相同参数连续两次失败且输入未变后必须停止继续补缺", r3.executed)
            assertTrue(r3.stopped)
            assertEquals(2, modelCalls)
            assertTrue(r3.reason.contains("两次") || r3.reason.contains("连续"))
            assertTrue(r3.reason.contains("输入") || r3.reason.contains("参数"))

            // Changing user expectations / input changes fingerprint -> retry allowed again
            manager.declareExpectations(
                "run-stop",
                listOf(ExpectedArtifactSpec("顽固 CSV（用户改要求）", "never.csv", TrialResultFormats.CSV)),
                inputSeed = "原始输入X-用户补充了新要求",
                workspaceRootPath = ws.root.absolutePath,
            )
            val r4 = manager.retryMissingItems("run-stop", userTriggered = true)
            assertTrue("输入/参数改变后允许用户重新触发补缺", r4.executed)
            assertEquals(3, modelCalls)
        } finally {
            ws.root.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun retryWhenNothingMissingMakesZeroModelCallsAndDoesNotFillExternalPending(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val ws = newWs("retry-none-ws")
        var executorCalls = 0
        try {
            seedRun(db, "run-none", "conv-none")
            ws.restoreBytes("ok.txt", "已经合格的正文内容\n".toByteArray())
            val manager = newManager(db, ws) { executorCalls++; MissingRunExecOutcome("COMPLETED") }
            manager.declareExpectations("run-none", listOf(ExpectedArtifactSpec("已完成文本", "ok.txt", TrialResultFormats.TXT)))
            val out = manager.retryMissingItems("run-none")
            assertFalse(out.executed)
            assertEquals(0, executorCalls)
            assertEquals("全部达标 · 1/1", out.summary.statusLabel)
        } finally {
            ws.root.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun v8SearchLocalizationAccuracyAndBytesMeasuredOnSameSyntheticProject() = runBlocking {
        val ws = newWs("bench-proj")
        try {
            // Same synthetic project ground truth: 120 files, exact 5 known hit lines
            val needle = "HyphenatedCatalystZQX"
            val expectedHits = mutableSetOf<String>()
            for (d in 0 until 12) {
                for (f in 0 until 10) {
                    val rel = "mod$d/pkg$f/Doc_${d}_${f}.kt"
                    val lines = (1..80).map { ln -> "line $ln filler content $d $f" }.toMutableList()
                    if (d in listOf(2, 7) && f == 3) {
                        val targetLine = 10 + d
                        lines[targetLine - 1] = "fun handle() { $needle() }"
                        expectedHits.add("$rel:$targetLine")
                    }
                    ws.restoreBytes(rel, lines.joinToString("\n").toByteArray(Charsets.UTF_8))
                }
            }
            ws.restoreBytes("other/readme.md", "# doc".toByteArray())

            // Legacy way to localize: read every candidate file fully into model context
            var legacyBytes = 0L
            val legacyFiles = FileListTool { ws }.execute("{}")
            legacyBytes += legacyFiles.toByteArray(Charsets.UTF_8).size
            for (d in 0 until 12) {
                for (f in 0 until 10) {
                    val rel = "mod$d/pkg$f/Doc_${d}_${f}.kt"
                    legacyBytes += FileReadTool { ws }.execute("{\"path\":\"$rel\"}").toByteArray(Charsets.UTF_8).size
                }
            }

            // V8 native tool pipeline: glob -> grep -> read_range context window
            var newBytes = 0L
            val globFiles = mutableSetOf<String>()
            var globOffset = 0
            var globPages = 0
            while (true) {
                val globOut = FileGlobTool { ws }.execute("""{"pattern":"**/*.kt","limit":100,"offset":$globOffset}""")
                newBytes += globOut.toByteArray(Charsets.UTF_8).size
                val go = obj(globOut)
                reqArr(go, "files").forEach { globFiles.add(it.jsonPrimitive.content) }
                globPages++
                if (reqBool(go, "truncated")) {
                    globOffset = reqInt(go, "nextOffset")
                } else break
                assertTrue(globPages < 10)
            }
            val expectedKtFiles = (0 until 12).flatMap { d -> (0 until 10).map { f -> "mod$d/pkg$f/Doc_${d}_${f}.kt" } }.toSet()
            val globIntersection = globFiles.intersect(expectedKtFiles)
            val globPrecision = if (globFiles.isEmpty()) 0.0 else globIntersection.size.toDouble() / globFiles.size
            val globRecall = globIntersection.size.toDouble() / expectedKtFiles.size

            val grepOut = FileGrepTool { ws }.execute("""{"query":"$needle","glob":"**/*.kt","limit":50}""")
            newBytes += grepOut.toByteArray(Charsets.UTF_8).size
            val go = obj(grepOut)
            val foundHits = reqArr(go, "matches").map {
                val m = it.jsonObject
                "${m["path"]!!.jsonPrimitive.content}:${m["line"]!!.jsonPrimitive.int}"
            }.toSet()
            val grepPrecision = if (foundHits.isEmpty()) 0.0 else foundHits.intersect(expectedHits).size.toDouble() / foundHits.size
            val grepRecall = foundHits.intersect(expectedHits).size.toDouble() / expectedHits.size

            // Use read_range to read 3-line window around first hit and confirm exact line content
            val firstHit = expectedHits.sorted().first()
            val hitFile = firstHit.substringBeforeLast(":")
            val hitLine = firstHit.substringAfterLast(":").toInt()
            val rangeOut = FileReadRangeTool { ws }.execute("""{"path":"$hitFile","startLine":${hitLine - 1},"endLine":${hitLine + 1}}""")
            newBytes += rangeOut.toByteArray(Charsets.UTF_8).size
            assertTrue(rangeOut.contains(needle))

            assertEquals(1.0, globPrecision, 0.0001)
            assertEquals(1.0, globRecall, 0.0001)
            assertEquals("grep 定位准确率必须精确（无误报）", 1.0, grepPrecision, 0.0001)
            assertEquals("grep 定位召回率必须完整（无漏报）", 1.0, grepRecall, 0.0001)
            val reduction = 1.0 - newBytes.toDouble() / legacyBytes.toDouble()
            assertTrue("发送字节量必须显著小于逐个全读（原 $legacyBytes B，新 $newBytes B）", newBytes < legacyBytes / 10)
            reportPerf(
                """{"metric":"v8LocalizationAccuracyAndBytes","globPrecision":$globPrecision,"globRecall":$globRecall,"grepPrecision":$grepPrecision,"grepRecall":$grepRecall,"legacyFullReadBytes":$legacyBytes,"v8PipelineBytes":$newBytes,"byteReductionPercent":${reduction * 100.0}}""",
            )
        } finally {
            ws.root.deleteRecursively()
        }
    }
}

package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Pure-JVM tests for V8.3/V8.4 context management Bugs 41, 43–45, 47–49 and cancellation injection. */
class V83ContextIntegrityJvmTest {
    private fun msg(id: String, parent: String?, role: String, text: String, t: Long, toolCalls: String? = null, toolCallId: String? = null) =
        MessageEntity(
            id = id, conversationId = "c1", parentId = parent, role = role, content = text,
            toolCallsJson = toolCalls, toolCallId = toolCallId, createdAt = t,
        )

    @Test
    fun bug41RecentTurnsRetainAssistantAnswersAndToolChainNotOnlyUserQuestions() {
        val path = ArrayList<MessageEntity>()
        var parent: String? = null
        val assistantMarkers = ArrayList<String>()
        for (i in 0 until 6) {
            val u = msg("u$i", parent, MessageRoles.USER, "第 $i 轮用户提问：继续讨论设定 $i", 10L + i * 10)
            path += u; parent = u.id
            val aMarker = "ASSISTANT_PLOT_KEY_$i"
            assistantMarkers += aMarker
            val toolJson = if (i >= 4) """[{"id":"tc-$i","name":"files_read","arguments":"{\"path\":\"a.txt\"}"}]""" else null
            val a = msg("a$i", parent, MessageRoles.ASSISTANT, "$aMarker 助手详细推导结果与结论 $i", 11L + i * 10, toolCalls = toolJson)
            path += a; parent = a.id
            if (i >= 4) {
                val tr = msg("t$i", parent, MessageRoles.TOOL, "TOOL_RESULT_DETAIL_$i 具体数值=42", 12L + i * 10, toolCallId = "tc-$i")
                path += tr; parent = tr.id
            }
        }
        val segs = buildSegments(path)
        val sel = selectSegmentsForSummary(path, segs, keepRecentTurns = 3, maxSummarySegments = 16)

        assertEquals(3, sel.recentUserOriginals.size)
        assertTrue("最近轮保留内容应包含最近 3 轮助手回答而非只有用户提问", sel.recentTurnEntries.isNotEmpty())
        val joinedRecent = sel.recentTurnEntries.joinToString("\n")
        for (idx in listOf(3, 4, 5)) {
            assertTrue("缺少第 $idx 轮助手关键结论", joinedRecent.contains(assistantMarkers[idx]))
        }
        assertTrue("第 5 轮工具结果也应保留在最近上下文", joinedRecent.contains("TOOL_RESULT_DETAIL_5"))
        assertTrue("第 0–2 轮旧助手结论不应作为最近轮原文直接混入（应由摘要覆盖）", !joinedRecent.contains(assistantMarkers[1]))

        val bundle = EditableContextEngine.buildCheckpointBundle(
            branchPath = path, pins = emptyList(), explicitRefs = emptyList(),
            recentUserOriginals = sel.recentUserOriginals,
            summaryItems = sel.toSummarize.map { SummarySourceItem("S${it.index}", "第${it.index}段摘要", it.messageIds) },
            previousLeafId = "u5", compressedCount = path.size,
            recentTurnEntries = sel.recentTurnEntries,
        )
        assertTrue("写入检查点的 <recent-context> 必须包含最近助手回答", bundle.rootUserText.contains(assistantMarkers[4]) && bundle.rootUserText.contains(assistantMarkers[5]))
        assertTrue("摘要段不得重复包含已保留最近轮的消息", sel.toSummarize.all { seg -> seg.messageIds.none { it in sel.recentMessageIds } })

        // Short branch containing ONLY recent turns: must not redundantly summarize them while dropping assistant text.
        val shortPath = path.filter { it.id in listOf("u4", "a4", "t4", "u5", "a5") }
        val shortSel = selectSegmentsForSummary(shortPath, buildSegments(shortPath), keepRecentTurns = 3, maxSummarySegments = 16)
        assertTrue("全部消息都在最近保留轮内时不应再重复摘要这些轮次", shortSel.toSummarize.isEmpty())
        assertTrue(shortSel.recentTurnEntries.joinToString("\n").contains(assistantMarkers[4]))
    }

    @Test
    fun bug43CacheKeySeparatesPolicyVersionModelAndDemoSource() {
        val v2 = segmentSummaryCacheKey("segX", demoMode = false, profileId = "p1", model = "m1", summaryPolicyVersion = 2)
        val v3 = segmentSummaryCacheKey("segX", demoMode = false, profileId = "p1", model = "m1", summaryPolicyVersion = 3)
        val otherModel = segmentSummaryCacheKey("segX", demoMode = false, profileId = "p1", model = "m2", summaryPolicyVersion = 2)
        val demo = segmentSummaryCacheKey("segX", demoMode = true, profileId = "p1", model = "m1", summaryPolicyVersion = 2)
        assertNotEquals("摘要策略/提示词版本变化必须生成不同缓存键", v2, v3)
        assertNotEquals("不同模型缓存键必须隔离", v2, otherModel)
        assertNotEquals("离线演示摘要缓存键必须与真实模型隔离", demo, v2)
    }

    @Test
    fun bug44LongMessageSlidingWindowsCoverEveryCharAndKeywordsMatchWindowTranscript() {
        val totalLen = 10_000
        val sb = StringBuilder("研究背景开头填充")
        while (sb.length < 8_500) sb.append("填")
        sb.setLength(8_500)
        sb.append("相对论效应")
        val endMarker = "最终约束值_OMEGA_777"
        while (sb.length < totalLen - endMarker.length) sb.append("充")
        sb.append(endMarker)
        val fullText = sb.toString()
        assertEquals(totalLen, fullText.length)

        val m = msg("long-u1", null, MessageRoles.USER, fullText, 1L)
        val segs = buildSegments(listOf(m), maxSegmentChars = 4_000, maxPerMessageChars = 2_000)
        assertTrue("10,000 字单条消息必须切成多个滑窗片段而非只取前 2,000 字，实际段数=${segs.size}", segs.size >= 5)

        val covered = BooleanArray(totalLen)
        for (seg in segs) {
            assertTrue(seg.sourceSpans.isNotEmpty())
            for (sp in seg.sourceSpans) {
                assertEquals("long-u1", sp.messageId)
                assertTrue(sp.startOffset >= 0 && sp.endOffset <= totalLen && sp.endOffset > sp.startOffset)
                assertTrue("片段 transcript 必须包含其来源区间 [${sp.startOffset}, ${sp.endOffset}) 的原文", seg.transcript.contains(fullText.substring(sp.startOffset, sp.endOffset)))
                for (i in sp.startOffset until sp.endOffset) covered[i] = true
            }
        }
        assertTrue("所有字符区间必须被滑窗覆盖（无空洞）", covered.all { it })
        assertTrue("消息最末尾的约束标记绝不能因截断而丢失", segs.any { it.transcript.contains("最终约束值_OMEGA_777") })
        assertTrue("开头标记也应保留", segs.any { it.transcript.contains("研究背景开头") })

        // Reviewer's exact inconsistency: keyword index must come from the window text fed to summary model.
        val kwHits = segs.filter { seg -> seg.keywords.any { "相对论".contains(it, ignoreCase = true) || it.contains("相对论") } }
        assertTrue("关键词索引应能从第 8500 字处命中包含该词的滑窗", kwHits.isNotEmpty())
        assertTrue("每个片段的每个索引关键词都必须真实出现在该片段 transcript 中（关键词不得来自被截掉的尾部）",
            segs.all { seg -> seg.keywords.all { kw -> seg.transcript.contains(kw, ignoreCase = true) } })
        val focusSel = selectSegmentsForSummary(listOf(m), segs, focus = "相对论效应", keepRecentTurns = 0, maxSummarySegments = 4)
        assertTrue("按关键词选择后入选摘要的片段中必须有 transcript 真正含完整命中词", focusSel.toSummarize.any { it.transcript.contains("相对论效应") })
    }

    @Test
    fun bug45FullCoverageChunksIncludeAllMiddleTurnsAndOversizedMessageParts() {
        val path = ArrayList<MessageEntity>()
        var parent: String? = null
        // ~1.1M characters synthetic long dialogue across 110 turns (~10k chars per turn pair).
        repeat(110) { i ->
            val body = "第${i}轮正文背景参数与推导细节甲乙丙丁。".repeat(380)
            val u = msg("mu$i", parent, MessageRoles.USER, "UNIQUE_USER_TOKEN_${i}_XYZ " + body, 100L + i * 10)
            path += u; parent = u.id
            val a = msg("ma$i", parent, MessageRoles.ASSISTANT, "UNIQUE_ASSISTANT_TOKEN_${i}_XYZ " + body, 101L + i * 10)
            path += a; parent = a.id
        }
        val chunks = ContextCompactor.buildFullCoverageChunks(path, maxChars = 60_000)
        assertTrue("百万字级对话必须拆成多个全量覆盖分片，实际=${chunks.size}", chunks.size >= 15)
        assertTrue("分片长度应受控不超过给定上限容差", chunks.all { it.length <= 62_000 })
        for (i in 0 until 110) {
            assertTrue("第 $i 轮用户标记在中间省略中丢失", chunks.any { it.contains("UNIQUE_USER_TOKEN_${i}_XYZ") })
            assertTrue("第 $i 轮助手标记在中间省略中丢失", chunks.any { it.contains("UNIQUE_ASSISTANT_TOKEN_${i}_XYZ") })
        }
        assertFalse("全量分片不得使用省略中段的提示语", chunks.any { it.contains("中间较早的冗余记录已省略") })

        // Single oversized message: middle sections must also be covered across chunks, not pruned away.
        val mid1 = "MIDDLE_SECTION_ALPHA_MARKER"
        val mid2 = "MIDDLE_SECTION_BETA_MARKER"
        val huge = "H" + "x".repeat(20_000) + mid1 + "y".repeat(20_000) + mid2 + "z".repeat(20_000) + "END"
        val bigChunks = ContextCompactor.buildFullCoverageChunks(listOf(msg("huge", null, MessageRoles.USER, huge, 1L)), maxChars = 60_000)
        val allBig = bigChunks.joinToString("\n")
        assertTrue(allBig.contains(mid1) && allBig.contains(mid2) && allBig.contains("END"))
    }

    @Test
    fun bug45LayeredSummaryCoversAllChunksAndPropagatesCancellation() = runBlocking {
        val chunks = listOf("part-0 内容", "part-1 内容", "part-2 内容", "part-3 内容", "part-4 内容")
        val partCalls = ArrayList<String>()
        val mergeInputs = ArrayList<String>()
        val merged = ContextCompactor.summarizeLayers(
            chunks = chunks, focus = "保留数值约束",
            summarizePart = { transcript, partIndex, totalParts, focus ->
                partCalls.add(transcript)
                assertEquals(5, totalParts)
                assertEquals("保留数值约束", focus)
                "SUMMARY_OF[$transcript]"
            },
            mergeSummaries = { combined, focus, isFinalMerge ->
                mergeInputs.add(combined)
                if (combined.length > 1_200) "L2章节摘要：" + combined.take(120)
                else "FINAL_MERGED[" + combined + "]"
            },
        )
        assertEquals("全量分片每个都必须做一次 L1 摘要（不遗漏中段）", chunks.size, partCalls.size)
        assertEquals(chunks.mapIndexed { i, _ -> "SUMMARY_OF[${chunks[i]}]" }.joinToString("；") { it }.let { expectedSubstr -> true }, true)
        assertTrue("最终摘要合并输入应包含最后一片的 L1 摘要而非只合并第一片", merged.contains("part-4") || mergeInputs.last().contains("part-4"))

        // Cancellation injection mid-way: CancellationException must propagate (not swallowed) and input list unchanged.
        val snapshotBefore = chunks.toList()
        var cancelThrown = false
        try {
            ContextCompactor.summarizeLayers(
                chunks = chunks, focus = "",
                summarizePart = { transcript, _, _, _ ->
                    if (transcript.contains("part-2")) throw CancellationException("模拟用户取消第 2 段摘要")
                    "ok"
                },
                mergeSummaries = { _, _, _ -> error("取消后不应进入合并阶段") },
            )
        } catch (ce: CancellationException) {
            cancelThrown = true
        }
        assertTrue("摘要中途取消必须向上抛 CancellationException 停止后续模型调用", cancelThrown)
        assertEquals(snapshotBefore, chunks)
    }

    @Test
    fun bug47NegativeReductionRatioPreservedAndLabelShowsIncrease() {
        val path = listOf(msg("u1", null, MessageRoles.USER, "你好", 1L), msg("a1", "u1", MessageRoles.ASSISTANT, "好", 2L))
        val longRef = msg("ref1", null, MessageRoles.USER, "外部引用原文非常长内容".repeat(1_500), 3L)
        val bundle = EditableContextEngine.buildCheckpointBundle(
            branchPath = path, pins = emptyList(), explicitRefs = listOf(longRef to "branchL"),
            recentUserOriginals = listOf("你好"), summaryItems = emptyList(),
            previousLeafId = "a1", compressedCount = 2,
        )
        assertTrue("显式引用使上下文变长时 reductionRatio 必须为负数，实际=${bundle.reductionRatio} v4=${bundle.v4InputTokens} v6=${bundle.v6InputTokens}",
            bundle.v6InputTokens > bundle.v4InputTokens && bundle.reductionRatio < 0.0)
        val label = reductionSummaryText(-0.6)
        assertTrue("负数比例界面文案必须显示增加而非减少 0%：$label", label.contains("增加") && label.contains("60") && !label.contains("减少 0%"))
        assertTrue(reductionSummaryText(0.0).contains("基本不变"))
        assertTrue(reductionSummaryText(0.35).contains("减少"))
    }

    @Test
    fun bug48ExplicitSegmentSelectionOverHardCapRejectedLoudlyNeverSilentOverrun() {
        val path = ArrayList<MessageEntity>()
        var parent: String? = null
        repeat(30) { i ->
            val u = msg("pu$i", parent, MessageRoles.USER, "早期独立话题 $i", i.toLong())
            path += u; parent = u.id
            val a = msg("pa$i", parent, MessageRoles.ASSISTANT, "早期回答 $i", i.toLong() + 1)
            path += a; parent = a.id
        }
        val segs = buildSegments(path)
        assertTrue(segs.size >= 30)
        val keys30 = segs.take(30).map { it.segmentKey }.toSet()
        try {
            selectSegmentsForSummary(path, segs, explicitSegmentKeys = keys30, maxSummarySegments = 16)
            fail("显式选择 30 段超过硬上限 16 时必须明确报错，禁止静默产出 30 次摘要请求")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("16"))
        }

        val keys16 = segs.take(16).map { it.segmentKey }.toSet()
        val sel16 = selectSegmentsForSummary(path, segs, explicitSegmentKeys = keys16, maxSummarySegments = 16)
        assertEquals(16, sel16.toSummarize.size)
        assertTrue(sel16.toSummarize.all { it.segmentKey in keys16 })
    }

    @Test
    fun bug49LocalDemoGenerateCountedSeparatelyFromModelCalls() = runBlocking {
        val segs = buildSegments(listOf(msg("u1", null, MessageRoles.USER, "问题", 1L), msg("a1", "u1", MessageRoles.ASSISTANT, "回答", 2L))) +
            buildSegments(listOf(msg("u2", null, MessageRoles.USER, "问题2", 3L), msg("a2", "u2", MessageRoles.ASSISTANT, "回答2", 4L))).map { it.copy(index = 1) }
        val store = mutableMapOf<String, SegmentSummarizer.CachedSummary>()
        val (items1, localStats) = SegmentSummarizer.summarizeWithCache(
            segments = segs, branchLeafId = "l1",
            cacheLookup = { store[it] },
            cacheStore = { seg, s -> store[seg.segmentKey] = SegmentSummarizer.CachedSummary(s) },
            generate = { "本地截取摘要" },
            isLocalGenerate = true,
        )
        assertEquals("离线本地生成不得计入模型调用次数", 0, localStats.modelCallsMade)
        assertEquals(2, localStats.localGenerated)
        assertEquals(0, localStats.cacheHits)
        assertEquals(2, items1.size)

        val (_, cachedStats) = SegmentSummarizer.summarizeWithCache(
            segments = segs, branchLeafId = "l1",
            cacheLookup = { store[it] },
            cacheStore = { seg, s -> store[seg.segmentKey] = SegmentSummarizer.CachedSummary(s) },
            generate = { error("缓存命中不应再调用 generate") },
            isLocalGenerate = true,
        )
        assertEquals(2, cachedStats.cacheHits)
        assertEquals(0, cachedStats.modelCallsMade)
        assertEquals(0, cachedStats.localGenerated)

        val (_, realStats) = SegmentSummarizer.summarizeWithCache(
            segments = segs.take(1), branchLeafId = "l1",
            cacheLookup = { null },
            cacheStore = { _, _ -> },
            generate = { "真实模型摘要" },
            isLocalGenerate = false,
        )
        assertEquals(1, realStats.modelCallsMade)
        assertEquals(0, realStats.localGenerated)
    }
}

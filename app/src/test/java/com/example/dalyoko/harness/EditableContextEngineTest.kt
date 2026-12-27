package com.example.dalyoko.harness

import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditableContextEngineTest {
    private fun msg(id: String, parent: String?, role: String, text: String, t: Long = 1L) =
        MessageEntity(id = id, conversationId = "c1", parentId = parent, role = role, content = text, createdAt = t)

    @Test
    fun sharedNodesWithSameContentVersionProduceSameSegmentKeyAndDifferentContentMisses() {
        val a1 = listOf(msg("m1", null, MessageRoles.USER, "约束一：预算上限一千元"), msg("m2", "m1", MessageRoles.ASSISTANT, "收到预算上限"))
        val b1 = listOf(msg("m1", null, MessageRoles.USER, "约束一：预算上限一千元"), msg("m2", "m1", MessageRoles.ASSISTANT, "收到预算上限"))
        val b2 = listOf(msg("m1", null, MessageRoles.USER, "约束一：预算上限改为两千元"), msg("m2", "m1", MessageRoles.ASSISTANT, "收到预算上限"))
        val sa = buildSegments(a1)
        val sb = buildSegments(b1)
        val sc = buildSegments(b2)
        assertEquals(sa[0].segmentKey, sb[0].segmentKey)
        assertTrue(sa[0].segmentKey != sc[0].segmentKey)
    }

    @Test
    fun selectionKeepsRecentTurnsAndFocusMatchedSegmentsWithoutUnrelatedBranchMessages() {
        val path = mutableListOf<MessageEntity>()
        var parent: String? = null
        repeat(30) { i ->
            val m = msg("u$i", parent, MessageRoles.USER, "第 $i 轮 关于多氮 N4 的实验记录 展开一些背景叙述".repeat(3), i.toLong())
            path += m; parent = m.id
            val a = msg("a$i", parent, MessageRoles.ASSISTANT, "第 $i 轮 回复结论 ${if (i == 5) "关键目标基组 B3LYP" else "常规参数"}", i.toLong() + 1)
            path += a; parent = a.id
        }
        val segments = buildSegments(path)
        val sel = selectSegmentsForSummary(path, segments, focus = "基组 B3LYP", explicitSegmentKeys = emptySet(), keepRecentTurns = 3, maxSummarySegments = 5)
        assertTrue(sel.toSummarize.isNotEmpty())
        assertEquals(3, sel.recentUserOriginals.size)
        assertTrue(sel.toSummarize.any { seg -> seg.transcript.contains("B3LYP") })
        assertTrue(sel.toSummarize.all { seg -> seg.messageIds.none { it in sel.recentMessageIds } })
    }

    @Test
    fun segmentSummarizerReusesCacheWithoutCallingModelForUnchangedSegments() = runBlocking {
        val segs = buildSegments(
            listOf(msg("u1", null, MessageRoles.USER, "约束甲"), msg("a1", "u1", MessageRoles.ASSISTANT, "回答甲")),
        ) + buildSegments(listOf(msg("u2", null, MessageRoles.USER, "新内容"), msg("a2", "u2", MessageRoles.ASSISTANT, "回答乙"))).map { it.copy(index = 1) }
        val store = mutableMapOf(segs[0].segmentKey to SegmentSummarizer.CachedSummary("已有缓存摘要"))
        var calls = 0
        val (items, stats) = SegmentSummarizer.summarizeWithCache(
            segments = segs,
            branchLeafId = "leaf-1",
            cacheLookup = { store[it] },
            cacheStore = { seg, s -> store[seg.segmentKey] = SegmentSummarizer.CachedSummary(s) },
            generate = { seg -> calls++; "新生成摘要：${seg.title}" },
        )
        assertEquals(1, stats.cacheHits)
        assertEquals(1, stats.modelCallsMade)
        assertEquals(1, calls)
        assertEquals("已有缓存摘要", items[0].text)
        assertEquals(segs[0].messageIds, items[0].sourceMessageIds)
        assertEquals(segs[1].messageIds, items[1].sourceMessageIds)
    }

    @Test
    fun tenPinnedConstraintsTraceableAndInputReducedOver60PercentAndTotalCostLower() {
        val path = mutableListOf<MessageEntity>()
        var parent: String? = null
        val pins = ArrayList<ContextPinEntity>()
        repeat(200) { i ->
            val extra = "详细背景讨论与过程描述内容，包含大量重复上下文与探索细节。".repeat(12)
            val text = if (i % 20 == 0) "硬约束第${pins.size + 1}条：温度必须低于 300K 且不得超预算。 $extra" else "第 $i 轮讨论：$extra"
            if (i % 20 == 0) {
                pins += ContextPinEntity("pin-${pins.size}", "c1", text.substringBefore(" 详细背景"), "u$i", "leafA", i.toLong())
            }
            val u = msg("u$i", parent, MessageRoles.USER, text, i.toLong())
            path += u; parent = u.id
            val a = msg("a$i", parent, MessageRoles.ASSISTANT, "助手回复 $i $extra", i.toLong() + 1)
            path += a; parent = a.id
        }
        val segments = buildSegments(path)
        val sel = selectSegmentsForSummary(path, segments, focus = "温度 预算", keepRecentTurns = 3, maxSummarySegments = 12)
        val summaryItems = sel.toSummarize.mapIndexed { i, s -> SummarySourceItem("S${i+1}", "该段要点总结 ${s.title}，温度约束与进度已记录。", s.messageIds, s.segmentKey, "leafA") }
        val bundle = EditableContextEngine.buildCheckpointBundle(path, pins, emptyList(), sel.recentUserOriginals, summaryItems, "leafA", path.size)

        assertEquals(10, pins.size)
        pins.forEach { p -> assertTrue(bundle.rootUserText.contains(p.text)) }
        pins.forEachIndexed { idx, p -> assertTrue(bundle.rootUserText.contains("约束编号 P${idx + 1}，溯源原文节点 ${p.sourceMessageId}")) }
        assertTrue(bundle.reductionRatio >= 0.60)
        summaryItems.forEach { item -> assertTrue(item.sourceMessageIds.isNotEmpty()) }

        val v4Inputs = (1..8).map { bundle.v4InputTokens + it * 500L }
        val v6Inputs = (1..8).map { bundle.v6InputTokens + it * 300L }
        val cmp = ContextCostSimulator.compareTaskCosts(
            v4TurnInputs = v4Inputs,
            v6TurnInputs = v6Inputs,
            summaryInputTokens = 20_000L,
            summaryOutputTokens = 1_500L,
            prewarmInputTokens = 18_000L,
            prewarmOutputTokens = 1_200L,
        )
        assertTrue("input reduction ${cmp.inputReductionRatio}", cmp.inputReductionRatio >= 0.60)
        println("V6_METRICS v4Tokens=${bundle.v4InputTokens} v6Tokens=${bundle.v6InputTokens} ratio=${bundle.reductionRatio} v4Cost=${cmp.v4TotalCostMicros} v6Cost=${cmp.v6TotalCostMicros} extraCost=${cmp.summaryAndPrewarmCostMicros}")
        assertTrue("expected v6 total ${cmp.v6TotalCostMicros} < v4 ${cmp.v4TotalCostMicros} (summary+prewarm ${cmp.summaryAndPrewarmCostMicros})", cmp.v6TotalCostMicros < cmp.v4TotalCostMicros)
    }

    @Test
    fun explicitRefsOnlyIncludeExplicitlyReferencedOtherBranchMessages() {
        val currentPath = listOf(msg("c1", null, MessageRoles.USER, "当前分支内容"), msg("c2", "c1", MessageRoles.ASSISTANT, "当前分支回答"))
        val foreignUnreferenced = msg("other1", null, MessageRoles.USER, "其他分支秘密独有内容XYZ")
        val foreignExplicit = msg("other2", "other1", MessageRoles.USER, "用户明确勾选引用的跨分支段落")
        val bundle = EditableContextEngine.buildCheckpointBundle(
            branchPath = currentPath,
            pins = emptyList(),
            explicitRefs = listOf(foreignExplicit to "branchLeafB"),
            recentUserOriginals = listOf("当前分支内容"),
            summaryItems = emptyList(),
            previousLeafId = "c2",
            compressedCount = 2,
        )
        assertTrue(bundle.rootUserText.contains("当前分支内容"))
        assertTrue(bundle.rootUserText.contains("用户明确勾选引用的跨分支段落"))
        assertTrue(!bundle.rootUserText.contains(foreignUnreferenced.content))
    }
}

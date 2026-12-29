package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V86MultiStateBenchmarkJvmTest {
    @Test
    fun multiState400QuestionEvaluationProducesRealSevenStateMetricsAndWritesJson() = runBlocking {
        val ds = buildLongContextBenchmarkDataset(conversationId = "v86-bench", targetChars = 300_000, seed = 20261228L)
        assertEquals(400, ds.questions.size)
        assertEquals(BenchmarkRunState.entries.size, 7)

        val result = runMultiStateBenchmarkEvaluation(ds)
        assertEquals("OFFLINE_SYNTHETIC_DETERMINISTIC_FRAMEWORK_VALIDATION", result.evaluationKind)
        assertEquals(400, result.questionCount)
        assertEquals(7, result.reports.size)
        for (state in BenchmarkRunState.entries) {
            val r = result.reports.getValue(state)
            assertEquals("状态 ${state.label} 必须评估全部 400 题", 400, r.totalQuestions)
            assertEquals(9, r.categoryAccuracy.size)
            for (cat in BenchmarkCategory.entries) {
                assertEquals("$cat 题量须与题库设计一致", cat.targetCount, ds.questions.count { it.category == cat })
                val acc = r.categoryAccuracy.getValue(cat)
                assertTrue("$state $cat 准确率需在 [0,1] 内，实际 $acc", acc in 0.0..1.0)
            }
            assertTrue(r.pinnedFactInclusionRate in 0.0..1.0)
            assertTrue(r.sourceIdLocationAccuracy in 0.0..1.0)
            assertTrue(r.crossBranchContaminationCount in 0..50)
            assertTrue(r.estimatedPromptTokens > 0L)
            assertNotNullMapKey(result.accuracyDropFromRawPercentagePoints, state)
        }

        val raw = result.reports.getValue(BenchmarkRunState.RAW)
        assertEquals("上下文检索读者在原始上下文上的整体准确率应为 1.0，实际 ${raw.overallAccuracy} 各类=${raw.categoryAccuracy}", 1.0, raw.overallAccuracy, 1e-9)
        assertEquals(1.0, raw.sourceIdLocationAccuracy, 1e-9)
        assertEquals(0, raw.crossBranchContaminationCount)
        assertEquals(1.0, raw.pinnedFactInclusionRate, 1e-9)

        val c1 = result.reports.getValue(BenchmarkRunState.COMPACT_1)
        val c5 = result.reports.getValue(BenchmarkRunState.COMPACT_5)
        val c10 = result.reports.getValue(BenchmarkRunState.COMPACT_10)
        assertTrue("一次压缩后准确率不应高于 RAW，实际 c1=${c1.overallAccuracy} raw=${raw.overallAccuracy}", c1.overallAccuracy <= raw.overallAccuracy)
        assertTrue("五次压缩后准确率应低于原始上下文（真实信息损失而非桩），实际 c5=${c5.overallAccuracy}", c5.overallAccuracy < raw.overallAccuracy)
        assertTrue("十次压缩后准确率应低于五次压缩或持平下降，实际 c10=${c10.overallAccuracy} c5=${c5.overallAccuracy}", c10.overallAccuracy <= c5.overallAccuracy)
        assertEquals("固定约束在多次压缩中按策略保留", 1.0, c10.pinnedFactInclusionRate, 1e-9)
        assertEquals("真实 JSON 备份恢复回环后准确率应与 RAW 完全一致", raw.overallAccuracy, result.reports.getValue(BenchmarkRunState.BACKUP_RESTORE).overallAccuracy, 1e-9)
        assertTrue("模拟答题器不得读取标准答案（不得固定返回 0 降幅或恒 1）", result.accuracyDropFromRawPercentagePoints.getValue(BenchmarkRunState.COMPACT_10) > 0.0)

        val outFile = File(System.getProperty("user.dir"), "build/reports/benchmark/v86-multi-state-400q.json")
        outFile.parentFile?.mkdirs()
        outFile.writeText(result.toSummaryJson(), Charsets.UTF_8)
        assertTrue(outFile.isFile && outFile.length() > 1_000L)
        val lines = StringBuilder("V86_MULTI_STATE_400Q_JSON=${outFile.absolutePath}\n")
        for (state in BenchmarkRunState.entries) {
            val r = result.reports.getValue(state)
            lines.append(state.name).append(": acc=").append(String.format("%.4f", r.overallAccuracy))
                .append(" dropPP=").append(String.format("%.2f", result.accuracyDropFromRawPercentagePoints[state]))
                .append(" srcLoc=").append(String.format("%.4f", r.sourceIdLocationAccuracy))
                .append(" leak=").append(r.crossBranchContaminationCount)
                .append(" pinRate=").append(String.format("%.4f", r.pinnedFactInclusionRate)).append('\n')
        }
        println(lines.toString())
    }

    @Test
    fun multiRoundFactRevisionKeepsLatestRevisionAndDropsStaleValues() = runBlocking {
        val pin = "固定约束 PIN_1: 本项目代号 NEXUS-701 永不变更"
        val transcript = listOf(
            "【修订记录】键 rev_alpha 的旧值为 INIT_000（已作废），最新修订值为 V_ONE_111。",
            pin,
            "【修订记录】键 rev_alpha 的旧值为 V_ONE_111（已作废），最新修订值为 V_TWO_222。",
            "【修订记录】键 rev_alpha 的旧值为 V_TWO_222（已作废），最新修订值为 V_THREE_333。",
        ).joinToString("\n")

        var current = transcript
        for (round in 1..3) current = deterministicBenchmarkSummarize(current, round)
        assertTrue("最新修订值必须在多轮摘要后保留", current.contains("V_THREE_333"))
        assertFalse("第一轮旧值不得残留", current.contains("V_ONE_111"))
        assertFalse("第二轮旧值不得残留", current.contains("V_TWO_222"))
        assertFalse("初始旧值不得残留", current.contains("INIT_000"))
        assertTrue("固定约束必须逐字保留", current.contains(pin))

        val ctx = listOf(MessageEntity("m-rev", "rev-c", null, MessageRoles.USER, current, createdAt = 1L))
        val q = BenchmarkQuestion(
            id = "q-rev-manual", category = BenchmarkCategory.FACT_REVISION,
            question = "条目 rev_alpha 后来修订后的最新取值是什么（不要旧值）？",
            acceptedAnswers = listOf("V_THREE_333"), forbiddenAnswers = listOf("V_ONE_111", "V_TWO_222", "INIT_000"),
        )
        val answer = benchmarkContextOnlyAnswerer().invoke(q, ctx)
        assertTrue("模拟读者仅从上下文作答且命中最新修订：$answer", scoreBenchmarkAnswer(q, answer))

        val roundTrip = benchmarkBackupJsonRoundTrip(ctx + ctx.map { it.copy(id = "m-rev-2", parentId = "m-rev") })
        assertEquals(2, roundTrip.size)
        assertEquals("m-rev", roundTrip[1].parentId)
        assertEquals(current, roundTrip[0].content)
        assertFalse(roundTrip === ctx)
    }

    private fun assertNotNullMapKey(map: Map<BenchmarkRunState, Double>, key: BenchmarkRunState) {
        assertTrue("缺少状态 $key 的降幅指标", map.containsKey(key))
    }
}

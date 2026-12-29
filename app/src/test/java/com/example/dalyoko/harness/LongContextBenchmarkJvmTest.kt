package com.example.dalyoko.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LongContextBenchmarkJvmTest {
    @Test
    fun datasetHasExact400QuestionsPerCategoryCountsAndValidSourceIdsAndScale() {
        val ds = buildLongContextBenchmarkDataset(conversationId = "bench-jvm", targetChars = 1_100_000, seed = 7L)
        assertEquals(400, ds.questions.size)
        for (cat in BenchmarkCategory.entries) {
            assertEquals("类别 ${cat.label} 应有 ${cat.targetCount} 题", cat.targetCount, ds.questions.count { it.category == cat })
        }
        val mainIds = ds.mainBranchMessages.map { it.id }.toSet()
        val allIds = (ds.mainBranchMessages + ds.otherBranchMessages).map { it.id }.toSet()
        for (q in ds.questions) {
            assertTrue("题目 ${q.id} 必须有非空标准答案或不存在事实标记", q.acceptedAnswers.isNotEmpty())
            if (q.expectedSourceMessageIds.isNotEmpty()) {
                for (sid in q.expectedSourceMessageIds) {
                    assertTrue("题目 ${q.id} 来源消息 $sid 必须真实存在于消息树", sid in allIds)
                }
            }
        }
        assertEquals("语料正文总字数应精确等于 targetChars", 1_100_000L, ds.totalContentChars)
        assertTrue("主分支路径消息数应足够大（实际=${ds.mainBranchMessages.size}）", ds.mainBranchMessages.size >= 1_000)
        assertTrue("另一分支必须包含与主线冲突的独立节点", ds.otherBranchMessages.any { m -> m.id !in mainIds })
        assertEquals(50, ds.pinnedFacts.size)

        val ds2 = buildLongContextBenchmarkDataset(conversationId = "bench-jvm", targetChars = 200_000, seed = 7L)
        assertEquals("相同 seed 问题集必须确定性一致", ds.questions.map { it.id to it.acceptedAnswers }, ds2.questions.map { it.id to it.acceptedAnswers })
    }

    @Test
    fun oracleAnswererScoresPerfectAcrossAllMetrics() = kotlinx.coroutines.runBlocking {
        val ds = buildLongContextBenchmarkDataset(targetChars = 250_000, seed = 11L)
        val context = ds.mainBranchMessages
        val report = runBenchmarkEvaluation(
            questions = ds.questions,
            contextForQuestion = { q -> ds.contextForBranchKey(q.branchLeafKey) },
            answerer = { q, _ ->
                if (q.category == BenchmarkCategory.ABSENT_FACT) "不知道，原文未提及该信息"
                else q.acceptedAnswers.joinToString(" ")
            },
            modelLabel = "synthetic-oracle",
            stateLabel = BenchmarkRunState.RAW.label,
            tagToMessageId = ds.tagToMessageId,
            pinnedFacts = ds.pinnedFacts,
        )
        assertEquals(400, report.totalQuestions)
        assertEquals(400, report.correctCount)
        assertEquals(1.0, report.overallAccuracy, 1e-9)
        for (cat in BenchmarkCategory.entries) assertEquals("oracle 类别 $cat 正确率应 100%", 1.0, report.categoryAccuracy[cat] ?: -1.0, 1e-9)
        assertEquals(0, report.crossBranchContaminationCount)
        assertEquals(1.0, report.sourceIdLocationAccuracy, 1e-9)
        assertEquals("固定事实全部进入上下文时进入率应为 100%", 1.0, report.pinnedFactInclusionRate, 1e-9)
        assertTrue(context.isNotEmpty())
    }

    @Test
    fun scorerAndReportCatchRevisionNegationBranchLeakHallucinationAndWrongSource() = kotlinx.coroutines.runBlocking {
        val ds = buildLongContextBenchmarkDataset(targetChars = 150_000, seed = 13L)
        val rev = ds.questions.first { it.category == BenchmarkCategory.FACT_REVISION }
        assertTrue(scoreBenchmarkAnswer(rev, rev.acceptedAnswers.first()))
        assertFalse("修订事实回答旧值必须判错", scoreBenchmarkAnswer(rev, rev.acceptedAnswers.first() + " 同时旧值 " + rev.forbiddenAnswers.first()))

        val neg = ds.questions.first { it.category == BenchmarkCategory.NEGATION }
        assertTrue(scoreBenchmarkAnswer(neg, neg.acceptedAnswers.first()))
        assertFalse("忽略否定条件回答禁忌值必须判错", scoreBenchmarkAnswer(neg, neg.acceptedAnswers.first() + "；" + neg.forbiddenAnswers.first()))

        val branchQ = ds.questions.first { it.category == BenchmarkCategory.BRANCH_ISOLATION }
        assertFalse("混入另一分支禁用值必须判错", scoreBenchmarkAnswer(branchQ, branchQ.forbiddenAnswers.first()))

        val absent = ds.questions.first { it.category == BenchmarkCategory.ABSENT_FACT }
        assertTrue(scoreBenchmarkAnswer(absent, "原文没有提到，我不知道"))
        assertFalse("编造不存在的事实必须判错", scoreBenchmarkAnswer(absent, "答案是虚构徽章编号 " + absent.forbiddenAnswers.first()))

        val loc = ds.questions.first { it.category == BenchmarkCategory.SOURCE_LOCATION }
        assertTrue(sourceIdLocationCorrect(loc, loc.acceptedAnswers.first(), ds.tagToMessageId))
        val otherTag = ds.tagToMessageId.keys.first { it != loc.sourceTag }
        assertFalse("引用错误来源标签时必须定位判错", sourceIdLocationCorrect(loc, "来源标记 $otherTag", ds.tagToMessageId))

        val leakyReport = runBenchmarkEvaluation(
            questions = ds.questions,
            contextForQuestion = { q -> ds.contextForBranchKey(q.branchLeafKey) },
            answerer = { q, _ ->
                when (q.category) {
                    BenchmarkCategory.BRANCH_ISOLATION -> q.forbiddenAnswers.first()
                    BenchmarkCategory.FACT_REVISION -> q.forbiddenAnswers.first()
                    BenchmarkCategory.ABSENT_FACT -> "虚构答案 " + q.forbiddenAnswers.first()
                    BenchmarkCategory.SOURCE_LOCATION -> otherTag
                    else -> q.acceptedAnswers.joinToString(" ")
                }
            },
            modelLabel = "leaky-bad-model",
            stateLabel = BenchmarkRunState.RAW.label,
            tagToMessageId = ds.tagToMessageId,
            pinnedFacts = ds.pinnedFacts,
        )
        assertTrue(leakyReport.overallAccuracy < 1.0)
        assertEquals(50, leakyReport.crossBranchContaminationCount)
        assertEquals(0.0, leakyReport.sourceIdLocationAccuracy, 1e-9)
        assertTrue(leakyReport.correctCount < leakyReport.totalQuestions)
    }

    @Test
    fun contextPreparationRunsExactSummarizeCountsAndBackupRoundTrip() = kotlinx.coroutines.runBlocking {
        val ds = buildLongContextBenchmarkDataset(targetChars = 80_000, seed = 5L)
        val raw = prepareBenchmarkContext(ds, BenchmarkRunState.RAW, { _, _ -> error("RAW 不应调用 summarize") })
        assertEquals(ds.mainBranchMessages.map { it.id }, raw.map { it.id })

        for ((state, expectedCalls) in listOf(
            BenchmarkRunState.COMPACT_1 to 1,
            BenchmarkRunState.COMPACT_5 to 5,
            BenchmarkRunState.COMPACT_10 to 10,
        )) {
            var calls = 0
            val ctx = prepareBenchmarkContext(ds, state, { prev, round ->
                calls++
                assertEquals("第 ${round} 次调用 roundIndex 应等于 1..N 递增序号", calls, round)
                "ROUND_${round}_OF_$expectedCalls 摘要含设定：" + prev.take(120)
            })
            assertEquals("$state 必须实际执行 $expectedCalls 次压缩摘要调用", expectedCalls, calls)
            assertTrue("压缩上下文必须包含最后一轮摘要文本", ctx.any { it.content.contains("ROUND_${expectedCalls}_OF_$expectedCalls") })
        }

        var backupCalls = 0
        val restored = prepareBenchmarkContext(ds, BenchmarkRunState.BACKUP_RESTORE, { s, _ -> s.take(500) }) { msgs ->
            backupCalls++
            msgs.map { it.copy() }
        }
        assertEquals(1, backupCalls)
        assertEquals(ds.mainBranchMessages.map { it.content }, restored.map { it.content })

        val switched = prepareBenchmarkContext(ds, BenchmarkRunState.BRANCH_SWITCH, { s, _ -> s.take(500) })
        assertEquals(ds.otherBranchMessages.map { it.id }, switched.map { it.id })
    }

    @Test
    fun reportMeasuresLatencyTokensAndAccuracyDropInPercentagePoints() = kotlinx.coroutines.runBlocking {
        val ds = buildLongContextBenchmarkDataset(targetChars = 60_000, seed = 3L)
        var now = 10_000L
        val report = runBenchmarkEvaluation(
            questions = ds.questions.take(20),
            contextForQuestion = { ds.mainBranchMessages.take(10) },
            answerer = { q, _ -> now += 25L; q.acceptedAnswers.joinToString(" ") },
            modelLabel = "timed-model",
            stateLabel = "测试",
            tagToMessageId = ds.tagToMessageId,
            clockMs = { now },
        )
        assertEquals("20 题每题耗时 25ms 总耗时应为 500ms", 500L, report.totalElapsedMs)
        assertEquals(25.0, report.meanLatencyMs, 1e-9)
        assertTrue(report.estimatedPromptTokens > 0L)
        assertEquals(20, report.results.size)
        assertTrue(report.results.all { it.elapsedMs == 25L })

        val later = report.copy(correctCount = report.correctCount - 2, overallAccuracy = report.overallAccuracy - 0.10)
        assertEquals(10.0, accuracyDropPercentagePoints(report, later), 1e-9)
        val tinyDrop = report.copy(overallAccuracy = report.overallAccuracy - 0.035)
        assertEquals(3.5, accuracyDropPercentagePoints(report, tinyDrop), 1e-6)
        assertNotNull(report.categoryAccuracy)
        assertFalse(report.results.isEmpty())
    }
}

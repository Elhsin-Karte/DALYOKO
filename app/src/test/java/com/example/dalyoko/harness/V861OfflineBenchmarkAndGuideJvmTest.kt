package com.example.dalyoko.harness

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V861OfflineBenchmarkAndGuideJvmTest {
    @Test
    fun errorActionGuideCoversReviewScenariosWithActionableThreeAnswers() {
        val cases = listOf(
            "HTTP 401 invalid key sk-x" to "OPEN_API_SETTINGS",
            "HTTP 402 insufficient balance" to "BALANCE_INSUFFICIENT",
            "HTTP 429 too many requests retry-after 5" to "RETRY_AFTER_WAIT",
            "model deepseek-foo not found 404" to "MODEL_UNAVAILABLE",
            "当前模型不支持图片" to "IMAGE_MODEL_UNSUPPORTED",
            "context_length_exceeded maximum context" to "COMPACT_CONTEXT",
            "java.io.IOException: ENOSPC no space left on device" to "STORAGE_FULL",
            "java.net.SocketTimeoutException: timeout connection reset" to "NETWORK_INTERRUPTED",
            "hash mismatch 外部修改冲突" to "EXTERNAL_FILE_CONFLICT",
        )
        for ((raw, expectedKind) in cases) {
            val g = guideForError(raw)
            assertEquals("输入 $raw 应归类为 $expectedKind，实际 ${g.kind}", expectedKind, g.kind)
            assertTrue(g.title.isNotBlank() && g.detail.isNotBlank() && g.actionLabel.isNotBlank())
            assertTrue("详情须回答数据/费用与下一步：${g.detail}", g.detail.contains("下一步") && (g.detail.contains("费用") || g.detail.contains("数据") || g.detail.contains("未") || g.detail.contains("不")))
        }
        assertTrue(guideForError("SocketTimeoutException network 连接中断").detail.contains("费用"))
    }

    @Test
    fun semanticAblationSuiteRunsExactDimensionsScalesStrategiesDeterministicallyAndWritesJson(): Unit = runBlocking {
        val ds10k = buildSemanticBenchmarkDataset(conversationId = "check-10k", targetChars = 10_000, seed = 7L)
        assertEquals(600, ds10k.questions.size)
        for (dim in SemanticDim.entries) {
            assertEquals(dim.label, dim.targetCount, ds10k.questions.count { it.dim == dim })
        }
        assertTrue("10k 规模必须真实容纳 600 条紧凑事实", ds10k.totalMainChars >= 10_000L && ds10k.totalMainChars <= 10_020L)

        val scales = listOf(10_000, 100_000, 500_000, 1_100_000)
        val seeds = listOf(101L, 202L)
        val suite = runSemanticAblationSuite(scales, seeds)
        assertEquals(scales.size * seeds.size * SemanticStrategy.entries.size, suite.runs.size)
        for (r in suite.runs) {
            assertEquals(600, r.questionCount)
            for (v in listOf(r.factRecall, r.factAccuracy, r.updateAccuracy, r.branchLeakage, r.temporalAccuracy, r.citationAccuracy, r.pinnedFactRetention, r.recoveryAccuracyAfterJsonRoundTrip)) {
                assertTrue("指标应在 [0,1] 内：$v", v in 0.0..1.0)
            }
            assertEquals("真实 JSON 备份回环必须无损（指标差为 0）", 0.0, r.recoveryAccuracyDelta, 1e-12)
            assertEquals("N/A (离线无付费调用)", r.realCnyCost)
        }

        // Reproducibility: identical seeds produce identical metrics (no random answer peeking or nondeterministic ordering).
        val suite2 = runSemanticAblationSuite(scales.take(2), seeds.take(1))
        val suite1Again = runSemanticAblationSuite(scales.take(2), seeds.take(1))
        assertEquals(suite1Again.toPrettyJson(), suite2.toPrettyJson())

        // Mechanism-level sanity checks on strategy effects (computed by real scorer, not fixed values).
        for (scale in listOf(100_000, 1_100_000)) {
            val recent = suite.runs.first { it.targetChars == scale.toLong() && it.strategy == SemanticStrategy.RECENT_ONLY.name }
            val full = suite.runs.filter { it.targetChars == scale.toLong() && it.strategy == SemanticStrategy.FULL_CONTEXT_POLICY.name }.map { it.factAccuracy }.average()
            assertTrue("大字符规模下完整策略准确率应显著高于仅保留最近消息：full=$full recent=${recent.factAccuracy}", full > recent.factAccuracy + 0.3)
        }
        for (r in suite.runs.filter { it.strategy == SemanticStrategy.FULL_CONTEXT_POLICY.name }) {
            assertEquals("完整分支隔离策略不得混入平行分支禁用值", 0.0, r.branchLeakage, 1e-12)
            assertEquals("固定事实保留策略应保留全部固定约束", 1.0, r.pinnedFactRetention, 1e-12)
            assertEquals("引用优先保留策略应保持来源标签定位", 1.0, r.citationAccuracy, 1e-12)
        }
        val fullPin = suite.runs.first { it.strategy == SemanticStrategy.SEGMENT_PLUS_PINS.name && it.targetChars == 1_100_000L }
        assertEquals(1.0, fullPin.pinnedFactRetention, 1e-12)

        val out = File(System.getProperty("user.dir"), "build/manual/overnight-2026-12-25/abc-execution/logs/long-context-semantic-ablation.json")
        out.parentFile?.mkdirs()
        out.writeText(suite.toPrettyJson(), Charsets.UTF_8)
        assertTrue(out.isFile && out.length() > 5_000L)

        val sb = StringBuilder("SEMANTIC_ABLATION_JSON=${out.absolutePath}\n")
        for (scale in scales) {
            sb.append("=== scale $scale ===\n")
            for (st in SemanticStrategy.entries) {
                val g = suite.runs.filter { it.targetChars == scale.toLong() && it.strategy == st.name }
                sb.append(st.name).append(" acc=").append(String.format("%.4f", g.map { it.factAccuracy }.average()))
                    .append(" recall=").append(String.format("%.4f", g.map { it.factRecall }.average()))
                    .append(" update=").append(String.format("%.4f", g.map { it.updateAccuracy }.average()))
                    .append(" leak=").append(String.format("%.4f", g.map { it.branchLeakage }.average()))
                    .append(" cite=").append(String.format("%.4f", g.map { it.citationAccuracy }.average()))
                    .append(" pin=").append(String.format("%.4f", g.map { it.pinnedFactRetention }.average())).append('\n')
            }
        }
        println(sb.toString())
    }
}

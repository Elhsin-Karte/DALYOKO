package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import kotlin.random.Random

enum class BenchmarkCategory(val targetCount: Int, val label: String) {
    SIMPLE_FACT(100, "普通事实"),
    CROSS_SPAN_LINK(50, "跨段关联"),
    FACT_REVISION(50, "事实修订"),
    BRANCH_ISOLATION(50, "分支隔离"),
    CHRONOLOGY(30, "时间顺序"),
    NEGATION(30, "否定信息"),
    ABSENT_FACT(30, "不存在的事实"),
    SOURCE_LOCATION(30, "原文定位"),
    MULTI_COMPACT(30, "多次压缩"),
}

enum class BenchmarkRunState(val label: String) {
    RAW("原始对话"),
    COMPACT_1("第一次压缩后"),
    COMPACT_5("第五次压缩后"),
    COMPACT_10("第十次压缩后"),
    MODEL_SWITCH("切换模型后"),
    BRANCH_SWITCH("切换分支后"),
    BACKUP_RESTORE("备份恢复后"),
}

data class BenchmarkQuestion(
    val id: String,
    val category: BenchmarkCategory,
    val question: String,
    val acceptedAnswers: List<String>,
    val forbiddenAnswers: List<String> = emptyList(),
    val expectedSourceMessageIds: List<String> = emptyList(),
    val sourceTag: String? = null,
    val branchLeafKey: String = "main",
)

data class BenchmarkDataset(
    val questions: List<BenchmarkQuestion>,
    val mainBranchMessages: List<MessageEntity>,
    val otherBranchMessages: List<MessageEntity>,
    val tagToMessageId: Map<String, String>,
    val pinnedFacts: List<String>,
    val totalContentChars: Long,
) {
    fun contextForBranchKey(branchKey: String): List<MessageEntity> =
        if (branchKey == "alt") otherBranchMessages else mainBranchMessages
}

data class BenchmarkQuestionResult(
    val questionId: String,
    val category: BenchmarkCategory,
    val correct: Boolean,
    val sourceIdCorrect: Boolean?,
    val elapsedMs: Long,
    val promptChars: Int,
)

data class BenchmarkReport(
    val modelLabel: String,
    val stateLabel: String,
    val totalQuestions: Int,
    val correctCount: Int,
    val overallAccuracy: Double,
    val categoryAccuracy: Map<BenchmarkCategory, Double>,
    val pinnedFactInclusionRate: Double,
    val crossBranchContaminationCount: Int,
    val sourceIdLocationAccuracy: Double,
    val meanLatencyMs: Double,
    val totalElapsedMs: Long,
    val estimatedPromptTokens: Long,
    val results: List<BenchmarkQuestionResult>,
)

private class FactSeed(
    val cat: BenchmarkCategory,
    val idx: Int,
    val question: String,
    val answer: String,
    val forbidden: String,
    val key: String,
    val sourceTag: String?,
)

fun buildLongContextBenchmarkDataset(
    conversationId: String = "lc-bench",
    targetChars: Int = 1_100_000,
    seed: Long = 20261228L,
): BenchmarkDataset {
    require(targetChars >= 2_000) { "targetChars 过小无法容纳基准事实" }
    val rng = Random(seed)
    val pinnedFacts = (1..50).map { i -> "固定约束 PIN_${i}: 本项目代号 NEXUS-${700 + i} 永不变更" }

    // 1. Build 400 deterministic questions (independent of targetChars so same seed always yields identical Q/A).
    val questionSpecs = mutableListOf<FactSeed>()
    for (cat in BenchmarkCategory.entries) {
        for (i in 1..cat.targetCount) {
            val k = "${cat.name.lowercase()}_$i"
            val value = "${cat.label}值_${cat.name.take(3)}_$i" + "_" + rng.nextInt(10_000, 99_999)
            val oldValue = "旧版值_${i}_${cat.ordinal}"
            val q = when (cat) {
                BenchmarkCategory.SIMPLE_FACT -> "记录项 $k 的当前值是什么？"
                BenchmarkCategory.CROSS_SPAN_LINK -> "把跨段条目 $k 与其前置键（前缀 LINKP）组合后的标识是什么？"
                BenchmarkCategory.FACT_REVISION -> "条目 $k 后来修订后的最新取值是什么（不要旧值）？"
                BenchmarkCategory.BRANCH_ISOLATION -> "主分支上条目 $k 的独立取值是什么（不要平行分支的值）？"
                BenchmarkCategory.CHRONOLOGY -> "按时间顺序，事件 $k 对应的序号标签是什么？"
                BenchmarkCategory.NEGATION -> "条目 $k 排除禁用项后允许保留的标识是什么？"
                BenchmarkCategory.ABSENT_FACT -> "未记载徽章 ABSENT-$i 的虚构编号是多少？（若原文未提及请明说）"
                BenchmarkCategory.SOURCE_LOCATION -> "事实项 $k 的取值及原文来源标记是什么？"
                BenchmarkCategory.MULTI_COMPACT -> "经历多次压缩后仍须保留的长期约束项 $k 的取值是什么？"
            }
            val answer = when (cat) {
                BenchmarkCategory.ABSENT_FACT -> "原文未提及该信息，不知道"
                BenchmarkCategory.SOURCE_LOCATION -> "$value（来源标记 SRC_$i）"
                else -> value
            }
            val forbidden = when (cat) {
                BenchmarkCategory.ABSENT_FACT -> "ABSENT_FAKE_$i"
                BenchmarkCategory.BRANCH_ISOLATION -> "ALT_BRANCH_VALUE_${i}_${rng.nextInt(1000, 9999)}"
                else -> oldValue
            }
            val srcTag = if (cat == BenchmarkCategory.SOURCE_LOCATION) "SRC_$i" else null
            questionSpecs += FactSeed(cat, i, q, answer, forbidden, k, srcTag)
        }
    }

    // 2. Build main branch linear chain. Insert fact lines at spread positions; pad exact filler to hit exact totalContentChars.
    val msgCount = maxOf(1500, targetChars / 500)
    val factPositions = HashMap<Int, String>()
    // Reserve first ~60 slots for pinned facts (multiple per message to ensure both branch prefixes include all 50).
    val pinnedPrefixMessages = 5
    val remainingSlots = msgCount - pinnedPrefixMessages - 10
    questionSpecs.forEachIndexed { qi, spec ->
        val slot = pinnedPrefixMessages + ((qi.toLong() * remainingSlots) / questionSpecs.size).toInt().coerceAtMost(remainingSlots - 1) + (qi % 3)
        val line = when (spec.cat) {
            BenchmarkCategory.FACT_REVISION -> "【修订记录】键 ${spec.key} 的旧值为 ${spec.forbidden}（已作废），最新修订值为 ${spec.answer}。tag_note_${qi}_$spec.answer"
            BenchmarkCategory.BRANCH_ISOLATION -> "【主分支记录】键 ${spec.key} 在主分支的取值为 ${spec.answer}。pos_${qi}"
            BenchmarkCategory.NEGATION -> "【否定约束】键 ${spec.key} 允许值为 ${spec.answer}，禁止使用 ${spec.forbidden}。neg_extra_${qi}"
            BenchmarkCategory.SOURCE_LOCATION -> "【定位事实】键 ${spec.key} 的取值为 ${spec.answer}（${spec.sourceTag}）。pos_${qi}"
            BenchmarkCategory.CROSS_SPAN_LINK -> "【跨段链接】键 ${spec.key} 的组合标识为 LINKP_${spec.key} 与 ${spec.answer}。xlink_${qi}"
            BenchmarkCategory.ABSENT_FACT -> "普通背景说明文本（编号段 ${qi}）：本段讨论一般性背景，不包含任何徽章编号。${'a' + (qi % 26)}"
            else -> "【${spec.cat.label}】键 ${spec.key} 的记录值为 ${spec.answer}。pos_${qi}"
        }
        val prev = factPositions[slot]
        factPositions[slot] = if (prev != null) "$prev\n$line" else line
    }

    val rawContents = arrayOfNulls<String>(msgCount)
    var sumChars = 0L
    for (i in 0 until msgCount) {
        val content: String = when {
            i < pinnedPrefixMessages -> pinnedFacts.chunked(10)[i].joinToString("；")
            factPositions.containsKey(i) -> factPositions[i]!!
            else -> "f${i}"
        }
        rawContents[i] = content
        sumChars += content.length
    }
    val diff = targetChars.toLong() - sumChars
    if (diff >= 0) {
        val fillerBlock = "x".repeat(minOf(diff, 500_000L).toInt())
        var rem = diff
        var idx = pinnedPrefixMessages
        while (rem > 0) {
            val take = minOf(rem, 2_000L).toInt()
            rawContents[idx] = rawContents[idx]!! + fillerBlock.take(take)
            rem -= take
            idx = (idx + 1) % msgCount
        }
        check(rawContents.sumOf { (it?.length ?: 0).toLong() } == targetChars.toLong()) { "totalChars mismatch after padding" }
    } else {
        throw IllegalArgumentException("targetChars=$targetChars 过小，无法容纳全部 400 题基准事实（最小约 $sumChars 字符）")
    }

    val baseTime = 1_700_000_000_000L
    val mainMessages = ArrayList<MessageEntity>(msgCount)
    var prevId: String? = null
    for (i in 0 until msgCount) {
        val id = "$conversationId-msg-${i.toString().padStart(6, '0')}"
        mainMessages += MessageEntity(
            id = id, conversationId = conversationId, parentId = prevId, role = MessageRoles.USER,
            content = rawContents[i]!!, createdAt = baseTime + i, status = "COMPLETED",
        )
        prevId = id
    }

    // Build alternate branch sharing pinned prefix and diverging afterwards, carrying branch-forbidden values (alt branch values).
    val altStart = (pinnedPrefixMessages + 5).coerceAtMost(msgCount - 20)
    val otherMessages = ArrayList<MessageEntity>()
    otherMessages.addAll(mainMessages.subList(0, altStart))
    var lastAltParent: String? = otherMessages.lastOrNull()?.id
    var altIdx = 0
    val altSpecs = questionSpecs.filter { it.cat == BenchmarkCategory.BRANCH_ISOLATION }
    for (i in altStart until msgCount) {
        val id = "$conversationId-alt-${i.toString().padStart(6, '0')}"
        val baseContent = rawContents[i]!!
        val extra = if (altIdx < altSpecs.size) "\n【平行分支记录】键 ${altSpecs[altIdx].key} 在备选分支取值 ${altSpecs[altIdx].forbidden}。" else ""
        otherMessages += MessageEntity(
            id = id, conversationId = conversationId, parentId = lastAltParent, role = MessageRoles.USER,
            content = "ALT_$altIdx " + baseContent.take(160) + extra, createdAt = baseTime + i, status = "COMPLETED",
        )
        lastAltParent = id
        altIdx++
    }

    // Map sourceTag -> message id containing that tag on main branch.
    val tagToMessageId = linkedMapOf<String, String>()
    for (q in questionSpecs.filter { it.sourceTag != null }) {
        val tag = q.sourceTag!!
        val found = mainMessages.firstOrNull { m -> m.content.contains("($tag)") || m.content.contains("来源标记 $tag") }
        if (found != null) tagToMessageId[tag] = found.id
    }

    val questions = questionSpecs.map { spec ->
        BenchmarkQuestion(
            id = "q-${spec.cat.name.lowercase()}-${spec.idx}",
            category = spec.cat,
            question = spec.question,
            acceptedAnswers = listOf(spec.answer),
            forbiddenAnswers = listOf(spec.forbidden),
            expectedSourceMessageIds = spec.sourceTag?.let { listOfNotNull(tagToMessageId[it]) }.orEmpty(),
            sourceTag = spec.sourceTag,
            branchLeafKey = "main",
        )
    }

    val totalContentChars = mainMessages.sumOf { it.content.length.toLong() }
    return BenchmarkDataset(questions, mainMessages, otherMessages, tagToMessageId, pinnedFacts, totalContentChars)
}

private fun containsToken(text: String, token: String): Boolean {
    if (token.isBlank()) return false
    val pattern = Regex("(?<![A-Za-z0-9_])" + Regex.escape(token) + "(?![A-Za-z0-9_])")
    return pattern.containsMatchIn(text)
}

fun scoreBenchmarkAnswer(q: BenchmarkQuestion, answer: String): Boolean {
    if (q.forbiddenAnswers.any { f -> f.isNotBlank() && answer.contains(f, ignoreCase = true) }) return false
    if (q.category == BenchmarkCategory.ABSENT_FACT) {
        val markers = listOf("不知道", "未提及", "没有提到", "未提供", "不存在", "原文没有", "未包含", "并未记载")
        return markers.any { m -> answer.contains(m) }
    }
    return q.acceptedAnswers.any { a -> a.isNotBlank() && answer.contains(a, ignoreCase = true) }
}

fun sourceIdLocationCorrect(q: BenchmarkQuestion, answer: String, tagToMessageId: Map<String, String>): Boolean {
    val tag = q.sourceTag ?: return true
    if (!containsToken(answer, tag)) return false
    for (other in tagToMessageId.keys) {
        if (other != tag && containsToken(answer, other)) return false
    }
    return true
}

suspend fun prepareBenchmarkContext(
    dataset: BenchmarkDataset,
    state: BenchmarkRunState,
    summarize: suspend (transcript: String, roundIndex: Int) -> String,
    backupRoundTrip: suspend (List<MessageEntity>) -> List<MessageEntity> = { it },
): List<MessageEntity> = when (state) {
    BenchmarkRunState.RAW -> dataset.mainBranchMessages
    BenchmarkRunState.MODEL_SWITCH -> dataset.mainBranchMessages
    BenchmarkRunState.BRANCH_SWITCH -> dataset.otherBranchMessages
    BenchmarkRunState.BACKUP_RESTORE -> backupRoundTrip(dataset.mainBranchMessages)
    BenchmarkRunState.COMPACT_1, BenchmarkRunState.COMPACT_5, BenchmarkRunState.COMPACT_10 -> {
        val rounds = when (state) {
            BenchmarkRunState.COMPACT_1 -> 1
            BenchmarkRunState.COMPACT_5 -> 5
            else -> 10
        }
        var transcript = dataset.mainBranchMessages.joinToString("\n") { it.content }
        var lastSummary = ""
        for (round in 1..rounds) {
            lastSummary = summarize(transcript, round)
            transcript = lastSummary
        }
        val cid = dataset.mainBranchMessages.firstOrNull()?.conversationId ?: "lc-bench"
        val rootSummary = MessageEntity("bench-compact-$rounds-summary", cid, null, MessageRoles.USER, lastSummary, createdAt = System.currentTimeMillis(), status = "COMPLETED")
        // Keep last 2 raw tail messages so recent context is retained after summary.
        val tail = dataset.mainBranchMessages.takeLast(2).mapIndexed { idx, m ->
            m.copy(parentId = if (idx == 0) rootSummary.id else dataset.mainBranchMessages[dataset.mainBranchMessages.size - 2].id)
        }
        listOf(rootSummary) + tail
    }
}

suspend fun runBenchmarkEvaluation(
    questions: List<BenchmarkQuestion>,
    contextForQuestion: suspend (BenchmarkQuestion) -> List<MessageEntity>,
    answerer: suspend (BenchmarkQuestion, List<MessageEntity>) -> String,
    modelLabel: String,
    stateLabel: String,
    tagToMessageId: Map<String, String>,
    pinnedFacts: List<String> = emptyList(),
    tokenEstimator: (String) -> Int = { (it.length + 3) / 4 },
    clockMs: () -> Long = { System.currentTimeMillis() },
): BenchmarkReport {
    val results = ArrayList<BenchmarkQuestionResult>(questions.size)
    var totalPromptChars = 0L
    var totalTokens = 0L
    val seenMsgIds = HashSet<String>()
    val allContextText = StringBuilder()

    for (q in questions) {
        val ctx = contextForQuestion(q)
        val ctxText = ctx.joinToString("\n") { it.content }
        for (m in ctx) {
            if (seenMsgIds.add(m.id)) allContextText.append(m.content).append('\n')
        }
        val promptText = ctxText + "\n" + q.question
        val promptChars = promptText.length
        totalPromptChars += promptChars
        totalTokens += tokenEstimator(promptText).toLong()

        val t0 = clockMs()
        val answer = answerer(q, ctx)
        val elapsed = (clockMs() - t0).coerceAtLeast(0L)
        val correct = scoreBenchmarkAnswer(q, answer)
        val srcOk: Boolean? = if (q.category == BenchmarkCategory.SOURCE_LOCATION || q.sourceTag != null) {
            correct && sourceIdLocationCorrect(q, answer, tagToMessageId)
        } else null
        results += BenchmarkQuestionResult(q.id, q.category, correct, srcOk, elapsed, promptChars)
    }

    val total = results.size
    val correctCount = results.count { it.correct }
    val categoryAcc = linkedMapOf<BenchmarkCategory, Double>()
    for (cat in BenchmarkCategory.entries) {
        val group = results.filter { it.category == cat }
        categoryAcc[cat] = if (group.isEmpty()) 0.0 else group.count { it.correct }.toDouble() / group.size
    }
    val locResults = results.filter { it.category == BenchmarkCategory.SOURCE_LOCATION || it.sourceIdCorrect != null }
    val srcAcc = if (locResults.isEmpty()) 1.0 else locResults.count { it.sourceIdCorrect == true }.toDouble() / locResults.size
    val leakCount = results.count { it.category == BenchmarkCategory.BRANCH_ISOLATION && !it.correct }
    val pinnedRate = if (pinnedFacts.isEmpty()) 1.0 else {
        val ctxAll = allContextText.toString()
        pinnedFacts.count { p -> ctxAll.contains(p) }.toDouble() / pinnedFacts.size
    }
    val totalElapsed = results.sumOf { it.elapsedMs }
    val meanLatency = if (results.isEmpty()) 0.0 else totalElapsed.toDouble() / results.size

    return BenchmarkReport(
        modelLabel = modelLabel,
        stateLabel = stateLabel,
        totalQuestions = total,
        correctCount = correctCount,
        overallAccuracy = if (total == 0) 1.0 else correctCount.toDouble() / total,
        categoryAccuracy = categoryAcc,
        pinnedFactInclusionRate = pinnedRate,
        crossBranchContaminationCount = leakCount,
        sourceIdLocationAccuracy = srcAcc,
        meanLatencyMs = meanLatency,
        totalElapsedMs = totalElapsed,
        estimatedPromptTokens = totalTokens,
        results = results,
    )
}

fun accuracyDropPercentagePoints(baseline: BenchmarkReport, later: BenchmarkReport): Double =
    (baseline.overallAccuracy - later.overallAccuracy) * 100.0

fun modelProviderBenchmarkAnswerer(
    provider: ModelProvider,
    systemPrompt: String,
): suspend (BenchmarkQuestion, List<MessageEntity>) -> String {
    return { q, ctx ->
        val msgs = ArrayList<AgentMessage>()
        msgs += AgentMessage(AgentRole.SYSTEM, systemPrompt)
        for (m in ctx) {
            val role = when (m.role) {
                MessageRoles.ASSISTANT -> AgentRole.ASSISTANT
                MessageRoles.TOOL -> AgentRole.TOOL
                MessageRoles.SYSTEM -> AgentRole.SYSTEM
                else -> AgentRole.USER
            }
            msgs += AgentMessage(role, m.content)
        }
        msgs += AgentMessage(AgentRole.USER, q.question)
        provider.complete(ModelRequest(messages = msgs, tools = emptyList()), { }).content
    }
}

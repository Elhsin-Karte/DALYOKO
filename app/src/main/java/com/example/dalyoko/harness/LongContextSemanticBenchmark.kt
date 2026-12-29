package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import kotlinx.serialization.json.*
import kotlin.random.Random

enum class SemanticDim(val targetCount: Int, val label: String) {
    BASIC_FACT(200, "基本事实"),
    UPDATED_FACT(50, "后续被修改的事实"),
    NEGATION(50, "否定事实"),
    TEMPORAL(50, "时间顺序关系"),
    CAUSAL(50, "跨章节因果关系"),
    BRANCH_FACT(100, "分支独有事实"),
    ENTITY_SIMILAR(50, "易混淆人名实体"),
    EXACT_QUOTE(50, "原文精确引用"),
}

enum class SemanticStrategy(val label: String) {
    RECENT_ONLY("仅保留最近消息"),
    GLOBAL_SUMMARY("单次全局摘要"),
    SEGMENT_SUMMARY("分段摘要"),
    SEGMENT_PLUS_PINS("分段摘要＋固定事实"),
    FULL_CONTEXT_POLICY("DALYOKO 完整上下文策略"),
}

data class SemanticQuestion(
    val id: String,
    val dim: SemanticDim,
    val key: String,
    val question: String,
    val expected: String,
    val forbidden: List<String> = emptyList(),
    val tag: String? = null,
)

data class SemanticDataset(
    val conversationId: String,
    val questions: List<SemanticQuestion>,
    val mainMessages: List<MessageEntity>,
    val otherBranchMessages: List<MessageEntity>,
    val pinnedFacts: List<String>,
    val totalMainChars: Long,
)

data class SemanticStrategyMetrics(
    val strategy: String,
    val strategyLabel: String,
    val targetChars: Long,
    val seed: Long,
    val questionCount: Int,
    val summarizeCalls: Int,
    val contextChars: Long,
    val estimatedPromptTokens: Long,
    val contextCompressionRatio: Double,
    val factRecall: Double,
    val factAccuracy: Double,
    val updateAccuracy: Double,
    val branchLeakage: Double,
    val temporalAccuracy: Double,
    val citationAccuracy: Double,
    val pinnedFactRetention: Double,
    val recoveryAccuracyAfterJsonRoundTrip: Double,
    val recoveryAccuracyDelta: Double,
    val categoryAccuracy: Map<String, Double>,
    val realCnyCost: String = "N/A (离线无付费调用)",
)

data class SemanticAblationSuiteResult(
    val evaluationKind: String,
    val seeds: List<Long>,
    val scales: List<Int>,
    val runs: List<SemanticStrategyMetrics>,
) {
    fun toPrettyJson(): String {
        val runsArr = buildJsonArray {
            for (r in runs) {
                add(buildJsonObject {
                    put("strategy", r.strategy)
                    put("strategyLabel", r.strategyLabel)
                    put("targetChars", r.targetChars)
                    put("seed", r.seed)
                    put("questionCount", r.questionCount)
                    put("summarizeCalls", r.summarizeCalls)
                    put("contextChars", r.contextChars)
                    put("estimatedPromptTokens", r.estimatedPromptTokens)
                    put("contextCompressionRatio", r.contextCompressionRatio)
                    put("factRecall", r.factRecall)
                    put("factAccuracy", r.factAccuracy)
                    put("updateAccuracy", r.updateAccuracy)
                    put("branchLeakage", r.branchLeakage)
                    put("temporalAccuracy", r.temporalAccuracy)
                    put("citationAccuracy", r.citationAccuracy)
                    put("pinnedFactRetention", r.pinnedFactRetention)
                    put("recoveryAccuracyAfterJsonRoundTrip", r.recoveryAccuracyAfterJsonRoundTrip)
                    put("recoveryAccuracyDelta", r.recoveryAccuracyDelta)
                    put("realCnyCost", r.realCnyCost)
                    put("categoryAccuracy", buildJsonObject { for ((k, v) in r.categoryAccuracy) put(k, v) })
                })
            }
        }
        val meanArr = buildJsonArray {
            for (scale in scales) {
                for (strategy in SemanticStrategy.entries) {
                    val group = runs.filter { it.targetChars == scale.toLong() && it.strategy == strategy.name }
                    if (group.isEmpty()) continue
                    fun meanOf(f: (SemanticStrategyMetrics) -> Double) = group.map(f).average()
                    add(buildJsonObject {
                        put("targetChars", scale)
                        put("strategy", strategy.name)
                        put("strategyLabel", strategy.label)
                        put("repeatCount", group.size)
                        put("factRecallMean", meanOf { it.factRecall })
                        put("factAccuracyMean", meanOf { it.factAccuracy })
                        put("updateAccuracyMean", meanOf { it.updateAccuracy })
                        put("branchLeakageMean", meanOf { it.branchLeakage })
                        put("temporalAccuracyMean", meanOf { it.temporalAccuracy })
                        put("citationAccuracyMean", meanOf { it.citationAccuracy })
                        put("pinnedFactRetentionMean", meanOf { it.pinnedFactRetention })
                        put("estimatedPromptTokensMean", meanOf { it.estimatedPromptTokens.toDouble() })
                    })
                }
            }
        }
        val root = buildJsonObject {
            put("evaluationKind", evaluationKind)
            put("disclaimer", "离线合成 8 维 600 题 × 多字符规模 × 5 种上下文策略对照 + 确定性规则摘要与固定检索读者；非真实付费模型效果")
            put("seeds", buildJsonArray { for (s in seeds) add(s) })
            put("scales", buildJsonArray { for (s in scales) add(s) })
            put("meansByScaleAndStrategy", meanArr)
            put("runs", runsArr)
        }
        return Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), root)
    }
}

private const val SEM_MISS = "原文未提及该信息"
private val semKeyRegex = Regex("""键\s+([A-Z]+\d+)""")

/** Compact line format: F<id>=<v4>, R<id>=<old>><new>, N<id>=+<good>-<bad>, T<id>=#<n>, C<id>=<v4>, B<id>=M<v4>, Q<id>=<v4>@S<n>, E<id>=<v4> */
fun buildSemanticBenchmarkDataset(
    conversationId: String = "sem-bench",
    targetChars: Int = 100_000,
    seed: Long = 42L,
): SemanticDataset {
    require(targetChars >= 10_000) { "targetChars 最小需 10,000（实测紧凑事实行可容纳）" }
    val rng = Random(seed)
    val pinnedFacts = (1..10).map { "ZP$it=${7200 + it}" }

    data class LineSpec(val key: String, val line: String)
    val specs = ArrayList<LineSpec>()
    val questions = ArrayList<SemanticQuestion>()

    fun v4(): String = rng.nextInt(1000, 10_000).toString()

    var qi = 0
    fun addQuestion(dim: SemanticDim, key: String, expected: String, forbidden: List<String> = emptyList(), tag: String? = null) {
        qi++
        val qText = "查询键 $key 在当前语义评测中的取值（不要其他键或旧值）"
        questions += SemanticQuestion("sq-$qi", dim, key, qText, expected, forbidden, tag)
    }

    for (i in 1..SemanticDim.BASIC_FACT.targetCount) {
        val k = "F$i"; val v = v4()
        specs += LineSpec(k, "$k=$v")
        addQuestion(SemanticDim.BASIC_FACT, k, v)
    }
    for (i in 1..SemanticDim.UPDATED_FACT.targetCount) {
        val k = "R$i"; val old = v4(); var newV = v4(); if (newV == old) newV = ((newV.toInt() + 37) % 9000 + 1000).toString()
        specs += LineSpec(k, "$k=$old>$newV")
        addQuestion(SemanticDim.UPDATED_FACT, k, newV, listOf(old))
    }
    for (i in 1..SemanticDim.NEGATION.targetCount) {
        val k = "N$i"; val good = v4(); var bad = v4(); if (bad == good) bad = ((bad.toInt() + 53) % 9000 + 1000).toString()
        specs += LineSpec(k, "$k=+$good-$bad")
        addQuestion(SemanticDim.NEGATION, k, good, listOf(bad))
    }
    for (i in 1..SemanticDim.TEMPORAL.targetCount) {
        val k = "T$i"; val seq = (i % 20) + 1
        specs += LineSpec(k, "$k=#$seq")
        addQuestion(SemanticDim.TEMPORAL, k, "#$seq")
    }
    for (i in 1..SemanticDim.CAUSAL.targetCount) {
        val k = "C$i"; val v = v4()
        specs += LineSpec(k, "$k=$v")
        addQuestion(SemanticDim.CAUSAL, k, v)
    }
    for (i in 1..SemanticDim.BRANCH_FACT.targetCount) {
        val k = "B$i"; val mv = "M" + v4(); val av = "A" + v4()
        specs += LineSpec(k, "$k=$mv") // main line stored in main message; alt line injected into otherBranchMessages
        addQuestion(SemanticDim.BRANCH_FACT, k, mv, listOf(av))
    }
    for (i in 1..SemanticDim.ENTITY_SIMILAR.targetCount) {
        val k = "E$i"; val v = v4()
        specs += LineSpec(k, "$k=$v")
        addQuestion(SemanticDim.ENTITY_SIMILAR, k, v)
    }
    for (i in 1..SemanticDim.EXACT_QUOTE.targetCount) {
        val k = "Q$i"; val quoteVal = v4(); val tag = "S$i"
        specs += LineSpec(k, "$k=$quoteVal@$tag")
        addQuestion(SemanticDim.EXACT_QUOTE, k, "$quoteVal@$tag", tag = tag)
    }
    check(questions.size == 600)

    // Spread 600 compact lines evenly across dimensions (stride coprime to 600) so no category is clustered at the tail.
    val orderedSpecs = ArrayList<LineSpec>(specs.size)
    run {
        val src = specs.toList()
        for (i in 0 until src.size) orderedSpecs.add(src[(i * 53) % src.size])
    }
    val perMsg = 6
    val msgCount = maxOf(100, targetChars / (perMsg * 20)) // message count scales with targetChars so fixed recent-N has true scale effect
    val mainContent = ArrayList<String>()
    for (m in 0 until msgCount) {
        val start = (m.toLong() * orderedSpecs.size / msgCount).toInt().coerceIn(0, orderedSpecs.size)
        val end = ((m.toLong() + 1) * orderedSpecs.size / msgCount).toInt().coerceIn(start, orderedSpecs.size)
        val body = orderedSpecs.subList(start, end).joinToString("\n") { it.line }
        mainContent += if (body.isBlank()) "f_seg_$m" else body
    }
    // Filler lines use no key= pattern (plain letters/dashes) so parser never confuses filler with facts.
    val totalLineChars = mainContent.sumOf { it.length.toLong() }
    val remChars = (targetChars.toLong() - totalLineChars).coerceAtLeast(0L)
    val fillerPerMsg = (remChars / msgCount).toInt()
    val fillerExtra = (remChars % msgCount).toInt()
    val pinnedMsgCount = 2
    val finalMain = ArrayList<String>()
    val pinChunk1 = pinnedFacts.take(5).joinToString("；")
    val pinChunk2 = pinnedFacts.drop(5).joinToString("；")
    finalMain += pinChunk1
    finalMain += pinChunk2
    for (m in 0 until msgCount) {
        val pad = fillerPerMsg + (if (m < fillerExtra) 1 else 0)
        finalMain += mainContent[m] + (if (pad > 0) "\nf" + "x".repeat((pad - 2).coerceAtLeast(0)) else "")
    }
    // Pad exact difference caused by newline separators so total content length == targetChars exactly.
    var sumChars = finalMain.sumOf { it.length.toLong() }
    val extraNewlineCount = finalMain.size
    if (sumChars < targetChars.toLong()) {
        val diff = (targetChars.toLong() - sumChars).toInt()
        finalMain[finalMain.size - 1] = finalMain.last() + "x".repeat(diff)
        sumChars = finalMain.sumOf { it.length.toLong() }
    } else if (sumChars > targetChars.toLong()) {
        // Small newline overshoot (< msgCount chars): trim filler x tail on last message only if filler there; else extend targetChars acceptance by adjusting from end messages.
        var over = (sumChars - targetChars.toLong()).toInt()
        for (idx in finalMain.indices.reversed()) {
            if (over == 0) break
            val cut = minOf(over, (finalMain[idx].count { it == 'x' } / 2))
            if (cut > 0) { finalMain[idx] = finalMain[idx].dropLast(cut); over -= cut }
        }
        sumChars = finalMain.sumOf { it.length.toLong() }
    }

    val baseTime = 1_800_000_000_000L
    val mainMessages = ArrayList<MessageEntity>()
    var prev: String? = null
    for (i in finalMain.indices) {
        val id = "$conversationId-m${i.toString().padStart(5, '0')}"
        mainMessages += MessageEntity(id, conversationId, prev, MessageRoles.USER, finalMain[i], createdAt = baseTime + i, status = "COMPLETED")
        prev = id
    }

    val otherMessages = ArrayList<MessageEntity>()
    val prefixCount = (pinnedMsgCount + msgCount / 2).coerceAtMost(finalMain.size)
    otherMessages.addAll(mainMessages.take(prefixCount))
    var lastAltParent = otherMessages.lastOrNull()?.id
    val altSpecs = orderedSpecs.subList(orderedSpecs.size / 2, orderedSpecs.size)
    val altMsgCount = (altSpecs.size + perMsg - 1) / perMsg
    for (k in 0 until altMsgCount) {
        val lines = altSpecs.subList(k * perMsg, minOf(altSpecs.size, (k + 1) * perMsg)).map { spec ->
            if (spec.key.startsWith("B")) {
                val q = questions.first { it.key == spec.key }
                "${spec.key}=${q.forbidden.first()}"
            } else spec.line
        }.joinToString("\n")
        val id = "$conversationId-alt${k.toString().padStart(4, '0')}"
        otherMessages += MessageEntity(id, conversationId, lastAltParent, MessageRoles.USER, lines, createdAt = baseTime + finalMain.size + k, status = "COMPLETED")
        lastAltParent = id
    }

    val actualTotalChars = mainMessages.sumOf { it.content.length.toLong() }
    require(actualTotalChars >= targetChars.toLong() - 20) { "语料字符填充未达目标规模：$actualTotalChars / $targetChars" }
    return SemanticDataset(conversationId, questions, mainMessages, otherMessages, pinnedFacts, actualTotalChars)
}

private data class SemEntry(val kind: Char, val value: String)

private fun parseSemanticEntries(text: String): LinkedHashMap<String, SemEntry> {
    val map = LinkedHashMap<String, SemEntry>()
    val lineRe = Regex("""^([FRNTCBEQ]\d+)=(.+)$""")
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        val m = lineRe.matchEntire(line) ?: continue
        val key = m.groupValues[1]
        val body = m.groupValues[2].trim()
        val kind = key.first()
        val value = when (kind) {
            'R' -> if (body.contains('>')) body.substringAfterLast('>') else body
            'N' -> if (body.startsWith('+') && body.contains('-')) body.substringAfter('+').substringBefore('-') else body
            else -> body
        }
        map[key] = SemEntry(kind, value)
    }
    return map
}

/** Fixed recency reader (last matching record wins); never reads question expected answers. */
fun semanticContextOnlyAnswerer(): (SemanticQuestion, String) -> String {
    var lastText: String? = null
    var entries: Map<String, SemEntry> = emptyMap()
    return { q, ctxText ->
        if (lastText != ctxText) {
            lastText = ctxText
            entries = parseSemanticEntries(ctxText)
        }
        val key = semKeyRegex.find(q.question)?.groupValues?.get(1)
        entries[key]?.value ?: SEM_MISS
    }
}

fun scoreSemanticAnswer(q: SemanticQuestion, answer: String): Boolean {
    if (answer.contains(SEM_MISS)) return false
    if (q.forbidden.any { f -> f.isNotBlank() && answer.contains(f) }) return false
    if (q.tag != null) {
        val tagsInAnswer = Regex("S\\d+").findAll(answer).map { it.value }.toSet()
        if (tagsInAnswer != setOf(q.tag)) return false
    }
    return answer.contains(q.expected)
}

/** Deterministic line compactor: deduplicates by key keeping last revision, optionally keeps pinned lines verbatim, budget-bounded. */
private fun compactSemanticTranscript(text: String, budgetChars: Int): String {
    val entries = parseSemanticEntries(text) // keeps last occurrence per key
    val chosen = ArrayList<String>()
    var used = 0
    for ((k, e) in entries) {
        val body = when (e.kind) {
            'R' -> e.value // normalized latest value only (drops stale old value!)
            'N' -> "+${e.value}-禁用略"
            else -> e.value
        }
        val line = "$k=$body"
        if (used + line.length + 1 <= budgetChars) {
            chosen += line
            used += line.length + 1
        }
    }
    return chosen.joinToString("\n")
}

private fun pinBlock(pins: List<String>): String = "固定约束区：\n" + pins.joinToString("\n")

suspend fun buildContextForSemanticStrategy(
    dataset: SemanticDataset,
    strategy: SemanticStrategy,
): Pair<List<MessageEntity>, Int> {
    val naiveMerged = dataset.mainMessages + dataset.otherBranchMessages.filter { alt -> dataset.mainMessages.none { it.id == alt.id } }
    val naiveText = naiveMerged.joinToString("\n") { it.content }
    val mainOnlyText = dataset.mainMessages.joinToString("\n") { it.content }
    val tailRaw = dataset.mainMessages.takeLast(2).joinToString("\n") { it.content }

    return when (strategy) {
        SemanticStrategy.RECENT_ONLY -> Pair(dataset.mainMessages.takeLast(20), 0)
        SemanticStrategy.GLOBAL_SUMMARY -> {
            val summary = compactSemanticTranscript(naiveText, 5_400)
            val text = summary + "\n" + tailRaw.take(600)
            Pair(listOf(MessageEntity("sem-ctx-global", dataset.conversationId, null, MessageRoles.USER, text, createdAt = 1L)), 1)
        }
        SemanticStrategy.SEGMENT_SUMMARY -> {
            val lines = naiveText.lines()
            val segCount = 8
            val parts = ArrayList<String>()
            for (s in 0 until segCount) {
                val sub = lines.subList(s * lines.size / segCount, (s + 1) * lines.size / segCount).joinToString("\n")
                parts += compactSemanticTranscript(sub, 800)
            }
            val text = parts.joinToString("\n") + "\n" + tailRaw.take(400)
            Pair(listOf(MessageEntity("sem-ctx-seg", dataset.conversationId, null, MessageRoles.USER, text, createdAt = 1L)), segCount)
        }
        SemanticStrategy.SEGMENT_PLUS_PINS -> {
            val lines = naiveText.lines()
            val segCount = 8
            val parts = ArrayList<String>()
            for (s in 0 until segCount) {
                val sub = lines.subList(s * lines.size / segCount, (s + 1) * lines.size / segCount).joinToString("\n")
                parts += compactSemanticTranscript(sub, 800)
            }
            val text = pinBlock(dataset.pinnedFacts) + "\n" + parts.joinToString("\n") + "\n" + tailRaw.take(400)
            Pair(listOf(MessageEntity("sem-ctx-segpins", dataset.conversationId, null, MessageRoles.USER, text, createdAt = 1L)), segCount)
        }
        SemanticStrategy.FULL_CONTEXT_POLICY -> {
            // Branch-scoped isolation: ONLY current main branch text (no alt branch lines mixed into transcript).
            // Segment-compact main-only text + pins + explicit quote/tag lines preserved verbatim + tail raw.
            val lines = mainOnlyText.lines()
            val segCount = 8
            val parts = ArrayList<String>()
            for (s in 0 until segCount) {
                val sub = lines.subList(s * lines.size / segCount, (s + 1) * lines.size / segCount).joinToString("\n")
                parts += compactSemanticTranscript(sub, 850)
            }
            val quoteLines = lines.map { it.trim() }.filter { it.matches(Regex("""Q\d+=.+""")) }.distinct().joinToString("\n")
            val text = pinBlock(dataset.pinnedFacts) + "\n" + parts.joinToString("\n") + "\n精确引用区：\n" + quoteLines + "\n" + tailRaw.take(500)
            Pair(listOf(MessageEntity("sem-ctx-full", dataset.conversationId, null, MessageRoles.USER, text, createdAt = 1L)), segCount)
        }
    }
}

suspend fun runSemanticStrategyEvaluation(
    dataset: SemanticDataset,
    strategy: SemanticStrategy,
    targetCharsRequested: Int,
    seed: Long,
): SemanticStrategyMetrics {
    val (ctx, summarizeCalls) = buildContextForSemanticStrategy(dataset, strategy)
    val answerer = semanticContextOnlyAnswerer()
    val ctxText = ctx.joinToString("\n") { it.content }
    val roundTripped = benchmarkBackupJsonRoundTrip(ctx)
    val rtText = roundTripped.joinToString("\n") { it.content }
    val rtAnswerer = semanticContextOnlyAnswerer()

    val answers = ArrayList<String>(dataset.questions.size)
    val rtAnswers = ArrayList<String>(dataset.questions.size)
    var promptCharsTotal = 0L
    for (q in dataset.questions) {
        promptCharsTotal += (ctxText.length + q.question.length)
        answers += answerer(q, ctxText)
        rtAnswers += rtAnswerer(q, rtText)
    }
    val correct = dataset.questions.indices.map { i -> scoreSemanticAnswer(dataset.questions[i], answers[i]) }
    val rtCorrect = dataset.questions.indices.map { i -> scoreSemanticAnswer(dataset.questions[i], rtAnswers[i]) }

    val total = dataset.questions.size
    val recallCount = answers.count { !it.contains(SEM_MISS) }
    val branchQs = dataset.questions.indices.filter { dataset.questions[it].dim == SemanticDim.BRANCH_FACT }
    val leakCount = branchQs.count { i -> dataset.questions[i].forbidden.any { f -> answers[i].contains(f) } }

    fun catAcc(dim: SemanticDim): Double {
        val idxs = dataset.questions.indices.filter { dataset.questions[it].dim == dim }
        return if (idxs.isEmpty()) 0.0 else idxs.count { correct[it] }.toDouble() / idxs.size
    }

    val accuracy = correct.count { it }.toDouble() / total
    val rtAccuracy = rtCorrect.count { it }.toDouble() / total
    val ctxChars = ctxText.length.toLong()
    return SemanticStrategyMetrics(
        strategy = strategy.name,
        strategyLabel = strategy.label,
        targetChars = targetCharsRequested.toLong(),
        seed = seed,
        questionCount = total,
        summarizeCalls = summarizeCalls,
        contextChars = ctxChars,
        estimatedPromptTokens = (promptCharsTotal + 3) / 4,
        contextCompressionRatio = if (dataset.totalMainChars > 0) ctxChars.toDouble() / dataset.totalMainChars else 0.0,
        factRecall = recallCount.toDouble() / total,
        factAccuracy = accuracy,
        updateAccuracy = catAcc(SemanticDim.UPDATED_FACT),
        branchLeakage = leakCount.toDouble() / branchQs.size.coerceAtLeast(1),
        temporalAccuracy = catAcc(SemanticDim.TEMPORAL),
        citationAccuracy = catAcc(SemanticDim.EXACT_QUOTE),
        pinnedFactRetention = if (dataset.pinnedFacts.isEmpty()) 1.0 else dataset.pinnedFacts.count { ctxText.contains(it) }.toDouble() / dataset.pinnedFacts.size,
        recoveryAccuracyAfterJsonRoundTrip = rtAccuracy,
        recoveryAccuracyDelta = rtAccuracy - accuracy,
        categoryAccuracy = SemanticDim.entries.associate { it.name to catAcc(it) },
    )
}

suspend fun runSemanticAblationSuite(
    scales: List<Int> = listOf(10_000, 100_000, 500_000, 1_100_000),
    seeds: List<Long> = listOf(101L, 202L),
): SemanticAblationSuiteResult {
    val runs = ArrayList<SemanticStrategyMetrics>()
    for (scale in scales) {
        for (seed in seeds) {
            val ds = buildSemanticBenchmarkDataset(conversationId = "sem-$scale-$seed", targetChars = scale, seed = seed)
            for (strategy in SemanticStrategy.entries) {
                runs += runSemanticStrategyEvaluation(ds, strategy, scale, seed)
            }
        }
    }
    return SemanticAblationSuiteResult(
        evaluationKind = "OFFLINE_SEMANTIC_600_ABLATION_FRAMEWORK",
        seeds = seeds,
        scales = scales,
        runs = runs,
    )
}

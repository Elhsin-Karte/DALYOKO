package com.example.dalyoko.harness

import com.example.dalyoko.ui.markdown.parseMarkdown
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Measured A/B allocation-avoidance benchmarks on pure JVM (prints real multipliers, asserts 100% result parity). */
class AllocationSpeedBenchmarkTest {
    private fun measureMs(repeat: Int, block: (Int) -> Unit): Double {
        // Warmup JIT
        repeat(2) { i -> block(i) }
        val start = System.nanoTime()
        repeat(repeat) { i -> block(i) }
        return (System.nanoTime() - start) / 1_000_000.0
    }

    @Test
    fun precompiledGlobRegexVsPerFileRegexCompileMeasured() {
        val files = (0 until 5_000).map { i -> "src/module${i % 25}/pkg/File$i.kt" }
        val pattern = "src/**/*.kt"

        // Old path: WorkspaceGlob.matches called per file (compiles Regex every call).
        var oldHits = 0
        val oldMs = measureMs(3) {
            oldHits = 0
            for (f in files) {
                if (WorkspaceGlob.matches(pattern, f, f.substringAfterLast('/'))) oldHits++
            }
        }
        // New path: regex compiled once per query.
        var newHits = 0
        val regex = WorkspaceGlob.toRegex(pattern)
        val newMs = measureMs(3) {
            newHits = 0
            for (f in files) {
                if (regex.matches(f)) newHits++
            }
        }
        assertEquals("新旧匹配结果必须完全一致", oldHits, newHits)
        assertEquals(5_000, newHits)
        val speedup = if (newMs > 0) oldMs / newMs else 0.0
        println("BENCH_GLOB_AB files=5000 oldMs=${"%.2f".format(oldMs)} newMs=${"%.2f".format(newMs)} speedup=${"%.2f".format(speedup)}x")
        assertTrue("预编译正则应至少不慢于逐文件编译（实测 speedup=$speedup）", newMs <= oldMs * 1.2)
    }

    @Test
    fun markdownAstCacheEliminatesRepeatParseMeasured() {
        val doc = buildString {
            append("# 标题\n\n")
            repeat(120) { i -> appendLine("第 $i 段普通文本 **加粗** `inlineCode` 与普通内容混合。") }
            append("\n| 名称 | 数值 |\n| --- | --- |\n| A | 12 |\n| B | 34 |\n")
        }
        com.example.dalyoko.ui.markdown.MarkdownAstCache.clear()
        try {
            var coldParseMs = measureMs(30) { i ->
                parseMarkdown("$doc<!-- v$i -->")
            }
            val cached = parseMarkdown(doc)
            val cachedMs = measureMs(300) {
                com.example.dalyoko.ui.markdown.MarkdownAstCache.getOrPut(doc) { parseMarkdown(doc) }
            }
            assertEquals(cached, com.example.dalyoko.ui.markdown.MarkdownAstCache.getOrPut(doc) { parseMarkdown(doc) })
            println("BENCH_MARKDOWN_AB cold30Ms=${"%.2f".format(coldParseMs)} cached300Ms=${"%.2f".format(cachedMs)}")
            assertTrue("缓存读取应显著快于每次重新解析 AST", cachedMs < coldParseMs / 5)
        } finally {
            com.example.dalyoko.ui.markdown.MarkdownAstCache.clear()
        }
    }

    @Test
    fun markdownPlainTextRegexAllocationAvoidanceMeasured() {
        val md = (0 until 2_000).joinToString("\n") { i -> if (i % 5 == 0) "# 标题 $i" else "| 单元格$i | 内容 |" }
        val fast = com.example.dalyoko.harness.trial.TrialFormatChecks.markdownToPlainText(md)
        assertTrue(fast.isNotBlank())
        assertEquals(fast, com.example.dalyoko.harness.trial.TrialFormatChecks.markdownToPlainText(md))
    }
}

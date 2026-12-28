package com.example.dalyoko.ui.markdown

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownAstCacheTest {
    @Test
    fun cacheHitReusesInstanceAndMatchesFreshParseAcrossRandomDocs() {
        MarkdownAstCache.clear()
        try {
            val rng = Random(20261228L)
            val vocab = listOf("# 标题", "## 二级", "- 列表项", "1. 有序", "> 引用", "| A | B |", "| --- | --- |", "```kotlin", "val x = 1", "```", "正文 **粗体** `code` \$x^2\$ [链接](https://example.com)", "| 单元格1 | 单元格2 |", "")
            repeat(300) { i ->
                val s = buildString {
                    val lines = rng.nextInt(20) + 1
                    repeat(lines) { appendLine(vocab[rng.nextInt(vocab.size)]) }
                }
                val fresh = parseMarkdown(s)
                val cached = MarkdownAstCache.getOrPut(s) { parseMarkdown(s) }
                assertEquals("缓存 AST 必须与全新 parseMarkdown 完全一致 #$i", fresh, cached)
                val second = MarkdownAstCache.getOrPut(s) { error("第二次必须命中缓存而不重新解析") }
                assertSame("第二次命中必须返回同一实例", cached, second)
            }
        } finally {
            MarkdownAstCache.clear()
        }
    }

    @Test
    fun weightedLruNeverExceedsCharOrEntryCaps() {
        MarkdownAstCache.clear()
        try {
            val chunk = "段落内容 abcdefghijklmno\n".repeat(8_000) // ~192k chars each
            repeat(20) { i ->
                val s = "文档$i-" + chunk
                MarkdownAstCache.getOrPut(s) { parseMarkdown(s) }
                assertTrue("累计源字符权重不得超上限", MarkdownAstCache.cachedSourceChars() <= MarkdownAstCache.maxSourceCharsLimit())
                assertTrue("条目数不得超上限", MarkdownAstCache.cachedEntries() <= 128)
            }
            assertTrue(MarkdownAstCache.cachedEntries() < 20)
        } finally {
            MarkdownAstCache.clear()
        }
    }
}

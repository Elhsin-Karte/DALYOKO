package com.example.dalyoko.harness

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.ui.markdown.MarkdownAstCache
import com.example.dalyoko.ui.markdown.MarkdownText
import com.example.dalyoko.ui.theme.DalyokoTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies that scrolling a long Markdown chat back and forth causes ZERO repeat AST parses with bounded cache RAM. */
@RunWith(AndroidJUnit4::class)
class LongChatScrollMemoryInstrumentedTest {
    @get:Rule val composeRule = createComposeRule()

    private fun sampleDoc(idx: Int): String = buildString {
        appendLine("### 第 $idx 条分析摘要")
        appendLine("这段文本包含 **加粗重点**、`inlineCode` 与普通长句内容，用来模拟真实长对话中的一条助手回复。")
        repeat(4) { appendLine("- 要点 $it：参数与上下文一致，结果可复核。") }
        appendLine("| 列A | 列B |")
        appendLine("| --- | --- |")
        appendLine("| $idx | ${idx * 2} |")
        appendLine()
        appendLine("```kotlin\nval total = $idx + 1\nprintln(total)\n```")
    }

    @Test
    fun scrollBackOverLongMarkdownListDoesZeroRepeatParsesWithBoundedMemory() = runBlocking {
        MarkdownAstCache.clear()
        val docs = List(120) { sampleDoc(it) }
        val totalChars = docs.sumOf { it.length }
        assertTrue("120 条测试文档总字符应在缓存权重预算内", totalChars < MarkdownAstCache.maxSourceCharsLimit())
        val listState = LazyListState(0)

        try {
            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    LazyColumn(state = listState) {
                        items(docs, key = { it }) { doc -> MarkdownText(source = doc) }
                    }
                }
            }
            suspend fun jumpTo(i: Int) {
                val done = CompletableDeferredMarker()
                CoroutineScope(Dispatchers.Main).launch {
                    listState.scrollToItem(i)
                    done.signal()
                }
                done.await()
            }

            // Pass 1: visit positions so surrounding messages are parsed once into cache.
            val positions = listOf(0, 25, 50, 75, 100, 119)
            for (i in positions) jumpTo(i)
            val missesAfterPass1 = MarkdownAstCache.missLoadCount()
            assertTrue("第一轮应当有真实解析发生", missesAfterPass1 > 0)

            // Pass 2: revisit the EXACT SAME positions (reversed, items left composition in between) -> 0 repeat parses.
            for (i in positions.asReversed()) jumpTo(i)
            val missesAfterPass2 = MarkdownAstCache.missLoadCount()
            assertEquals("第二轮滚回已加载过的消息时重复 parseMarkdown 次数必须为 0（缓存命中免重解析）", missesAfterPass1, missesAfterPass2)
            assertTrue("缓存权重不得超过上限", MarkdownAstCache.cachedSourceChars() <= MarkdownAstCache.maxSourceCharsLimit())

            val runtime = Runtime.getRuntime()
            val usedJavaHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
            val memInfo = android.app.ActivityManager.MemoryInfo()
            val am = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(android.app.ActivityManager::class.java)
            am?.getMemoryInfo(memInfo)
            val b = android.os.Bundle().apply {
                putString(
                    "perf",
                    """{"metric":"longChatScrollCache","items":${docs.size},"missLoadsPass1":$missesAfterPass1,"repeatParsesPass2":${missesAfterPass2 - missesAfterPass1},"cachedSourceChars":${MarkdownAstCache.cachedSourceChars()},"usedJavaHeapMb":${"%.1f".format(usedJavaHeapMb)}}""",
                )
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, b)
        } finally {
            MarkdownAstCache.clear()
        }
    }

    private class CompletableDeferredMarker {
        private val d = kotlinx.coroutines.CompletableDeferred<Unit>()
        fun signal() { d.complete(Unit) }
        suspend fun await() = d.await()
    }
}

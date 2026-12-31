package com.example.dalyoko.data

import com.example.dalyoko.data.budget.BudgetGate
import com.example.dalyoko.data.budget.BudgetGateConfig
import com.example.dalyoko.data.budget.BudgetLimits
import com.example.dalyoko.data.budget.InMemoryBudgetStore
import com.example.dalyoko.data.budget.PriceCatalog
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.WebFetchTool
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgW2BudgetAndWebFetchRedJvmTest {

    @Test
    fun bug9AddPoolBudgetOverflowThrowsFriendlyChineseIllegalArgument() = runBlocking {
        val store = InMemoryBudgetStore()
        val gate = BudgetGate(
            store = store,
            configProvider = { BudgetGateConfig(BudgetLimits(dailyLimitMicros = Long.MAX_VALUE, taskLimitMicros = Long.MAX_VALUE, taskMaxRequests = 10), PriceCatalog(customRules = emptyList(), fxDate = "2026-12-31")) },
            dayKeyProvider = { "2026-12-31" },
        )
        val r = runCatching {
            gate.addPoolBudget("pool-overflow", Long.MAX_VALUE - 100L, defaultLimitMicros = 1000L)
            gate.addPoolBudget("pool-overflow", 500L)
        }
        val ex = r.exceptionOrNull()
        assertTrue("预算金额溢出应抛友好中文 IllegalArgumentException，而不是原始 ${ex?.javaClass?.name}：${ex?.message}", ex is IllegalArgumentException && ex !is ArithmeticException)
        assertTrue(ex?.message.orEmpty().contains("预算"))
    }

    @Test
    fun bug9ExtremePricePreviewOverflowThrowsFriendlyChineseIllegalArgument() = runBlocking {
        val extremeRule = PriceRule(
            ruleId = "extreme-overflow",
            providerMatch = "overflow-host",
            modelPattern = "*",
            currency = "CNY",
            effectiveFrom = "2026-01-01",
            cacheHitMicrosPerMillion = Long.MAX_VALUE,
            cacheMissMicrosPerMillion = Long.MAX_VALUE,
            cacheWriteMicrosPerMillion = Long.MAX_VALUE,
            outputMicrosPerMillion = Long.MAX_VALUE,
            fxRateToCny = "1000000000",
            isCustom = true,
        )
        val gate = BudgetGate(
            store = InMemoryBudgetStore(),
            configProvider = { BudgetGateConfig(BudgetLimits(), PriceCatalog(customRules = listOf(extremeRule), fxDate = "2026-12-31")) },
            dayKeyProvider = { "2026-12-31" },
        )
        val r = runCatching {
            gate.previewEstimate(
                messages = listOf(AgentMessage(AgentRole.USER, "hello world ".repeat(500))),
                tools = emptyList(), model = "m-extreme", providerProfileId = "overflow-host", host = "overflow-host", providerType = "ANTHROPIC",
            )
        }
        val ex = r.exceptionOrNull()
        assertTrue("极端价格计算溢出应抛友好中文 IllegalArgumentException，而不是原始 ${ex?.javaClass?.name}", ex is IllegalArgumentException && ex !is ArithmeticException)
        assertTrue(ex?.message.orEmpty().contains("预算") || ex?.message.orEmpty().contains("价格"))
    }

    @Test
    fun bug10WebFetchTruncatedUtf8BoundaryDoesNotEndWithReplacementChar() {
        val tool = WebFetchTool(OkHttpClient(), enforcePublicAddresses = false)
        val method = WebFetchTool::class.java.declaredMethods.first { it.name == "readLimitedText" }.apply { isAccessible = true }
        val text = "a".repeat(512 * 1024 - 1) + "中"
        val source = Buffer().write(text.toByteArray(Charsets.UTF_8))
        @Suppress("UNCHECKED_CAST")
        val pair = method.invoke(tool, source, Charsets.UTF_8) as Pair<String, Boolean>
        assertTrue("应报告发生字节截断", pair.second)
        assertFalse("UTF-8 多字节字符被拦腰截断时尾部不应产生 U+FFFD 替换符：…${pair.first.takeLast(8)}", pair.first.contains('\uFFFD'))
    }

    @Test
    fun bug10WebFetchDecodesNumericHtmlEntities() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html; charset=utf-8").setBody("<html><body><p>&#65;&#x42;&#20013;</p></body></html>"))
            val tool = WebFetchTool(OkHttpClient(), enforcePublicAddresses = false)
            val out = tool.execute("""{"url":"${server.url("/page")}"}""")
            assertTrue("数字 HTML 实体应被解码为 AB中：$out", out.contains("AB中"))
            assertFalse("不应残留未解码的 &#65;：$out", out.contains("&#65;") || out.contains("&#x42;") || out.contains("&#20013;"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun bug10WebFetchUserAgentReflectsCurrentAppVersion() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/plain").setBody("ok"))
            val tool = WebFetchTool(OkHttpClient(), enforcePublicAddresses = false)
            tool.execute("""{"url":"${server.url("/ua")}"}""")
            val ua = server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("User-Agent").orEmpty()
            assertTrue("User-Agent 应包含当前应用版本 8.6.2 而非写死的 0.1：$ua", ua.contains("8.6.2") && !ua.contains("0.1"))
        } finally {
            server.shutdown()
        }
    }
}

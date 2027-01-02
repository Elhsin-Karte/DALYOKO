package com.example.dalyoko.harness

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceOpenAppLinkHonestyRedTest {

    private fun makeBridge(
        label: String = "测试浏览器App",
        packageName: String = "com.test.app",
        hasLaunchIntent: Boolean = true,
        canResolve: (Intent) -> Boolean,
        launched: MutableList<Intent>,
    ): DeviceBridge {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, "c23-openapp-" + System.nanoTime()).apply { mkdirs() }
        return object : DeviceBridge(
            context,
            launcher = { intent -> launched.add(intent) },
            canResolve = canResolve,
            memoDirProvider = { dir },
        ) {
            override suspend fun resolvePackage(query: String): ResolvedAppInfo = ResolvedAppInfo(
                label = label,
                packageName = packageName,
                launchIntent = if (hasLaunchIntent) {
                    Intent(Intent.ACTION_MAIN).apply { setPackage(packageName) }
                } else {
                    null
                },
            )
        }
    }

    @Test
    fun c23HttpLinkUnresolvableAnywhereDisclosesLinkNotOpenedAndOnlyHomeOpened() = runBlocking {
        val launched = mutableListOf<Intent>()
        val bridge = makeBridge(canResolve = { false }, launched = launched)
        val url = "https://example.com/special-page"
        val out = bridge.openApp("测试浏览器App", url)
        assertTrue("目标应用与系统均无法处理链接时，返回文案必须披露链接未能打开，实际：$out", out.contains("未能打开"))
        assertTrue("返回文案必须包含未打开的原链接 URL，实际：$out", out.contains(url))
        assertTrue("返回文案必须说明只打开了应用首页，实际：$out", out.contains("首页"))
        assertEquals("实际只应启动一次首页 Intent", 1, launched.size)
        assertEquals(Intent.ACTION_MAIN, launched[0].action)
    }

    @Test
    fun c23UnsupportedNonHttpPathSilentlyIgnoredMustDisclose() = runBlocking {
        val launched = mutableListOf<Intent>()
        val bridge = makeBridge(canResolve = { true }, launched = launched)
        val out = bridge.openApp("测试浏览器App", "custompage/123")
        assertTrue("返回文案必须包含被忽略不用的 path 原文，实际：$out", out.contains("custompage/123"))
        assertTrue("返回文案必须说明未使用该 path 参数，实际：$out", out.contains("未使用该 path 参数"))
        assertTrue("返回文案必须说明实际打开的是应用首页，实际：$out", out.contains("首页"))
        assertEquals(1, launched.size)
    }

    @Test
    fun c23NoLaunchEntryErrorAlsoMentionsUnopenedLinkUrl() = runBlocking {
        val launched = mutableListOf<Intent>()
        val bridge = makeBridge(hasLaunchIntent = false, canResolve = { false }, launched = launched)
        val url = "https://example.com/lost"
        try {
            bridge.openApp("测试浏览器App", url)
            fail("无启动入口且链接不可解析时必须抛出 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            val msg = e.message.orEmpty()
            assertTrue("无启动入口错误文案也必须带上未打开的链接 URL，实际：$msg", msg.contains(url))
            assertTrue("无启动入口错误文案必须说明链接未能打开，实际：$msg", msg.contains("未能打开"))
        }
    }

    @Test
    fun c23WorkingLinkFallbackPlainOpenAndXMessagesPositiveControl() = runBlocking {
        val l1 = mutableListOf<Intent>()
        val b1 = makeBridge(canResolve = { true }, launched = l1)
        val o1 = b1.openApp("测试浏览器App", "HTTPS://example.com/a")
        assertTrue("目标应用可解析 http(s) 链接时必须照常报告打开链接，实际：$o1", o1.contains("打开链接") && o1.contains("HTTPS://example.com/a"))
        assertEquals(Intent.ACTION_VIEW, l1.last().action)

        val l2 = mutableListOf<Intent>()
        val b2 = makeBridge(canResolve = { intent -> intent.`package` == null }, launched = l2)
        val o2 = b2.openApp("测试浏览器App", "https://example.com/fb")
        assertTrue("目标应用不可解析但系统可解析时必须照常走系统兜底打开链接，实际：$o2", o2.contains("打开链接") && o2.contains("https://example.com/fb"))

        val l3 = mutableListOf<Intent>()
        val b3 = makeBridge(canResolve = { false }, launched = l3)
        assertEquals("纯打开应用（path=null）成功文案必须保持逐字不变", "已打开 测试浏览器App", b3.openApp("测试浏览器App", null))

        val l4 = mutableListOf<Intent>()
        val b4 = makeBridge(label = "X", packageName = "com.twitter.android", canResolve = { false }, launched = l4)
        val o4 = b4.openApp("X", "messages")
        assertTrue("X 私信 path 深链不可用时必须保留原有 xHint 私信提示，实际：$o4", o4.contains("私信") && o4.contains("首页"))
        assertTrue("X messages 已有专属提示不得再混入未使用 path 参数说明，实际：$o4", !o4.contains("未使用该 path 参数"))
    }
}

package com.example.dalyoko.harness

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgW3TerminalAndGrepRedTest {

    @Test
    fun bug8TimeoutKillsSpawnedBackgroundProcesses() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tag = "agw3hb" + System.currentTimeMillis()
        val dir = File(context.filesDir, "agw3_term_$tag").apply { mkdirs() }
        val ws = WorkspaceFiles(dir)
        val hbName = "heartbeat_$tag.log"
        val hbFile = File(dir, hbName)
        val cmd = "( i=0; while [ \$i -lt 100 ]; do echo x >> '$hbName'; i=\$((i+1)); sleep 0.05; done ) & echo started; sleep 30"
        try {
            val tool = TerminalRunTool(timeoutMillis = 1500L, workspaceProvider = { ws })
            val out = tool.execute("""{"command":${JsonPrimitive(cmd)}}""")
            assertTrue("应触发超时路径：$out", out.contains("timeout"))
            val size1 = if (hbFile.exists()) hbFile.length() else 0L
            delay(800L)
            val size2 = if (hbFile.exists()) hbFile.length() else 0L
            assertTrue("后台循环应在超时前已开始写入（size1=$size1）", size1 > 0L)
            assertEquals("超时强杀 shell 后其派生的后台循环子进程仍在继续写文件（1.5s 前 size=$size1，再过 0.8s 后 size=$size2）", size1, size2)
        } finally {
            runCatching {
                ProcessBuilder("/system/bin/sh", "-c", "pkill -f $tag 2>/dev/null; pkill -f $hbName 2>/dev/null; true").start().waitFor(3, TimeUnit.SECONDS)
            }
            delay(150L)
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug15CatastrophicBacktrackingRegexRejectedOrBoundedPromptly() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = File(context.filesDir, "agw3_grep_" + UUID.randomUUID()).apply { mkdirs() }
        try {
            File(dir, "a.txt").writeText("a".repeat(34) + "b\n", Charsets.UTF_8)
            val ws = WorkspaceFiles(dir)
            val tool = FileGrepTool { ws }
            val args = """{"query":${kotlinx.serialization.json.JsonPrimitive("^(?:.*a){30}\$")},"regex":true,"path":"a.txt"}"""
            val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "redos-red-runner").apply { isDaemon = true } }
            var thrown: Throwable? = null
            var result: String? = null
            val fut = pool.submit(Callable { runBlocking { tool.execute(args) } })
            try {
                result = fut.get(1500, TimeUnit.MILLISECONDS)
            } catch (e: Throwable) {
                thrown = e
            } finally {
                fut.cancel(true)
                pool.shutdownNow()
            }
            if (thrown is TimeoutException || (thrown is java.util.concurrent.ExecutionException && thrown.cause is TimeoutException)) {
                fail("灾难回溯正则在 1.5 秒内未返回，工具线程被卡死（ReDoS）")
            }
            if (thrown is java.util.concurrent.ExecutionException) {
                val cause = thrown.cause
                assertTrue("危险正则拒绝应给出 IllegalArgumentException 中文说明，实际为 $cause", cause is IllegalArgumentException)
                assertTrue(cause?.message.orEmpty().isNotBlank())
            } else {
                assertEquals("非预期执行异常：$thrown", null, thrown)
                assertTrue(result.orEmpty().contains("matches"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}

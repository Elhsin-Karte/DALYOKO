package com.example.dalyoko.harness

import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Test

class AgW3RegexReDoSRedJvmTest {

    @Test
    fun bug15RepeatedWildcardGroupMustNotHangHostJvmRegex1() {
        runReDoSTest("^(?:.*a){30}\$")
    }

    @Test
    fun bug15RepeatedWildcardGroupMustNotHangHostJvmRegex2() {
        runReDoSTest("^(?:.*a){28}\$")
    }

    private fun runReDoSTest(query: String) {
        val dir = File(System.getProperty("java.io.tmpdir"), "ag-w3-redos-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            File(dir, "a.txt").writeText("a".repeat(60) + "b\n", Charsets.UTF_8)
            val ws = WorkspaceFiles(dir)
            val tool = FileGrepTool { ws }
            val args = """{"query":${JsonPrimitive(query)},"regex":true,"path":"a.txt"}"""
            val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "openjdk-redos-test").apply { isDaemon = true } }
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
            val cause = if (thrown is ExecutionException) thrown.cause else thrown
            assertTrue("灾难回溯正则 $query 在 1.5s 内卡死了检索线程（未拦截危险回溯组合）：$cause", cause !is TimeoutException)
            if (cause != null) {
                assertTrue("危险回溯正则拒绝应抛中文 IllegalArgumentException，实际为 $cause", cause is IllegalArgumentException)
            } else {
                assertTrue(result.orEmpty().contains("matches"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}

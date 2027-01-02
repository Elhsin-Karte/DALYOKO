package com.example.dalyoko.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebFetchBoundaryRedTest {
    private fun offlineClient(
        bodyText: String,
        contentType: String,
        calls: MutableList<String>,
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            calls += chain.request().url.toString()
            val rb = bodyText.toByteArray(Charsets.UTF_8).toResponseBody(contentType.toMediaTypeOrNull())
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("offline-stub")
                .header("Content-Type", contentType)
                .body(rb)
                .build()
        }
        .build()

    private fun urlArgs(url: String): String = buildJsonObject { put("url", url) }.toString()

    @Test
    fun c35HtmlEscapedEntitiesAreDecodedOnlyOnceWithoutDoubleDecoding() = runBlocking {
        val html = "<html><body><p>escaped: &amp;lt;div&amp;gt; &amp;amp; &amp;quot; &amp;#39; &amp;#60; &amp;nbsp;</p></body></html>"
        val calls = ArrayList<String>()
        val client = offlineClient(html, "text/html; charset=utf-8", calls)
        val tool = WebFetchTool(client, enforcePublicAddresses = false)
        val out = tool.execute(urlArgs("https://public-docs.example.test/entities"))
        assertEquals("离线桩应恰好被调用一次", 1, calls.size)
        assertTrue(
            "HTML 实体只能单次解码：&amp;lt; 应保留为字面 &lt; 而非被二次解码成 <，实际输出：" + out,
            out.contains("escaped: &lt;div&gt; &amp; &quot; &#39; &#60; &nbsp;"),
        )
        assertFalse("双重转义实体不得被解码还原成标签字符或引号文本：" + out, out.contains("escaped: <div>"))
    }

    @Test
    fun c35InitialUrlWithEmbeddedUserInfoCredentialsRejectedBeforeNetwork() = runBlocking {
        val password = "Sup3rSecretWebPass99"
        val passUrl = "https://alice:" + password + "@public-docs.example.test/intro"
        val userOnlyUrl = "https://alice@public-docs.example.test/intro"
        for (u in listOf(passUrl, userOnlyUrl)) {
            val calls = ArrayList<String>()
            val client = offlineClient("should-never-be-fetched", "text/plain; charset=utf-8", calls)
            val tool = WebFetchTool(client, enforcePublicAddresses = false)
            val r = runCatching { tool.execute(urlArgs(u)) }
            assertTrue("初始 URL 内嵌 userinfo 凭据必须在发起请求前被拒绝（不得成功返回页面）", r.isFailure)
            assertEquals("内嵌凭据 URL 不得进入 OkHttp 请求执行层，实际调用：" + calls.toString(), 0, calls.size)
            val textSurface = if (r.isSuccess) r.getOrDefault("") else r.exceptionOrNull()?.message.orEmpty()
            assertFalse("工具输出或异常消息不得回显明文密码：" + textSurface, textSurface.contains(password))
        }
    }

    @Test
    fun c35SinglePassNormalEntitiesScriptsAndCleanUrlsPositiveControl() = runBlocking {
        val html = "<html><head><style>internalStyleRule</style><script>varInternalScript</script></head><body><p>A &amp; B &lt;tag&gt; &nbsp; &#65;&#x42;&#20013;</p></body></html>"
        val calls = ArrayList<String>()
        val client = offlineClient(html, "text/html; charset=utf-8", calls)
        val tool = WebFetchTool(client, enforcePublicAddresses = false)
        val out = tool.execute(urlArgs("https://public-docs.example.test/page"))
        assertEquals(1, calls.size)
        assertTrue("普通单次实体与数字实体应正常解码：" + out, out.contains("A & B <tag> AB中"))
        assertFalse("script 与 style 块内容仍应剥离：" + out, out.contains("varInternalScript") || out.contains("internalStyleRule"))
        assertTrue("无内嵌凭据的正常 URL 仍应正常抓取并回显 URL 头：" + out, out.contains("URL: https://public-docs.example.test/page"))
    }
}

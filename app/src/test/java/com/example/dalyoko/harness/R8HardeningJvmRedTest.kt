package com.example.dalyoko.harness

import com.example.dalyoko.data.document.DocxCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class R8HardeningJvmRedTest {

    @Test
    fun r8Bug2AlternationOverlapAndEscapedLiteralAndCharClassInnerQuantifierChecks() {
        assertTrue("(a|a)+$ 等价重复分支应判高风险", hasHighBacktrackPattern("(a|a)+$"))
        assertTrue("(a|aa)+$ 前缀重叠分支应判高风险", hasHighBacktrackPattern("(a|aa)+$"))
        assertTrue("(foo|foobar)+$ 前缀包含分支应判高风险", hasHighBacktrackPattern("^(foo|foobar)+$"))

        assertFalse("转义字面量 (\\+)+ 不应误判为嵌套量词", hasHighBacktrackPattern("""(\+)+"""))
        assertFalse("转义字面量 (a\\*)+ 不应误判为嵌套量词", hasHighBacktrackPattern("""(a\*)+"""))
        assertFalse("字符类内字面 [+] 不应误判为嵌套量词", hasHighBacktrackPattern("([+])+"))

        assertFalse("不相交分支 (ab|cd)+$ 正对照仍应放行", hasHighBacktrackPattern("(ab|cd)+$"))
        assertFalse("二字符处即分叉的 (ab|ac)+$ 无公共前缀仍应放行", hasHighBacktrackPattern("(ab|ac)+$"))
        assertTrue("(a+)+$ 危险正对照", hasHighBacktrackPattern("(a+)+$"))
        assertTrue("^(?:.*a){30}$ 危险正对照", hasHighBacktrackPattern("^(?:.*a){30}$"))
    }

    @Test
    fun r8Bug2CharClassLeadingCloseBracketAndNestedClassKeepInClassStateCorrect() {
        val q1 = "[]+(a*)+x]"
        val q2 = "[a&&[^b](c*)+]"
        Regex(q1)
        Regex(q2)
        assertFalse("前导 ] 为字符类字面量，内部 (a*)+ 字符不得被当作正则分组量词", hasHighBacktrackPattern(q1))
        assertFalse("Java 嵌套字符类内层 ] 不得提前结束外层字符类状态", hasHighBacktrackPattern(q2))
    }

    private fun docxZipOf(documentXmlBytes: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(documentXmlBytes)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun prescanForbidden(bytes: ByteArray): Boolean {
        val m = DocxCodec::class.java.declaredMethods.first { it.name == "containsForbiddenDtdTokens" }.apply { isAccessible = true }
        return m.invoke(DocxCodec, bytes) as Boolean
    }

    @Test
    fun r8Bug3CdataAndXmlCommentTokensAreNotFalsePositivesEndToEnd() {
        val cdataXml = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>" +
            "<w:p><w:r><w:t><![CDATA[示例文本 <!DOCTYPE html> 与 <!ENTITY demo>]]></w:t></w:r></w:p>" +
            "<w:p><w:r><w:t>后续正文保留</w:t></w:r></w:p>" +
            "</w:body></w:document>").toByteArray(Charsets.UTF_8)
        val commentXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><!-- 注释里提及 <!DOCTYPE html> 不应拒绝 --><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>注释测试正文</w:t></w:r></w:p></w:body></w:document>".toByteArray(Charsets.UTF_8)

        assertEquals("CDATA 内文本不得被预扫描判为 DTD", false, prescanForbidden(cdataXml))
        assertEquals("XML 注释内文本不得被预扫描判为 DTD", false, prescanForbidden(commentXml))

        val r1 = runCatching { DocxCodec.readToMarkdown(ByteArrayInputStream(docxZipOf(cdataXml))) }
        assertTrue("合法 CDATA 文档 readToMarkdown 不应抛异常，实际=${r1.exceptionOrNull()}", r1.isSuccess)
        assertTrue("正文内容应保留，实际=${r1.getOrNull()}", r1.getOrNull().orEmpty().contains("后续正文保留"))

        val r2 = runCatching { DocxCodec.readToMarkdown(ByteArrayInputStream(docxZipOf(commentXml))) }
        assertTrue("含说明性注释的合法文档不应抛异常，实际=${r2.exceptionOrNull()}", r2.isSuccess)
        assertTrue(r2.getOrNull().orEmpty().contains("注释测试正文"))
    }

    @Test
    fun r8Bug3Utf32AndStandardEncodingsRealDtdDetectedByPreScanAndRejected() {
        val xml = "<?xml version=\"1.0\"?><!DOCTYPE w:document [<!ENTITY x \"y\">]><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>hi</w:t></w:r></w:p></w:body></w:document>"
        val u32le = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00.toByte(), 0x00.toByte()) + xml.toByteArray(Charset.forName("UTF-32LE"))
        val u32be = xml.toByteArray(Charset.forName("UTF-32BE"))
        assertEquals("UTF-32LE BOM DOCTYPE 应被预扫描识别", true, prescanForbidden(u32le))
        assertEquals("UTF-32BE 无 BOM DOCTYPE 应被预扫描识别", true, prescanForbidden(u32be))

        val u8 = xml.toByteArray(Charsets.UTF_8)
        val u16le = xml.toByteArray(Charset.forName("UTF-16LE"))
        assertEquals("UTF-8 DOCTYPE 正对照仍拒绝", true, prescanForbidden(u8))
        assertEquals("UTF-16LE DOCTYPE 正对照仍拒绝", true, prescanForbidden(u16le))

        val clean = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>干净正文</w:t></w:r></w:p></w:body></w:document>".toByteArray(Charsets.UTF_8)
        assertEquals("干净 XML 不误报", false, prescanForbidden(clean))
        val endToEnd = runCatching { DocxCodec.readToMarkdown(ByteArrayInputStream(docxZipOf(u8))) }
        assertTrue("含真实 DOCTYPE 的 docx 端到端仍抛 IllegalArgumentException", endToEnd.exceptionOrNull() is IllegalArgumentException)
        val cleanRead = runCatching { DocxCodec.readToMarkdown(ByteArrayInputStream(docxZipOf(clean))) }
        assertTrue(cleanRead.isSuccess && cleanRead.getOrNull().orEmpty().contains("干净正文"))
    }

    @Test
    fun lowSpillSuggestedNamesUniqueForSharedPrefixesAndBlankIdsAndSanitizeToolName() = runBlocking {
        val names = mutableListOf<String>()
        val hook = ToolOutputSpillHook(thresholdChars = 10, inlineBudgetChars = 40) { suggested, _ ->
            names.add(suggested)
            "dir/$suggested"
        }
        val longA = "a".repeat(32) + "_FIRST_SUFFIX"
        val longB = "a".repeat(32) + "_SECOND_SUFFIX"
        val specNormal = ToolSpec("files_read", "d", """{"type":"object"}""", ToolRisk.READ_ONLY)
        val specBad = ToolSpec("read_file", "d", """{"type":"object"}""", ToolRisk.READ_ONLY)
        val payload = "0123456789".repeat(20)
        hook.afterTool(ToolCall(longA, "files_read", "{}"), specNormal, payload, false, 1L)
        hook.afterTool(ToolCall(longB, "files_read", "{}"), specNormal, payload, false, 1L)
        hook.afterTool(ToolCall("", "files_read", "{}"), specBad, payload, false, 1L)
        hook.afterTool(ToolCall("!!!", "files_read", "{}"), specBad, payload, false, 1L)
        assertEquals("4 次调用应记录 4 个文件名", 4, names.size)
        assertEquals("不同 call.id 的溢出文件名不得互相覆盖（4 次调用需 4 个不同名）", 4, names.toSet().size)
        for (n in names) {
            assertFalse("溢出文件名不得含路径分隔符或 ..：$n", n.contains('/') || n.contains('\\') || n.contains(".."))
        }
        Unit
    }

    private suspend fun runWithHook(hook: AgentHook, toolBody: String): List<AgentMessage> {
        var step = 0
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                step++
                return when (step) {
                    1 -> ModelResponse(content = "", toolCalls = listOf(ToolCall("c-trunc", "demo_tool", "{}")))
                    else -> ModelResponse(content = "完成")
                }
            }
        }
        val tool = object : Tool {
            override val spec = ToolSpec("demo_tool", "demo", """{"type":"object"}""", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String = toolBody
        }
        val emitted = mutableListOf<AgentMessage>()
        AgentEngine(provider, ToolRegistry(listOf(tool)), ApprovalHandler { _, _ -> true }, hooks = listOf(hook))
            .run(listOf(AgentMessage(AgentRole.USER, "go")), onMessage = { emitted += it })
        return emitted.filter { it.role == AgentRole.TOOL }
    }

    @Test
    fun lowToolTruncatedNotSetForRedactOrReformatHooks() = runBlocking {
        val toolBody = "PREFIX_SECRET_TOKEN_1234567890_BODY"
        val redactHook = object : AgentHook {
            override suspend fun afterTool(call: ToolCall, spec: ToolSpec, result: String, isError: Boolean, durationMs: Long): String? =
                "<REDACTED>"
        }
        val t1 = runWithHook(redactHook, toolBody).single()
        assertTrue("脱敏替换（非截断）不应把 toolTruncated 标为 true，实际=${t1.toolTruncated}", t1.toolTruncated != true)
        assertEquals("<REDACTED>", t1.content)

        val formatHook = object : AgentHook {
            override suspend fun afterTool(call: ToolCall, spec: ToolSpec, result: String, isError: Boolean, durationMs: Long): String? =
                "格式化包装：$result"
        }
        val t2 = runWithHook(formatHook, toolBody).single()
        assertTrue("格式包装（非截断）不应把 toolTruncated 标为 true，实际=${t2.toolTruncated}", t2.toolTruncated != true)
    }

    @Test
    fun lowToolTruncatedTrueForRealSpillControl() = runBlocking {
        val spill = ToolOutputSpillHook(thresholdChars = 100, inlineBudgetChars = 40) { name, _ -> "spill/$name" }
        val msgs = runWithHook(spill, "0123456789".repeat(50))
        assertEquals(true, msgs.single().toolTruncated)
    }
}

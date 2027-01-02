package com.example.dalyoko.ui.chat

import com.example.dalyoko.harness.trial.TrialFormatChecks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class V8BatchParserFormatRedTest {
    private val lf = 10.toChar()

    @Test
    fun c28JsonAndMarkdownExtensionsInferCanonicalFormatAndStrictChecks() {
        val jPipe = V8BatchParser.parse("config.json |  | key")
        assertEquals("JSON 扩展名在留空格式列时应推断为 JSON 而非 TXT", "JSON", jPipe?.format)
        assertEquals(listOf("key"), jPipe?.requiredSubstrings)

        val jSpace = V8BatchParser.parse("config.json 关键词")
        assertEquals("JSON", jSpace?.format)
        assertEquals(listOf("关键词"), jSpace?.requiredSubstrings)

        val mdDoc = V8BatchParser.parse("guide.markdown")
        assertEquals(".markdown 扩展名应与 .md 一样推断为 MD 格式", "MD", mdDoc?.format)

        assertFalse(
            "推断出的 JSON 格式必须触发真正的 JSON 语法校验而不是纯文本检查",
            TrialFormatChecks.verifyNonPdf(jPipe!!.format, "{ not valid json".toByteArray(Charsets.UTF_8)).first,
        )
        val unclosedMd = "```kotlin" + lf + "val x = 1"
        assertFalse(
            "推断出的 MD 格式必须触发围栏闭合检查",
            TrialFormatChecks.verifyNonPdf(mdDoc!!.format, unclosedMd.toByteArray(Charsets.UTF_8)).first,
        )
    }

    @Test
    fun c28ExplicitMarkdownAliasNormalizedAndUnknownFormatRejectedInsteadOfPlainTextFallback() {
        val aliasPipe = V8BatchParser.parse("report.md | Markdown | 催化剂")
        assertEquals("用户写全词 Markdown 作为显式格式时应归一为 MD 而非 MARKDOWN", "MD", aliasPipe?.format)
        assertEquals(listOf("催化剂"), aliasPipe?.requiredSubstrings)
        assertFalse(
            "归一后的 MD 格式必须真的检查围栏闭合，不能退化为纯文本通过",
            TrialFormatChecks.verifyNonPdf(aliasPipe!!.format, ("~~~" + lf + "unclosed").toByteArray(Charsets.UTF_8)).first,
        )

        val spaceAlias = V8BatchParser.parse("report.md markdown 催化剂")
        assertEquals("MD", spaceAlias?.format)
        assertEquals("空格语法里识别为格式别名的 token 不应被误当成内容关键词", listOf("催化剂"), spaceAlias?.requiredSubstrings)

        assertNull("显式格式列写无法识别的格式时必须拒绝该行，不能存成 FOO 退化为纯文本检查", V8BatchParser.parse("report.md | FOO | k"))
        assertNull("拼写错误的显式格式 MARKDOW 同样必须拒绝", V8BatchParser.parse("notes.md | MARKDOW | k"))
    }

    @Test
    fun c28CanonicalFormatsPipeAndSpaceAndKeywordsPositiveControl() {
        val s1 = V8BatchParser.parse("report.md | MD | 催化剂,转化率")!!
        assertEquals("report.md", s1.relativePath)
        assertEquals("report.md", s1.label)
        assertEquals("MD", s1.format)
        assertEquals(listOf("催化剂", "转化率"), s1.requiredSubstrings)

        val s2 = V8BatchParser.parse("data/summary.csv | csv |")!!
        assertEquals("summary.csv", s2.label)
        assertEquals("CSV", s2.format)
        assertEquals(emptyList<String>(), s2.requiredSubstrings)

        val s3 = V8BatchParser.parse("doc.pdf PDF 摘要")!!
        assertEquals("PDF", s3.format)
        assertEquals(listOf("摘要"), s3.requiredSubstrings)

        assertNull(V8BatchParser.parse(""))
        assertNull(V8BatchParser.parse("   "))
    }
}

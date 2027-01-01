package com.example.dalyoko.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillFrontmatterBoundaryRedTest {
    private val bs = 92.toChar()
    private val q = 34.toChar()
    private val sq = 39.toChar()
    private val cr = 13.toChar()
    private val lf = 10.toChar()
    private val bom = 65279.toChar()

    @Test
    fun c20IndentedDashSeparatorInsideBlockScalarDoesNotCloseFrontmatter() {
        val md = listOf(
            "---",
            "description: >-",
            "  第一段说明",
            "  ---",
            "  第二段说明",
            "name: demo-skill",
            "---",
            "真正的正文第一行",
            "正文第二行",
        ).joinToString(lf.toString())
        val parsed = SkillFrontmatter.parse(md)
        assertEquals("demo-skill", parsed.name)
        assertEquals("第一段说明 --- 第二段说明", parsed.description)
        assertEquals("真正的正文第一行${lf}正文第二行", parsed.body)
        assertFalse(parsed.body.contains("name:"))
    }

    @Test
    fun c20LiteralBlockScalarPreservesLineBreaksUnlikeFoldedBlock() {
        val md1 = listOf(
            "---",
            "name: lit-skill",
            "description: |-",
            "  第一项约束",
            "  第二项约束",
            "  第三项约束",
            "---",
            "正文内容",
        ).joinToString(lf.toString())
        val p1 = SkillFrontmatter.parse(md1)
        assertEquals("第一项约束${lf}第二项约束${lf}第三项约束", p1.description)

        val md2 = listOf(
            "---",
            "description: |",
            "  alpha",
            "  beta",
            "---",
            "body",
        ).joinToString(lf.toString())
        assertEquals("alpha${lf}beta", SkillFrontmatter.parse(md2).description)
        assertEquals("lit-skill", p1.name)
        assertEquals("正文内容", p1.body)
    }

    @Test
    fun c20QuotedValuesUnescapeEscapedQuotesAndBackslashes() {
        val yamlDq = q.toString() + "用于计算 " + bs + q + "N4" + bs + q + " 构型与路径 " + bs + bs + "chem" + q
        val yamlSq = sq.toString() + "it" + sq + sq + "s fine" + sq
        val md = listOf(
            "---",
            "name: quote-skill",
            "description: $yamlDq",
            "extra: $yamlSq",
            "---",
            "正文",
        ).joinToString(lf.toString())
        val pDq = SkillFrontmatter.parse(md)
        assertEquals("用于计算 ${q}N4${q} 构型与路径 ${bs}chem", pDq.description)

        val mdSq = listOf("---", "description: $yamlSq", "---", "body").joinToString(lf.toString())
        assertEquals("it's fine", SkillFrontmatter.parse(mdSq).description)
    }

    @Test
    fun c20StandardQuotesFoldedBlockAndPlainBodyPositiveControl() {
        val raw = bom + "---${cr}${lf}name: ${q}demo-skill${q}${cr}${lf}description: >-${cr}${lf}  第一行说明${cr}${lf}  第二行说明${cr}${lf}other: x${cr}${lf}---${cr}${lf}正文第一行${cr}${lf}正文第二行${cr}${lf}"
        val parsed = SkillFrontmatter.parse(raw)
        assertEquals("demo-skill", parsed.name)
        assertEquals("第一行说明 第二行说明", parsed.description)
        assertEquals("正文第一行${lf}正文第二行", parsed.body)

        val quoted = SkillFrontmatter.parse("---${lf}name: ${sq}a${sq}${lf}description: ${q}包含: 冒号${q}${lf}---${lf}body")
        assertEquals("a", quoted.name)
        assertEquals("包含: 冒号", quoted.description)
        assertEquals("body", quoted.body)

        val none = SkillFrontmatter.parse("直接就是正文")
        assertNull(none.name)
        assertNull(none.description)
        assertEquals("直接就是正文", none.body)

        val unclosed = SkillFrontmatter.parse("---${lf}name: x${lf}没有结束线")
        assertNull(unclosed.name)
        assertTrue(unclosed.body.startsWith("---"))
    }
}

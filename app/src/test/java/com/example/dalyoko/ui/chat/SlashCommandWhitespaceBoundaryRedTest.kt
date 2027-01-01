package com.example.dalyoko.ui.chat

import com.example.dalyoko.harness.SkillMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashCommandWhitespaceBoundaryRedTest {
    private val cr = 13.toChar()
    private val lf = 10.toChar()
    private val tab = 9.toChar()
    private val fw = 12288.toChar()
    private val q = 34.toChar()

    @Test
    fun c21CrlfNewlineAfterSlashCommandSeparatesCommandFromArgs() {
        val parsed = SlashCommandCatalog.parse("/compact${cr}${lf}请保留 N4 参数")
        assertNotNull("CRLF after slash command must still parse command name, got null", parsed)
        assertEquals("compact", parsed!!.first.name)
        assertEquals("请保留 N4 参数", parsed.second)

        val loneCr = SlashCommandCatalog.parse("/plan${cr}下一步安排")
        assertNotNull(loneCr)
        assertEquals("plan", loneCr!!.first.name)
        assertEquals("下一步安排", loneCr.second)
    }

    @Test
    fun c21TabSeparatedSlashCommandArgumentsAreParsed() {
        val parsed = SlashCommandCatalog.parse("/compact${tab}focus on N4")
        assertNotNull("TAB after slash command must separate command name, got null", parsed)
        assertEquals("compact", parsed!!.first.name)
        assertEquals("focus on N4", parsed.second)

        val multiTab = SlashCommandCatalog.parse("/permission${tab}${tab}auto")
        assertNotNull(multiTab)
        assertEquals("permission", multiTab!!.first.name)
        assertEquals("auto", multiTab.second)
    }

    @Test
    fun c21IdeographicFullWidthSpaceAndSkillCommandSeparatorsWork() {
        val parsed = SlashCommandCatalog.parse("/permission${fw}ask")
        assertNotNull("ideographic full-width space U+3000 must separate command name, got null", parsed)
        assertEquals("permission", parsed!!.first.name)
        assertEquals("ask", parsed.second)

        val skills = listOf(SkillMeta("chem-lab", "化学实验"))
        val skillParsed = SlashCommandCatalog.parse("/chem-lab${tab}汇总数据", skills)
        assertNotNull(skillParsed)
        assertEquals("chem-lab", skillParsed!!.first.skillName)
        assertEquals("汇总数据", skillParsed.second)

        val skillFw = SlashCommandCatalog.parse("/chem-lab${fw}第二步", skills)
        assertNotNull(skillFw)
        assertEquals("第二步", skillFw!!.second)
    }

    @Test
    fun c21StandardSpaceCommandsAndCatalogBehaviorPositiveControl() {
        assertEquals(SlashCommandCatalog.all.size, SlashCommandCatalog.matching("/").size)
        assertTrue(SlashCommandCatalog.matching("/compact focus on N4").isEmpty())
        assertTrue(SlashCommandCatalog.matching("/compact${lf}next").isEmpty())
        assertNull(SlashCommandCatalog.parse("普通消息 /compact"))
        assertNull(SlashCommandCatalog.parse("/unknown"))
        assertNull(SlashCommandCatalog.parse("/"))

        val (compact, focus) = SlashCommandCatalog.parse("  /compact  只保留 N4 参数  ")!!
        assertEquals("compact", compact.name)
        assertEquals("只保留 N4 参数", focus)

        val (perm, preset) = SlashCommandCatalog.parse("/permission auto")!!
        assertEquals("permission", perm.name)
        assertEquals("auto", preset)

        val skills = listOf(SkillMeta("chem-lab", "化学实验助手"), SkillMeta("compact", "同名技能"))
        val (cmd, args) = SlashCommandCatalog.parse("/CHEM-LAB  汇总结果", skills)!!
        assertEquals("chem-lab", cmd.skillName)
        assertEquals("汇总结果", args)

        assertEquals(
            "<skill name=" + q + "chem-lab" + q + ">" + lf + "步骤" + lf + "</skill>",
            SlashCommandCatalog.expandSkillUserPrompt("chem-lab", "步骤", ""),
        )
    }
}

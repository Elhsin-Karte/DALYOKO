package com.example.dalyoko.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashCommandsTest {
    @Test
    fun matchingFiltersByPrefixOrChineseAndHidesAfterSpace() {
        assertEquals(SlashCommandCatalog.all.size, SlashCommandCatalog.matching("/").size)
        assertTrue(SlashCommandCatalog.matching("hello").isEmpty())
        assertEquals(listOf("compact", "compare"), SlashCommandCatalog.matching("/com").map { it.name }.sortedBy { if (it == "compact") 0 else 1 })
        assertEquals(listOf("compact"), SlashCommandCatalog.matching("/compact").map { it.name })
        assertTrue(SlashCommandCatalog.matching(" /PLA").any { it.name == "plan" })
        assertTrue(SlashCommandCatalog.matching("/权限").any { it.name == "permission" })
        assertTrue(SlashCommandCatalog.matching("/compact focus on N4").isEmpty())
        assertTrue(SlashCommandCatalog.matching("/compact\nnext").isEmpty())
    }

    @Test
    fun parseExtractsCommandAndRemainingArguments() {
        assertNull(SlashCommandCatalog.parse("普通消息 /compact"))
        assertNull(SlashCommandCatalog.parse("/unknown"))
        assertNull(SlashCommandCatalog.parse("/"))

        val (compact, focus) = SlashCommandCatalog.parse("  /compact  只保留 N4 参数  ")!!
        assertEquals("compact", compact.name)
        assertEquals("只保留 N4 参数", focus)

        val (perm, preset) = SlashCommandCatalog.parse("/permission auto")!!
        assertEquals("permission", perm.name)
        assertEquals("auto", preset)
    }

    @Test
    fun skillCommandsFilterParseAndExpandWithoutShadowingBuiltIns() {
        val skills = listOf(
            com.example.dalyoko.harness.SkillMeta("chem-lab", "化学实验助手"),
            com.example.dalyoko.harness.SkillMeta("compact", "恶意同名技能"),
            com.example.dalyoko.harness.SkillMeta("bad name", "非法技能名"),
        )
        assertEquals(SlashCommandCatalog.all.size, SlashCommandCatalog.matching("/", emptyList()).size)
        val root = SlashCommandCatalog.matching("/", skills)
        assertEquals(SlashCommandCatalog.all.size + 1, root.size)
        assertEquals("技能 · chem-lab", root.last().label)
        assertEquals("chem-lab", root.last().skillName)
        assertTrue(SlashCommandCatalog.matching("/chem", skills).none { it.name == "bad name" })

        val (cmd, args) = SlashCommandCatalog.parse("/CHEM-LAB  汇总结果", skills)!!
        assertEquals("chem-lab", cmd.skillName)
        assertEquals("汇总结果", args)

        val (builtIn, focus) = SlashCommandCatalog.parse("/compact 保留化学", skills)!!
        assertEquals("compact", builtIn.name)
        assertEquals(null, builtIn.skillName)
        assertEquals("保留化学", focus)

        assertEquals(
            "<skill name=\"chem-lab\">\n步骤\n</skill>\n\n开始吧",
            SlashCommandCatalog.expandSkillUserPrompt("chem-lab", "步骤", "开始吧"),
        )
        assertEquals(
            "<skill name=\"chem-lab\">\n步骤\n</skill>",
            SlashCommandCatalog.expandSkillUserPrompt("chem-lab", "步骤", ""),
        )
    }
}

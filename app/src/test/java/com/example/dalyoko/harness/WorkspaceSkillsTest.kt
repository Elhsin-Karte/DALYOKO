package com.example.dalyoko.harness

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceSkillsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun skills(dirName: String = "ws"): Pair<WorkspaceFiles, WorkspaceSkills> {
        val ws = WorkspaceFiles(File(tempFolder.root, dirName))
        return ws to WorkspaceSkills { ws }
    }

    @Test
    fun frontmatterParsesQuotesFoldedAndCrlfBom() {
        val raw = "\uFEFF---\r\nname: \"demo-skill\"\r\ndescription: >-\r\n  第一行说明\r\n  第二行说明\r\nother: x\r\n---\r\n正文第一行\r\n正文第二行\r\n"
        val parsed = SkillFrontmatter.parse(raw)
        assertEquals("demo-skill", parsed.name)
        assertEquals("第一行说明 第二行说明", parsed.description)
        assertEquals("正文第一行\n正文第二行", parsed.body)

        val quoted = SkillFrontmatter.parse("---\nname: 'a'\ndescription: \"包含: 冒号\"\n---\nbody")
        assertEquals("a", quoted.name)
        assertEquals("包含: 冒号", quoted.description)
        assertEquals("body", quoted.body)

        val none = SkillFrontmatter.parse("直接就是正文")
        assertEquals(null, none.name)
        assertEquals("直接就是正文", none.body)
    }

    @Test
    fun listSkillsLimitsToTwentySortsAndValidatesDirectories() = runBlocking {
        val (ws, skills) = skills()
        for (i in 0 until 25) {
            ws.writeText("skills/s" + i.toString().padStart(2, '0') + "/SKILL.md", "---\ndescription: 技能 $i\n---\nbody")
        }
        ws.writeText("skills/bad name/SKILL.md", "---\n---\nbody")
        ws.writeText("skills/.hidden/SKILL.md", "---\n---\nbody")
        ws.writeText("skills/${"a".repeat(41)}/SKILL.md", "---\n---\nbody")
        ws.writeText("skills/no-skill-file/readme.txt", "not a skill")
        ws.writeText("skills/a2-long/SKILL.md", "---\ndescription: " + "长".repeat(200) + "\n---\nbody")
        ws.writeText("skills/a1-fm/SKILL.md", "---\nname: other-name\ndescription: 目录名优先\n---\nbody")

        val listed = skills.listSkills()
        assertEquals(20, listed.size)
        assertEquals(listed.map { it.name }.sorted(), listed.map { it.name })
        assertTrue(listed.none { it.name == "bad name" || it.name == ".hidden" })
        val fm = listed.first { it.name == "a1-fm" }
        assertEquals("目录名优先", fm.description)
        val long = listed.first { it.name == "a2-long" }
        assertTrue(long.description.length <= 160)
    }

    @Test
    fun loadSkillBodyTruncatesAndSkillReadRejectsBadNames() = runBlocking {
        val (ws, skills) = skills()
        ws.writeText("skills/long/SKILL.md", "---\n---\n" + "x".repeat(15_000))
        assertEquals(12_000, skills.loadSkillBody("long").length)

        val tool = SkillReadTool(skills)
        assertEquals(ToolRisk.READ_ONLY, tool.spec.risk)
        assertEquals("SkillReadTool", tool.javaClass.simpleName)
        assertEquals("skill_read", tool.spec.name)
        for (bad in listOf("../evil", "a/b", "", "a b")) {
            val failed = runCatching { tool.execute("""{"name":"$bad"}""") }.isFailure
            assertTrue("Expected rejection for $bad", failed)
        }
    }

    @Test
    fun buildTaskContextSectionCombinesAgentsAndSkillsAndEmptyIsBlank() = runBlocking {
        val (emptyWs, emptySkills) = skills("empty")
        assertEquals("", emptySkills.buildTaskContextSection())
        assertTrue(emptyWs.root.exists())

        val (ws, skills) = skills("full")
        ws.writeText("AGENTS.md", "仓库规则：保持离线测试")
        ws.writeText("skills/demo/SKILL.md", "---\ndescription: 演示技能\n---\n技能正文")
        val section = skills.buildTaskContextSection()
        assertTrue(section.contains("<workspace-agents-md>"))
        assertTrue(section.contains("仓库规则：保持离线测试"))
        assertTrue(section.contains("<available-skills>"))
        assertTrue(section.contains("- demo: 演示技能"))
        assertFalse(section.contains("skill_read 工具传入 name") == false)
    }
}

package com.example.dalyoko.ui.chat

import com.example.dalyoko.extension.EXTENSION_COMMAND_REGEX
import com.example.dalyoko.extension.ExtensionItem
import com.example.dalyoko.harness.SkillMeta

data class SlashCommand(
    val name: String,
    val label: String,
    val description: String,
    val skillName: String? = null,
    val extensionId: String? = null,
) {
    val fullTrigger: String get() = "/$name"
}

object SlashCommandCatalog {
    val all: List<SlashCommand> = listOf(
        SlashCommand("compact", "压缩上下文", "把当前分支摘要成独立检查点分支，旧分支完整保留可切回"),
        SlashCommand("plan", "切换计划模式", "开启/退出只读计划模式（Plan Mode），先出方案再改文件"),
        SlashCommand("permission", "权限档位", "打开权限档位选择，或输入 /permission ask|auto|plan 直接切换"),
        SlashCommand("todo", "整理任务清单", "让模型基于当前进展用 todo_write 更新结构化任务计划"),
        SlashCommand("branch", "分支树", "查看当前会话的多分支结构并切换叶子分支"),
        SlashCommand("compare", "分支对比", "并排比较两条分支的 Token、行级差异并一键切换"),
        SlashCommand("export", "导出 Markdown", "将当前分支导出为 .md 文件（自动折叠思考过程）"),
        SlashCommand("demo", "离线演示模式", "开关免 API Key 的本地离线演示回复"),
        SlashCommand("clear", "新对话", "回到全新会话"),
        SlashCommand("help", "命令帮助", "查看所有内置 Slash 命令与快捷键说明"),
    )

    private val builtInNames: Set<String> = all.map { it.name }.toSet()

    private fun skillCommands(skills: List<SkillMeta>): List<SlashCommand> =
        skills.asSequence()
            .filter { it.name !in builtInNames && it.skillNameSafe() }
            .distinctBy { it.name.lowercase() }
            .map { skill ->
                SlashCommand(
                    name = skill.name,
                    label = "技能 · ${skill.name}",
                    description = skill.description.ifBlank { "执行本地技能 ${skill.name}" },
                    skillName = skill.name,
                )
            }
            .toList()

    private fun extensionCommands(extensions: List<ExtensionItem>, skills: List<SkillMeta>): List<SlashCommand> {
        val occupied = (builtInNames + skills.map { it.name }).mapTo(hashSetOf()) { it.lowercase() }
        return extensions.asSequence()
            .filter { it.kind == "prompt" && it.hostSupported }
            .filter { EXTENSION_COMMAND_REGEX.matches(it.command) && it.command.length <= 40 }
            .filter { it.command.lowercase() !in occupied }
            .distinctBy { it.command.lowercase() }
            .map { item ->
                SlashCommand(
                    name = item.command,
                    label = "扩展模板 · ${item.title}",
                    description = item.description.ifBlank { "使用扩展中心文字模板 /${item.command}" },
                    extensionId = item.id,
                )
            }
            .toList()
    }

    private fun SkillMeta.skillNameSafe(): Boolean =
        com.example.dalyoko.harness.WorkspaceSkills.SKILL_NAME_REGEX.matches(name)

    fun matching(draft: String, skills: List<SkillMeta> = emptyList(), extensions: List<ExtensionItem> = emptyList()): List<SlashCommand> {
        val trimmed = draft.trimStart()
        if (!trimmed.startsWith("/")) return emptyList()
        val token = trimmed.removePrefix("/")
        if ('\n' in token || ' ' in token || '\t' in token) return emptyList()
        val extCmds = extensionCommands(extensions, skills)
        if (token.isEmpty()) return all + skillCommands(skills) + extCmds
        val query = token.lowercase()
        return (all.filter {
            it.name.startsWith(query) || it.label.contains(query)
        } + skillCommands(skills).filter {
            it.name.lowercase().startsWith(query) || it.label.lowercase().contains(query)
        } + extCmds.filter {
            it.name.lowercase().startsWith(query) || it.label.lowercase().contains(query)
        }).sortedByDescending { it.name.startsWith(query) }
    }

    fun parse(input: String, skills: List<SkillMeta> = emptyList(), extensions: List<ExtensionItem> = emptyList()): Pair<SlashCommand, String>? {
        val trimmed = input.trim()
        if (!trimmed.startsWith("/")) return null
        val rest = trimmed.removePrefix("/")
        val rawName = rest.substringBefore(' ').substringBefore('\n')
        val name = rawName.lowercase()
        if (name.isBlank()) return null
        val builtIn = all.firstOrNull { it.name == name }
        if (builtIn != null) {
            val args = rest.substring(rawName.length).trim()
            return builtIn to args
        }
        val skill = skillCommands(skills).firstOrNull { it.name.lowercase() == name }
        if (skill != null) {
            val args = rest.substring(rawName.length).trim()
            return skill to args
        }
        val ext = extensionCommands(extensions, skills).firstOrNull { it.name.lowercase() == name } ?: return null
        val args = rest.substring(rawName.length).trim()
        return ext to args
    }

    fun expandSkillUserPrompt(name: String, body: String, args: String): String =
        "<skill name=\"$name\">\n$body\n</skill>" + if (args.isNotBlank()) "\n\n$args" else ""
}

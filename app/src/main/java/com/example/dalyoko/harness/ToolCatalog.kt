package com.example.dalyoko.harness

object ToolCatalog {
    val tools: List<Tool> by lazy {
        listOf(
            DemoTool(),
            TodoWriteTool(),
            WebFetchTool(),
            FileListTool(),
            FileReadTool(),
            FileGlobTool(),
            FileGrepTool(),
            FileReadRangeTool(),
            FileWriteTool(),
            FileEditTool(),
            FileExportTool(),
            ExitPlanModeTool(),
            TerminalRunTool(),
            DeviceOpenUrlTool(),
            DeviceShareTextTool(),
            DeviceOpenAppTool(),
            DeviceSetReminderTool(),
            DeviceSaveNoteTool(),
            DeviceComposeMessageTool(),
            DeviceDialTool(),
            DeviceComposeSmsTool(),
            AskUserQuestionTool(),
            SkillReadTool(),
        )
    }

    /**
     * Tools that stay disabled until the user explicitly enables them in Settings.
     *
     * `SettingsStore` applies this set on every read (so fresh installs and upgraded
     * legacy preferences both start with terminal disabled) and records an explicit
     * enable separately; only toggling the switch on clears the default.
     */
    val defaultDisabledTools: Set<String> = setOf(TerminalRunTool.TOOL_NAME)

    fun enabledTools(disabledTools: Set<String>): List<Tool> =
        tools.filterNot { it.spec.name in disabledTools }
}

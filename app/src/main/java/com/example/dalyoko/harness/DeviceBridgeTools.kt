package com.example.dalyoko.harness

import com.example.dalyoko.AppContextHolder

class DeviceOpenAppTool(
    private val bridgeProvider: () -> DeviceBridge = { DeviceBridge(AppContextHolder.require()) },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "在手机上打开指定应用（支持中文名、常用别名或包名，如 哔哩哔哩/b站、微信、X/twitter）。可选 path 打开 http(s) 链接或 X 私信页。",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "app": {"type": "string", "description": "应用名称、别名或包名，如 bilibili、哔哩哔哩、微信、X"},
                "path": {"type": "string", "description": "可选：完整 http(s) 链接，或填 messages 打开 X 私信/聊天页；缺省打开首页"}
              },
              "required": ["app"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.DEVICE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val req = DeviceActionPlanner.parseOpenApp(argumentsJson)
        return bridgeProvider().openApp(req.app, req.path)
    }

    companion object { const val TOOL_NAME = "device_open_app" }
}

class DeviceSetReminderTool(
    private val bridgeProvider: () -> DeviceBridge = { DeviceBridge(AppContextHolder.require()) },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "设置手机提醒：默认调用系统时钟闹钟（到点响铃），也可选择日历日程。时间采用 24 小时制。",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "hour": {"type": "integer", "minimum": 0, "maximum": 23, "description": "24 小时制小时，如下午 2 点传 14"},
                "minute": {"type": "integer", "minimum": 0, "maximum": 59, "description": "分钟，默认 0"},
                "message": {"type": "string", "description": "提醒内容，如 去医院看医生"},
                "dayOffset": {"type": "integer", "minimum": 0, "maximum": 30, "description": "0 表示今天、1 表示明天；省略表示自动（若今天该时刻已过则定到明天）"},
                "method": {"type": "string", "enum": ["alarm", "calendar"], "description": "alarm 系统闹钟（默认），calendar 日历日程"}
              },
              "required": ["hour", "message"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.DEVICE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val req = DeviceActionPlanner.parseReminder(argumentsJson)
        return bridgeProvider().setReminder(req)
    }

    companion object { const val TOOL_NAME = "device_set_reminder" }
}

class DeviceSaveNoteTool(
    private val bridgeProvider: () -> DeviceBridge = { DeviceBridge(AppContextHolder.require()) },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "把一段文字保存为备忘录/笔记：本地留存备份并复制正文到剪贴板，同时打开备忘录应用或系统选择面板让用户确认存入（如把《滕王阁序》存进备忘录）。",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "title": {"type": "string", "description": "笔记标题，如 滕王阁序，默认 未命名笔记"},
                "content": {"type": "string", "description": "要保存的完整正文内容（必填）"},
                "targetApp": {"type": "string", "description": "可选：指定某个备忘录/笔记应用名称或包名；缺省让用户在系统面板选择"}
              },
              "required": ["content"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.DEVICE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val req = DeviceActionPlanner.parseSaveNote(argumentsJson)
        return bridgeProvider().saveNote(req, openExternal = true).message
    }

    companion object { const val TOOL_NAME = "device_save_note" }
}

class DeviceComposeMessageTool(
    private val bridgeProvider: () -> DeviceBridge = { DeviceBridge(AppContextHolder.require()) },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "辅助给微信/QQ 等联系人发消息：把文案带到目标应用的「选择联系人」页（或复制后打开应用首页），由用户亲手选联系人并确认发送。绝不声称已自动代发给某人。",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "app": {"type": "string", "description": "目标社交应用，如 微信、QQ"},
                "text": {"type": "string", "description": "要发送的消息文案"},
                "recipient": {"type": "string", "description": "联系人备注名（仅作提示，如 Allen；应用不支持自动选中该好友）"},
                "mode": {"type": "string", "enum": ["share", "copy_open"], "description": "share 默认：直达应用联系人选择页；copy_open：复制文案并打开应用首页"}
              },
              "required": ["app", "text"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.DEVICE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val req = DeviceActionPlanner.parseComposeMessage(argumentsJson)
        return bridgeProvider().composeMessage(req)
    }

    companion object { const val TOOL_NAME = "device_compose_message" }
}

class DeviceDialTool(
    private val bridgeProvider: () -> DeviceBridge = { DeviceBridge(AppContextHolder.require()) },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "打开系统拨号界面并填入电话号码（ACTION_DIAL），只填号绝不自动拨打，由用户亲手点拨号键。",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "number": {"type": "string", "description": "电话号码，支持数字、前导 + 和分隔空格/短横线，如 13800138000"}
              },
              "required": ["number"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.DEVICE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val req = DeviceActionPlanner.parseDial(argumentsJson)
        return bridgeProvider().openDial(req.cleanNumber)
    }

    companion object { const val TOOL_NAME = "device_dial" }
}

class DeviceComposeSmsTool(
    private val bridgeProvider: () -> DeviceBridge = { DeviceBridge(AppContextHolder.require()) },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "短信代写与预填：把写好的短信内容填入系统短信 App 的发送页（可选收件人号码），文案同时复制到剪贴板；绝不自动发送，由用户点发送。",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "text": {"type": "string", "description": "代写好的短信正文"},
                "number": {"type": "string", "description": "可选收件人手机号；不填则打开短信新消息页由用户自己填收件人"}
              },
              "required": ["text"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.DEVICE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val req = DeviceActionPlanner.parseSmsDraft(argumentsJson)
        return bridgeProvider().composeSms(req)
    }

    companion object { const val TOOL_NAME = "device_compose_sms" }
}

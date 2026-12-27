package com.example.dalyoko.harness

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceActionPlannerTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun aliasesAndLabelMatchingResolveCommonApps() {
        assertEquals("tv.danmaku.bili", DeviceActionPlanner.aliasPackage("bilibili"))
        assertEquals("tv.danmaku.bili", DeviceActionPlanner.aliasPackage("B 站"))
        assertEquals("tv.danmaku.bili", DeviceActionPlanner.aliasPackage("哔哩哔哩"))
        assertEquals("com.tencent.mm", DeviceActionPlanner.aliasPackage("微信"))
        assertEquals("com.twitter.android", DeviceActionPlanner.aliasPackage("X"))
        assertEquals("com.twitter.android", DeviceActionPlanner.aliasPackage("Twitter"))
        assertNull(DeviceActionPlanner.aliasPackage("某个小众未收录应用"))

        val installed = listOf("哔哩哔哩" to "tv.danmaku.bili", "哔哩哔哩漫画" to "com.bilibili.comic", "备忘录" to "com.oem.notes")
        assertEquals("tv.danmaku.bili", DeviceActionPlanner.bestLabelMatch("哔哩哔哩", installed)?.second)
        assertEquals("com.bilibili.comic", DeviceActionPlanner.bestLabelMatch("漫画", installed)?.second)
        assertNull(DeviceActionPlanner.bestLabelMatch("不存在的App", installed))
    }

    @Test
    fun reminderTimeAutoRollsOverToTomorrowOnlyAfterTimePassed() {
        val now13 = LocalDateTime.of(2026, 12, 27, 13, 0).atZone(zone).toInstant().toEpochMilli()
        val t1 = DeviceActionPlanner.computeTargetTimeMillis(now13, 14, 0, null, zone)
        assertEquals(LocalDateTime.of(2026, 12, 27, 14, 0), Instant.ofEpochMilli(t1).atZone(zone).toLocalDateTime())

        val now15 = LocalDateTime.of(2026, 12, 27, 15, 0).atZone(zone).toInstant().toEpochMilli()
        val t2 = DeviceActionPlanner.computeTargetTimeMillis(now15, 14, 0, null, zone)
        assertEquals(LocalDateTime.of(2026, 12, 28, 14, 0), Instant.ofEpochMilli(t2).atZone(zone).toLocalDateTime())

        val t3 = DeviceActionPlanner.computeTargetTimeMillis(now15, 14, 0, 0, zone)
        assertEquals(LocalDateTime.of(2026, 12, 27, 14, 0), Instant.ofEpochMilli(t3).atZone(zone).toLocalDateTime())

        val t4 = DeviceActionPlanner.computeTargetTimeMillis(now13, 14, 0, 1, zone)
        assertEquals(LocalDateTime.of(2026, 12, 28, 14, 0), Instant.ofEpochMilli(t4).atZone(zone).toLocalDateTime())
        assertEquals("12月28日 14:00", DeviceActionPlanner.formatTargetTime(t4, zone))
    }

    @Test
    fun requestParsersValidateInputsAndAcceptNumericStrings() {
        val r = DeviceActionPlanner.parseReminder("""{"hour":"14","minute":0,"message":"去医院看医生"}""")
        assertEquals(14, r.hour)
        assertEquals(0, r.minute)
        assertEquals("alarm", r.method)
        assertNull(r.dayOffset)

        assertThrows(IllegalArgumentException::class.java) {
            DeviceActionPlanner.parseReminder("""{"hour":25,"message":"x"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceActionPlanner.parseReminder("""{"hour":14,"minute":60,"message":"x"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceActionPlanner.parseReminder("""{"hour":14}""")
        }

        val open = DeviceActionPlanner.parseOpenApp("""{"app":" X ","path":"messages"}""")
        assertEquals("X", open.app)
        assertEquals("messages", open.path)

        val note = DeviceActionPlanner.parseSaveNote("""{"title":"滕王阁序","content":"豫章故郡"}""")
        assertEquals("滕王阁序", note.title)
        assertNull(note.targetApp)
        assertThrows(IllegalArgumentException::class.java) {
            DeviceActionPlanner.parseSaveNote("""{"content":"   "}""")
        }

        val msg = DeviceActionPlanner.parseComposeMessage("""{"app":"微信","text":"你好","recipient":"Allen"}""")
        assertEquals("share", msg.mode)
        assertEquals("Allen", msg.recipient)
    }

    @Test
    fun sampleTengWangGeXuIsFullText() {
        val t = SampleTexts.TENG_WANG_GE_XU
        assertTrue(t.length > 700)
        assertTrue(t.startsWith("豫章故郡，洪都新府。"))
        assertTrue(t.contains("落霞与孤鹜齐飞，秋水共长天一色"))
        assertTrue(t.trimEnd().endsWith("槛外长江空自流。"))
    }

    @Test
    fun newDeviceToolsHaveDeviceRiskAndNeverAutoApprove() {
        val tools = listOf(
            DeviceOpenAppTool(), DeviceSetReminderTool(), DeviceSaveNoteTool(), DeviceComposeMessageTool(),
            DeviceDialTool(), DeviceComposeSmsTool(),
        )
        val auto = ExecutionPolicy(requestedMode = AgentPermissionMode.AUTO_EDIT, taskMode = true)
        val ask = ExecutionPolicy(requestedMode = AgentPermissionMode.ASK, taskMode = true)
        val plan = ExecutionPolicy(requestedMode = AgentPermissionMode.PLAN, taskMode = true)
        val chat = ExecutionPolicy(requestedMode = AgentPermissionMode.ASK, taskMode = false)
        val demo = ExecutionPolicy(requestedMode = AgentPermissionMode.AUTO_EDIT, taskMode = true, offlineDemo = true)
        for (tool in tools) {
            assertEquals(ToolRisk.DEVICE, tool.spec.risk)
            assertTrue(tool.spec.name !in ToolCatalog.defaultDisabledTools)
            assertTrue(tool.spec.name in auto.visibleToolNames(listOf(tool.spec)))
            assertTrue(tool.spec.name in ask.visibleToolNames(listOf(tool.spec)))
            assertFalse(auto.autoApproves(tool.spec))
            assertFalse(ask.autoApproves(tool.spec))
            assertFalse(tool.spec.name in plan.visibleToolNames(listOf(tool.spec)))
            assertFalse(tool.spec.name in chat.visibleToolNames(listOf(tool.spec)))
            assertFalse(tool.spec.name in demo.visibleToolNames(listOf(tool.spec)))
        }
    }

    @Test
    fun summariesAreReadableForAllDeviceTools() {
        val s1 = DeviceActionPlanner.summaryFor(DeviceOpenAppTool.TOOL_NAME, """{"app":"bilibili"}""")
        assertEquals("打开应用：bilibili", s1)
        val s2 = DeviceActionPlanner.summaryFor(DeviceSetReminderTool.TOOL_NAME, """{"hour":14,"minute":0,"message":"去医院看医生","dayOffset":0}""")
        assertEquals("系统闹钟：今天 14:00 · 去医院看医生", s2)
        assertTrue(DeviceActionPlanner.summaryFor(DeviceSaveNoteTool.TOOL_NAME, """{"title":"滕王阁序","content":"正文"}""")!!.contains("滕王阁序"))
        assertTrue(DeviceActionPlanner.summaryFor(DeviceComposeMessageTool.TOOL_NAME, """{"app":"微信","text":"在吗","recipient":"Allen"}""")!!.contains("不自动代发"))
        assertTrue(DeviceActionPlanner.summaryFor(DeviceComposeMessageTool.TOOL_NAME, """{"app":"微信","text":"在吗","recipient":"Allen"}""")!!.contains("Allen"))
        assertNull(DeviceActionPlanner.summaryFor("files_read", "{}"))
    }

    @Test
    fun dialAndSmsParsersValidateNumbersAndRejectUssdOrLetters() {
        val d = DeviceActionPlanner.parseDial("""{"number":"+86 138-0013-8000"}""")
        assertEquals("+8613800138000", d.cleanNumber)
        assertThrows(IllegalArgumentException::class.java) {
            DeviceActionPlanner.parseDial("""{"number":"*100#"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceActionPlanner.parseDial("""{"number":"abc123"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceActionPlanner.parseDial("""{"number":"1"}""")
        }

        val s = DeviceActionPlanner.parseSmsDraft("""{"text":"复诊提醒","number":"13800138000"}""")
        assertEquals("13800138000", s.number)
        val sNoNum = DeviceActionPlanner.parseSmsDraft("""{"text":"复诊提醒"}""")
        assertNull(sNoNum.number)
        assertTrue(DeviceActionPlanner.summaryFor(DeviceDialTool.TOOL_NAME, """{"number":"13800138000"}""")!!.contains("绝不自动拨出"))
        assertTrue(DeviceActionPlanner.summaryFor(DeviceComposeSmsTool.TOOL_NAME, """{"text":"你好"}""")!!.contains("绝不自动发送"))
        assertTrue(SampleTexts.NOTE_TEMPLATES.all { it.second.isNotBlank() && it.third.length > 30 })
    }
}

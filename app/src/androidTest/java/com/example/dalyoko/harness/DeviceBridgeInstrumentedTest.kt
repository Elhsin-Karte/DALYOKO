package com.example.dalyoko.harness

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.ui.device.DeviceHubScreen
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceBridgeInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val fakePkgs = mapOf(
        "tv.danmaku.bili" to "哔哩哔哩",
        "com.tencent.mm" to "微信",
        "com.twitter.android" to "X",
        "com.tencent.mobileqq" to "QQ",
    )

    private fun launchStub(pkg: String): Intent =
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)

    private val lastClip = arrayOf("")

    private fun makeBridge(
        memoDir: File,
        recorded: MutableList<Intent>,
        canResolveFn: (Intent) -> Boolean = { true },
        installedOverride: List<Pair<String, String>>? = null,
    ): DeviceBridge = DeviceBridge(
        context = context,
        launcher = { recorded += it },
        launchIntentForPackage = { pkg -> if (fakePkgs.containsKey(pkg)) launchStub(pkg) else null },
        canResolve = canResolveFn,
        installedAppsProvider = { installedOverride ?: fakePkgs.map { (p, l) -> l to p } },
        memoDirProvider = { memoDir },
        clipboardWriter = { _, text -> lastClip[0] = text.toString() },
    )

    private fun clipboardText(): String = lastClip[0]

    private fun tempMemoDir(): File =
        File(context.cacheDir, "device-test-${newId().take(8)}").apply { mkdirs() }

    @Test
    fun bridgeBuildsAlarmCalendarAndOpenAppIntentsCorrectly() = runBlocking {
        val dir = tempMemoDir()
        try {
            val recorded = mutableListOf<Intent>()
            val bridge = makeBridge(dir, recorded)

            val openMsg = bridge.openApp("bilibili")
            assertTrue(openMsg.contains("哔哩哔哩"))
            assertEquals("tv.danmaku.bili", recorded.last().`package`)
            assertTrue(recorded.last().flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)

            val xMsg = bridge.openApp("X", "messages")
            assertTrue(xMsg.contains("私信"))
            assertEquals("twitter", recorded.last().data?.scheme)
            assertEquals("com.twitter.android", recorded.last().`package`)

            bridge.setReminder(DeviceActionPlanner.parseReminder(
                """{"hour":14,"minute":5,"message":"去医院看医生","dayOffset":1}""",
            ))
            val alarm = recorded.last()
            assertEquals(AlarmClock.ACTION_SET_ALARM, alarm.action)
            assertEquals(14, alarm.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
            assertEquals(5, alarm.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
            assertEquals("去医院看医生", alarm.getStringExtra(AlarmClock.EXTRA_MESSAGE))

            val calMsg = bridge.setReminder(DeviceActionPlanner.parseReminder(
                """{"hour":14,"minute":0,"message":"复诊","dayOffset":1,"method":"calendar"}""",
            ))
            assertTrue(calMsg.contains("日历"))
            val cal = recorded.last()
            assertEquals(Intent.ACTION_INSERT, cal.action)
            assertEquals(CalendarContract.Events.CONTENT_URI, cal.data)
            assertEquals("复诊", cal.getStringExtra(CalendarContract.Events.TITLE))
            assertEquals(
                30L * 60_000L,
                cal.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0) - cal.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0),
            )

            try {
                bridge.openApp("绝不可能存在的App987654")
                fail("should throw for unknown uninstalled app")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("未找到已安装的应用"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveNotePersistsExactBytesClipboardAndSharePayload() = runBlocking {
        val dir = tempMemoDir()
        try {
            val recorded = mutableListOf<Intent>()
            val bridge = makeBridge(dir, recorded)
            val req = DeviceActionPlanner.parseSaveNote(
                """{"title":"滕王阁序","content":${jsonQuote(SampleTexts.TENG_WANG_GE_XU)}}""",
            )
            val out = bridge.saveNote(req, openExternal = true)
            assertTrue(out.file.isFile)
            assertEquals(SampleTexts.TENG_WANG_GE_XU, out.file.readText(Charsets.UTF_8))
            assertEquals(SampleTexts.TENG_WANG_GE_XU, clipboardText())
            assertTrue(out.message.contains(out.file.absolutePath))

            val chooser = recorded.last()
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val inner = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            assertNotNull(inner)
            assertEquals(Intent.ACTION_SEND, inner!!.action)
            assertEquals("text/plain", inner.type)
            assertEquals("滕王阁序", inner.getStringExtra(Intent.EXTRA_SUBJECT))
            assertEquals(SampleTexts.TENG_WANG_GE_XU, inner.getStringExtra(Intent.EXTRA_TEXT))

            val notes = bridge.listLocalNotes()
            assertEquals(1, notes.size)
            assertEquals(SampleTexts.TENG_WANG_GE_XU, bridge.readLocalNoteText(notes.first().absolutePath))

            val beforeCount = recorded.size
            bridge.saveNote(DeviceActionPlanner.parseSaveNote("""{"title":"便签","content":"第二条"}"""), openExternal = false)
            assertEquals(beforeCount, recorded.size)
            assertEquals("第二条", clipboardText())

            try {
                bridge.readLocalNoteText(context.cacheDir.absolutePath + "/other.txt")
                fail("must reject path outside memo dir")
            } catch (expected: IllegalArgumentException) {
                assertTrue(true)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun composeMessageTargetsWeChatPackageWithoutAutoSendingClaimAndFallsBack() = runBlocking {
        val dir = tempMemoDir()
        try {
            val recorded = mutableListOf<Intent>()
            val bridge = makeBridge(dir, recorded, canResolveFn = { it.action == Intent.ACTION_SEND })
            val req = DeviceActionPlanner.parseComposeMessage(
                """{"app":"微信","text":"晚上七点见","recipient":"Allen","mode":"share"}""",
            )
            val result = bridge.composeMessage(req)
            val sent = recorded.last()
            assertEquals(Intent.ACTION_SEND, sent.action)
            assertEquals("com.tencent.mm", sent.`package`)
            assertEquals("text/plain", sent.type)
            assertEquals("晚上七点见", sent.getStringExtra(Intent.EXTRA_TEXT))
            assertEquals("晚上七点见", clipboardText())
            assertTrue(result.contains("Allen"))
            assertTrue(result.contains("亲手确认"))

            val noShareBridge = makeBridge(dir, recorded, canResolveFn = { false })
            val fallback = noShareBridge.composeMessage(req)
            assertEquals(Intent.ACTION_MAIN, recorded.last().action)
            assertEquals("com.tencent.mm", recorded.last().`package`)
            assertTrue(fallback.contains("文案已复制到剪贴板"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deviceHubScreenRunsAllFourSectionsWithRealBridgeHooks() {
        val dir = tempMemoDir()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val appContainer = AppContainer(context, db)
        val recorded = mutableListOf<Intent>()
        val bridge = makeBridge(dir, recorded)

        try {
            composeRule.setContent {
                DeviceHubScreen(container = appContainer, onBack = {}, bridgeFactory = { bridge })
            }

            fun clickInList(label: String) {
                composeRule.onNodeWithTag("device-hub-list").performScrollToNode(hasText(label))
                composeRule.waitForIdle()
                composeRule.onNodeWithText(label).performClick()
            }

            clickInList("填入《滕王阁序》全文")
            composeRule.onNodeWithTag("device-hub-list").performScrollToNode(hasText("笔记正文（已填 ${SampleTexts.TENG_WANG_GE_XU.length} 字）"))
            composeRule.onNodeWithText("笔记正文（已填 ${SampleTexts.TENG_WANG_GE_XU.length} 字）").assertExists()

            clickInList("存入备忘录（选择应用）")
            composeRule.waitUntil(6_000) {
                composeRule.onAllNodes(hasText("本地备份", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, dir.listFiles { f -> f.name.endsWith(".txt") }.orEmpty().size)
            assertEquals(Intent.ACTION_CHOOSER, recorded.last().action)
            assertEquals(SampleTexts.TENG_WANG_GE_XU, clipboardText())

            clickInList("设置提醒")
            composeRule.waitUntil(6_000) {
                composeRule.onAllNodes(hasText("已调用系统时钟设置闹钟", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            val alarmIntent = recorded.lastOrNull { it.action == AlarmClock.ACTION_SET_ALARM }
            assertNotNull(alarmIntent)
            assertEquals(14, alarmIntent!!.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
            assertEquals("去医院看医生", alarmIntent.getStringExtra(AlarmClock.EXTRA_MESSAGE))

            clickInList("打开 X 私信页")
            composeRule.waitUntil(6_000) {
                composeRule.onAllNodes(hasText("已打开 X", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("twitter", recorded.last().data?.scheme)

            val beforeMsg = AtomicInteger(recorded.size)
            beforeMsg.set(recorded.size)
            clickInList("带文案去选联系人")
            composeRule.waitUntil(6_000) {
                recorded.size > beforeMsg.get() && recorded.last().`package` == "com.tencent.mm"
            }
            assertEquals("com.tencent.mm", recorded.last().`package`)
            assertEquals(Intent.ACTION_SEND, recorded.last().action)
            assertFalse(dir.listFiles().isNullOrEmpty())
            composeRule.onNodeWithTag("device-hub-status").assertExists()
        } finally {
            dir.deleteRecursively()
            db.close()
        }
    }

    private fun jsonQuote(text: String): String = buildString {
        append('"')
        for (c in text) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(c)
            }
        }
        append('"')
    }
}

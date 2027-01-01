package com.example.dalyoko.harness

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Collections
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceAlarmDayOffsetHonestyRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun bridgeWith(recorded: MutableList<Intent>) = DeviceBridge(
        context = context,
        launcher = { recorded += it },
    )

    @Test
    fun c13AlarmDayOffsetTomorrowWhileTimeStillUpcomingDoesNotClaimTomorrow() = runBlocking {
        val zone = ZoneId.systemDefault()
        val nowZ = ZonedDateTime.now(zone)
        val (hour, minute, dayOffset) = if (nowZ.hour <= 20) {
            Triple(nowZ.hour + 2, 0, 1)
        } else {
            Triple(9, 0, 2)
        }
        val recorded = Collections.synchronizedList(mutableListOf<Intent>())
        val bridge = bridgeWith(recorded)
        val beforeMs = System.currentTimeMillis()
        val msg = bridge.setReminder(ReminderRequest(hour, minute, "测试日期提醒", dayOffset, "alarm"))
        val afterMs = System.currentTimeMillis()

        val expectedLabelBefore = DeviceActionPlanner.formatTargetTime(
            DeviceActionPlanner.computeTargetTimeMillis(beforeMs, hour, minute, null, zone), zone,
        )
        val expectedLabelAfter = DeviceActionPlanner.formatTargetTime(
            DeviceActionPlanner.computeTargetTimeMillis(afterMs, hour, minute, null, zone), zone,
        )
        val requestedDate = Instant.ofEpochMilli(DeviceActionPlanner.computeTargetTimeMillis(beforeMs, hour, minute, dayOffset, zone)).atZone(zone).toLocalDate()
        val actualDate = Instant.ofEpochMilli(DeviceActionPlanner.computeTargetTimeMillis(beforeMs, hour, minute, null, zone)).atZone(zone).toLocalDate()
        assertTrue("precondition: chosen case must have mismatching requested vs actual alarm dates", requestedDate != actualDate)

        assertTrue(
            "alarm label must reflect real next trigger date ($expectedLabelBefore/$expectedLabelAfter), got: $msg",
            msg.contains(expectedLabelBefore) || msg.contains(expectedLabelAfter),
        )
        assertTrue("message must disclose AlarmClock date limitation (不支持指定日期), got: $msg", msg.contains("不支持指定日期"))
        val last = recorded.last()
        assertEquals(AlarmClock.ACTION_SET_ALARM, last.action)
        assertEquals(hour, last.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(minute, last.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
    }

    @Test
    fun c13AlarmDayOffsetTwoDaysAheadDisclosesNextOccurrenceDate() = runBlocking {
        val zone = ZoneId.systemDefault()
        val hour = 12
        val minute = 0
        val dayOffset = 2
        val recorded = Collections.synchronizedList(mutableListOf<Intent>())
        val bridge = bridgeWith(recorded)
        val beforeMs = System.currentTimeMillis()
        val msg = bridge.setReminder(ReminderRequest(hour, minute, "两天后提醒测试", dayOffset, "alarm"))
        val afterMs = System.currentTimeMillis()

        val expectedLabelBefore = DeviceActionPlanner.formatTargetTime(
            DeviceActionPlanner.computeTargetTimeMillis(beforeMs, hour, minute, null, zone), zone,
        )
        val expectedLabelAfter = DeviceActionPlanner.formatTargetTime(
            DeviceActionPlanner.computeTargetTimeMillis(afterMs, hour, minute, null, zone), zone,
        )
        assertTrue("label must be actual next 12:00 ($expectedLabelBefore), got: $msg", msg.contains(expectedLabelBefore) || msg.contains(expectedLabelAfter))
        assertTrue("must state system alarm does not support arbitrary date (不支持指定日期), got: $msg", msg.contains("不支持指定日期"))
    }

    @Test
    fun c13CalendarKeepsExplicitDayOffsetDatePositiveControl() = runBlocking {
        val zone = ZoneId.systemDefault()
        val recorded = Collections.synchronizedList(mutableListOf<Intent>())
        val bridge = bridgeWith(recorded)
        val req = ReminderRequest(12, 0, "两天后复诊", 2, "calendar")
        val beforeMs = System.currentTimeMillis()
        val msg = bridge.setReminder(req)
        val afterMs = System.currentTimeMillis()

        val targetLabel = DeviceActionPlanner.formatTargetTime(
            DeviceActionPlanner.computeTargetTimeMillis(beforeMs, 12, 0, 2, zone), zone,
        )
        val targetLabelAfter = DeviceActionPlanner.formatTargetTime(
            DeviceActionPlanner.computeTargetTimeMillis(afterMs, 12, 0, 2, zone), zone,
        )
        assertTrue("calendar keeps requested dayOffset date: $msg", msg.contains(targetLabel) || msg.contains(targetLabelAfter))
        val last = recorded.last()
        assertEquals(Intent.ACTION_INSERT, last.action)
        assertEquals(12, Instant.ofEpochMilli(last.getLongExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0)).atZone(zone).hour)
    }

    @Test
    fun c13AlarmAutoOffsetNullKeepsNormalLabelPositiveControl() = runBlocking {
        val zone = ZoneId.systemDefault()
        val recorded = Collections.synchronizedList(mutableListOf<Intent>())
        val bridge = bridgeWith(recorded)
        val beforeMs = System.currentTimeMillis()
        val msg = bridge.setReminder(ReminderRequest(14, 5, "普通自动提醒", null, "alarm"))
        val afterMs = System.currentTimeMillis()

        val labelBefore = DeviceActionPlanner.formatTargetTime(
            DeviceActionPlanner.computeTargetTimeMillis(beforeMs, 14, 5, null, zone), zone,
        )
        val labelAfter = DeviceActionPlanner.formatTargetTime(
            DeviceActionPlanner.computeTargetTimeMillis(afterMs, 14, 5, null, zone), zone,
        )
        assertTrue("auto dayOffset label should match next occurrence: $msg", msg.contains(labelBefore) || msg.contains(labelAfter))
        assertFalse("no mismatch warning for auto dayOffset: $msg", msg.contains("不支持指定日期"))
        assertEquals(AlarmClock.ACTION_SET_ALARM, recorded.last().action)
        assertEquals(14, recorded.last().getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(5, recorded.last().getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
    }
}

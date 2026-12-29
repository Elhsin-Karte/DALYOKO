package com.example.dalyoko.harness

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.DalyokoApplication
import com.example.dalyoko.data.local.ConversationEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** Invoked as two explicit steps around `adb install -r` on the ISOLATED package only. */
@RunWith(AndroidJUnit4::class)
class V87InstallOverMarkerInstrumentedTest {
    private val cid = "install-over-persistent-marker"

    @Test
    fun step1WriteMarkerIntoRealPersistentDb() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as DalyokoApplication
        val c = app.container
        c.recovered.await()
        c.database.conversationDao().insert(ConversationEntity(cid, "覆盖安装保留标记会话", null, "offline", 1_700_000_000_000L, 1_700_000_000_000L))
        c.database.messageDao().insert(com.example.dalyoko.data.local.MessageEntity("install-over-m1", cid, null, "USER", "覆盖安装后这条消息必须仍然存在", createdAt = 1_700_000_000_000L))
        println("INSTALL_OVER_STEP1_OK")
    }

    @Test
    fun step2VerifyMarkerSurvivedInstallRWithoutUninstall() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as DalyokoApplication
        val c = app.container
        c.recovered.await()
        val conv = c.database.conversationDao().get(cid)
        assertNotNull("adb install -r 覆盖安装后持久化会话必须保留", conv)
        assertEquals("覆盖安装保留标记会话", conv!!.title)
        val msg = c.database.messageDao().get("install-over-m1")
        assertNotNull(msg)
        assertEquals("覆盖安装后这条消息必须仍然存在", msg!!.content)
        assertEquals(11, com.example.dalyoko.data.local.DALYOKO_DATABASE_VERSION)
        println("INSTALL_OVER_STEP2_VERIFIED_OK")
    }
}

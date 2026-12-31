package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.backup.exportChatBackupToStreams
import com.example.dalyoko.data.local.AppDatabase
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
/** 后置补充验证测试（非 RED）。 */
class R8LowPostSeamInstrumentedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun exportWithWorkTmpPathBlockedByRegularFileFailsCleanlyWithoutThrowing() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val dir = File(context.cacheDir, "r8-mkdir-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        try {
            val blockerFile = File(dir, "not-a-dir").apply { writeText("I AM A REGULAR FILE") }
            val res = runCatching {
                exportChatBackupToStreams(
                    context = context,
                    db = db,
                    workTmpDir = blockerFile,
                    openOutput = { ByteArrayOutputStreamSafe() },
                    openInput = { ByteArrayInputStream(ByteArray(0)) },
                    encryptPassword = null,
                    conversationIds = null,
                )
            }
            assertTrue("临时目录被普通文件占用时不应抛异常，实际异常=${res.exceptionOrNull()}", res.isSuccess)
            val summary = res.getOrThrow()
            assertFalse("临时目录不可用时导出必须返回 ok=false", summary.ok)
            assertTrue("失败原因应说明临时目录无法创建，实际=${summary.reason}", summary.reason.contains("临时目录"))
        } finally {
            dir.deleteRecursively()
            db.close()
        }
        Unit
    }

    private fun ByteArrayOutputStreamSafe() = java.io.ByteArrayOutputStream()
}

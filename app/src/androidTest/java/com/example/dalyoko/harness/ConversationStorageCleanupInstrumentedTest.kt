package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContextHolder
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.HarnessRepository
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

class ConversationStorageCleanupInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun deleteConversationCleansOnlyUnreferencedAppOwnedAttachmentFiles(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val repo = HarnessRepository(db)
        val filesRoot = AppContextHolder.require().filesDir
        assertEquals(context.filesDir.canonicalPath, filesRoot.canonicalPath) // ensure global holder points to isolated package
        val tag = UUID.randomUUID().toString().take(8)
        val c1 = "cleanup-c1-$tag"
        val c2 = "cleanup-c2-$tag"
        val chatDir = File(filesRoot, "chat-files").apply { mkdirs() }
        val f1 = File(chatDir, "exclusive-$tag.bin").apply { writeBytes(ByteArray(4096) { 7 }) }
        val fShared = File(chatDir, "shared-$tag.bin").apply { writeBytes(ByteArray(1024) { 9 }) }
        val importsDir = File(filesRoot, "imports/$c1").apply { mkdirs() }
        val fImport = File(importsDir, "imported-$tag.pdf").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val wsDir = File(filesRoot, "workspace").apply { mkdirs() }
        val fWorkspace = File(wsDir, "user-workspace-keep-$tag.txt").apply { writeText("用户工作区原件不可删") }
        try {
            db.conversationDao().insert(ConversationEntity(c1, "c1", "m1", "m", 1L, 1L))
            db.conversationDao().insert(ConversationEntity(c2, "c2", "m2", "m", 1L, 1L))
            db.messageDao().insert(MessageEntity("m1", c1, null, MessageRoles.USER, "hi1", createdAt = 1L))
            db.messageDao().insert(MessageEntity("m2", c2, null, MessageRoles.USER, "hi2", createdAt = 1L))
            db.attachmentDao().insertAll(
                listOf(
                    AttachmentEntity("a1", c1, "m1", "f1", "exclusive.bin", sizeBytes = 4096, localPath = f1.absolutePath, createdAt = 1L),
                    AttachmentEntity("a2", c1, "m1", "fsh", "shared.bin", sizeBytes = 1024, localPath = fShared.absolutePath, createdAt = 1L),
                    AttachmentEntity("a3", c2, "m2", "fsh2", "shared.bin", sizeBytes = 1024, localPath = fShared.absolutePath, createdAt = 1L),
                    AttachmentEntity("a4", c1, "m1", "fws", "user-workspace-keep.txt", sizeBytes = 20, localPath = fWorkspace.absolutePath, createdAt = 1L),
                    AttachmentEntity("a5", c1, "m1", "fim", "imported.pdf", sizeBytes = 3, localPath = fImport.absolutePath, createdAt = 1L),
                ),
            )
            assertTrue(f1.exists() && fShared.exists() && fImport.exists() && fWorkspace.exists())

            repo.deleteConversation(c1)

            assertNull("数据库会话应已删除", db.conversationDao().get(c1))
            assertNotNull("另一会话不受影响", db.conversationDao().get(c2))
            assertFalse("独占 chat-files 附件文件必须在删会话后清理，不能永久残留占用存储", f1.exists())
            assertFalse("imports/<cid> 下无其它引用的导入附件应清理", fImport.exists())
            assertFalse("导入附件清理后空会话目录也应移除", importsDir.exists())
            assertTrue("仍被另一会话引用的共享文件绝不能误删", fShared.exists())
            assertTrue("工作区内文件不属于聊天附件缓存目录，绝不能删除", fWorkspace.exists())
        } finally {
            f1.delete(); fShared.delete(); fImport.delete(); fWorkspace.delete()
            runCatching { importsDir.delete() }
            runCatching { importsDir.parentFile?.delete() }
            db.close()
        }
    }
}

package com.example.dalyoko.harness

import com.example.dalyoko.data.local.AttachmentEntity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM fault-injection tests for Bug 31 draft staged attachment restore reporting. */
class PersistentDraftRestoreDetailedJvmTest {
    private fun att(id: String, name: String, path: String?): AttachmentEntity = AttachmentEntity(
        id = id, conversationId = "", messageId = "", fileId = id, fileName = name,
        mimeType = "application/pdf", sizeBytes = 12L, localPath = path, isImage = false, createdAt = 1L,
    )

    @Test
    fun missingFilesAreReportedByNameAlongsideAvailableOnes() {
        val tmp = File.createTempFile("draft-ok-", ".pdf").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
        val missing = File(System.getProperty("java.io.tmpdir"), "definitely-missing-paper3-${System.nanoTime()}.pdf")
        assertFalse(missing.exists())
        val json = PersistentDraftStore.serializeStaged(
            listOf(att("a1", "ok1.pdf", tmp.absolutePath), att("a2", "paper3.pdf", missing.absolutePath)),
        )
        val r = PersistentDraftStore.deserializeStagedDetailed(json)
        assertEquals(1, r.available.size)
        assertEquals("恢复的缺失附件必须按文件名显式报告给用户", listOf("paper3.pdf"), r.missingNames)
        assertFalse(r.corrupt)
    }

    @Test
    fun corruptJsonOrInvalidElementIsFlaggedNotSilentlyEmptied() {
        val r1 = PersistentDraftStore.deserializeStagedDetailed("{broken-json")
        assertTrue("暂存附件 JSON 损坏必须标记 corrupt=true", r1.corrupt)

        val badElement = """[{"fileName":"no-id.pdf","localPath":null}]"""
        val r2 = PersistentDraftStore.deserializeStagedDetailed(badElement)
        assertTrue(r2.missingNames.isNotEmpty())
    }
}

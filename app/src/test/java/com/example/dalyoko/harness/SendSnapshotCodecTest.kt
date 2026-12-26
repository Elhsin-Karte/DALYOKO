package com.example.dalyoko.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SendSnapshotCodecTest {
    @Test
    fun attachmentSha256DetectsSameLengthContentTamper() {
        val dir = Files.createTempDirectory("send-snap").toFile()
        try {
            val file = File(dir, "note.txt")
            file.writeText("alpha-body", Charsets.UTF_8)
            val first = sha256Hex(file)
            assertEquals(64, first.length)
            file.writeText("bravo-body", Charsets.UTF_8)
            val second = sha256Hex(file)
            assertNotEquals(first, second)
            assertEquals(first, sha256HexBytes("alpha-body".toByteArray(Charsets.UTF_8)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun attachmentManifestRoundTripsWithoutChatContentOrSecrets() {
        val stamps = listOf(
            AttachmentStamp("a1", "笔记 甲.txt", "/data/local/1", 123L, "ab".repeat(32), false, null),
            AttachmentStamp("a2", "pic.png", null, 0L, null, true, "file-remote-1"),
        )
        val encoded = encodeAttachmentStamps(stamps)
        assertFalse(encoded.contains("apiKey"))
        val decoded = decodeAttachmentStamps(encoded)
        assertEquals(stamps, decoded)
        assertEquals(emptyList<AttachmentStamp>(), decodeAttachmentStamps(""))
    }

    @Test
    fun offlineDemoPolicyBlocksNetworkShellAndDeviceEvenInAutoEdit() {
        val policy = ExecutionPolicy(
            requestedMode = AgentPermissionMode.AUTO_EDIT,
            taskMode = true,
            offlineDemo = true,
        )
        assertFalse(policy.isToolExposed("web_fetch", ToolRisk.NETWORK))
        assertFalse(policy.isToolExposed(TerminalRunTool.TOOL_NAME, ToolRisk.EXECUTE))
        assertFalse(policy.isToolExposed("device_open_url", ToolRisk.DEVICE))
        assertTrue(policy.isToolExposed("files_write", ToolRisk.WRITE))
        assertTrue(policy.autoApproves(ToolSpec("files_write", "", "{}", ToolRisk.WRITE)))
        assertTrue(policy.isToolExposed("files_read", ToolRisk.READ_ONLY))

        val online = policy.copy(offlineDemo = false)
        assertTrue(online.isToolExposed("web_fetch", ToolRisk.NETWORK))
    }
}

package com.example.dalyoko.harness

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileSnapshotRollbackTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun workspace(name: String = "workspace") = WorkspaceFiles(File(tempFolder.root, name))

    @Test
    fun utf8EmptyAndChinesePathRoundTrip() {
        val ws = workspace()
        val samples = mapOf(
            "notes/中文.txt" to "第一版内容🙂\n第二行".toByteArray(Charsets.UTF_8),
            "empty.bin" to ByteArray(0),
        )
        for ((path, bytes) in samples) {
            ws.restoreBytes(path, bytes)
            val read = requireNotNull(ws.readBytesIfExists(path))
            assertArrayEquals(bytes, read)
        }
        for ((path, bytes) in samples) {
            ws.deleteFile(path)
            assertFalse(File(ws.root, path).exists())
        }
        assertNull(ws.readBytesIfExists("notes/中文.txt"))
    }

    @Test
    fun deleteFileIsIdempotentAndRejectsDirectories() {
        val ws = workspace()
        ws.writeText("dir/keep.txt", "keep")
        ws.deleteFile("dir/missing.txt")
        ws.deleteFile("dir/missing.txt")
        assertThrowsWorkspace { ws.deleteFile("dir") }
        assertThrowsWorkspace { ws.deleteFile(".") }
        assertTrue(File(ws.root, "dir/keep.txt").isFile)
    }

    @Test
    fun rejectsDirectorySnapshotAndSymbolicLinks() {
        val ws = workspace()
        ws.writeText("dir/file.txt", "data")
        assertThrowsWorkspace { ws.readBytesIfExists("dir") }
        assertThrowsWorkspace { ws.readBytesIfExists("../outside.txt") }

        val outside = File(tempFolder.root, "outside.txt").apply { writeText("secret") }
        val link = File(ws.root, "link.txt")
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (_: Exception) {
            return
        }
        assertThrowsWorkspace { ws.readBytesIfExists("link.txt") }
        assertThrowsWorkspace { ws.deleteFile("link.txt") }
        assertThrowsWorkspace { ws.canonicalRelativePath("link.txt") }
        assertTrue(link.exists())
    }

    @Test
    fun pathAliasesNormalizeToSameCanonicalPath() {
        val ws = workspace()
        assertEquals("notes/a.txt", ws.canonicalRelativePath("./notes/a.txt"))
        assertEquals("notes/a.txt", ws.canonicalRelativePath("workspace/notes/./a.txt"))
        assertEquals("notes/a.txt", ws.canonicalRelativePath("notes\\a.txt"))
    }

    @Test
    fun rollbackCopyCandidateNamesNeverCollide() {
        assertEquals("notes/a.rollback-copy.txt", rollbackCopyCandidate("notes/a.txt", 1))
        assertEquals("notes/a.rollback-copy-2.txt", rollbackCopyCandidate("notes/a.txt", 2))
        assertEquals("noext.rollback-copy", rollbackCopyCandidate("noext", 1))
        assertEquals("a.rollback-copy.tar.gz", rollbackCopyCandidate("a.tar.gz", 1))
    }

    private fun assertThrowsWorkspace(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected WorkspaceException or IOException")
        } catch (_: WorkspaceException) {
        } catch (_: java.io.IOException) {
        }
    }
}

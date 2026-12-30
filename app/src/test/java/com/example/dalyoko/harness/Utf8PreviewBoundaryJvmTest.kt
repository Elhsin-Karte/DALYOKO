package com.example.dalyoko.harness

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Utf8PreviewBoundaryJvmTest {
    @Test
    fun previewAt64KiBDoesNotSplitUtf8CharactersIntoReplacementChars() {
        val root = createTempDir("ws-utf8-a")
        try {
            val ws = WorkspaceFiles.openAppWorkspace(root)
            val cases = listOf(
                Triple("c1.txt", "a".repeat(65535) + "中", "a".repeat(65535)),
                Triple("c2.txt", "a".repeat(65534) + "中", "a".repeat(65534)),
                Triple("c3.txt", "a".repeat(65533) + "😀", "a".repeat(65533)),
                Triple("c4.txt", "a".repeat(65535) + "é", "a".repeat(65535)),
            )
            for ((name, content, expectedPrefix) in cases) {
                ws.writeText(name, content)
                val p = ws.readText(name, maxBytes = 65536)
                assertTrue("expected truncated preview for $name", p.truncated)
                assertFalse("preview ended with U+FFFD for $name", p.text.contains('�'))
                assertEquals("preview must equal exact complete UTF-8 prefix for $name", expectedPrefix, p.text)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exactBoundaryEndingOnCompleteCharacterIsNotTrimmed() {
        val root = createTempDir("ws-utf8-b")
        try {
            val ws = WorkspaceFiles.openAppWorkspace(root)
            val exact = "a".repeat(65534) + "é"
            assertEquals(65536, exact.toByteArray(Charsets.UTF_8).size)
            ws.writeText("exact.txt", exact)
            val p = ws.readText("exact.txt", maxBytes = 65536)
            assertFalse(p.truncated)
            assertEquals(exact, p.text)
        } finally {
            root.deleteRecursively()
        }
    }
}

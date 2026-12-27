package com.example.dalyoko.ui.files

import com.example.dalyoko.ui.markdown.MarkdownLink
import com.example.dalyoko.ui.markdown.MarkdownParagraph
import com.example.dalyoko.ui.markdown.isSafeMarkdownUrl
import com.example.dalyoko.ui.markdown.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceOutputPathsTest {
    @Test
    fun collectWrittenPathsCollectsOnlySuccessfulWritesAndEdits() {
        val list = listOf(
            WrittenToolResult("files_write", """{"path":"自我介绍.txt","content":"hi"}""", ok = true),
            WrittenToolResult("files_edit", """{"path":"自我介绍.txt","oldText":"a","newText":"b"}""", ok = true),
            WrittenToolResult("files_write", """{"path":"失败.txt"}""", ok = false),
            WrittenToolResult("files_write", "not json", ok = true),
            WrittenToolResult("todo_write", """{"path":"todo.txt"}""", ok = true),
        )
        assertEquals(listOf("自我介绍.txt"), collectWrittenPaths(list))
    }

    @Test
    fun workspaceLinkExtractionAllowsLocalPathsAndRejectsUrlsAndTraversal() {
        assertEquals("自我介绍.txt", extractWorkspaceRelativeLink("自我介绍.txt"))
        assertEquals("docs/a.md", extractWorkspaceRelativeLink("./docs/a.md"))
        assertEquals("workspace/a.txt", extractWorkspaceRelativeLink("workspace/a.txt"))
        assertEquals("docs/a b.txt", extractWorkspaceRelativeLink("dalyoko-file://docs/a%20b.txt"))
        assertEquals("中.txt", extractWorkspaceRelativeLink("%E4%B8%AD.txt"))

        for (bad in listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "content://com.example/x",
            "https://example.com/a.txt",
            "http://example.com/a.txt",
            "../escape.txt",
            "a/../../b.txt",
            "",
            "   ",
        )) {
            assertNull("Expected null for $bad", extractWorkspaceRelativeLink(bad))
        }
        assertFalse(isSafeMarkdownUrl("自我介绍.txt"))
        assertFalse(isSafeMarkdownUrl("file:///etc/passwd"))
        assertTrue(isSafeWorkspaceMarkdownLink("自我介绍.txt"))
    }

    @Test
    fun markdownParserProducesClickableLocalLinksWithoutAllowingDangerousSchemes() {
        val para = parseMarkdown("[自我介绍](自我介绍.txt) [外站](https://example.com) [坏](javascript:alert(1))").single() as MarkdownParagraph
        val links = para.content.filterIsInstance<MarkdownLink>()
        assertEquals(listOf("自我介绍.txt", "https://example.com"), links.map { it.url })
    }
}

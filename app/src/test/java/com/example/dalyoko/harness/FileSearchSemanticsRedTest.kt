package com.example.dalyoko.harness

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSearchSemanticsRedTest {
    private val bs = 92.toChar()
    private val lf = 10.toChar()

    @Test
    fun c26GrepBudgetOversizedSingleItemNeverDropsMatchOrSkipsNextOffset() = runBlocking {
        val root = Files.createTempDirectory("c26-grep-budget").toFile()
        try {
            val ws = WorkspaceFiles(root)
            val longDir = (0 until 8).joinToString("/") { "dir" + it + "x".repeat(28) }
            val fileRel = "$longDir/doc.txt"
            ws.restoreBytes(fileRel, listOf("needle first line", "middle plain", "needle second line", "").joinToString(lf.toString()).toByteArray(Charsets.UTF_8))
            val tool = FileGrepTool { ws }
            val linesFound = ArrayList<Int>()
            var offset = 0
            var page = 0
            var firstPageNonEmpty = false
            while (page < 20) {
                page++
                val args = buildJsonObject {
                    put("query", "needle")
                    put("limit", 10)
                    put("offset", offset)
                    put("maxBytes", 512)
                }.toString()
                val res = Json.parseToJsonElement(tool.execute(args)).jsonObject
                val matches = res["matches"]!!.jsonArray
                val ret = res["returned"]!!.jsonPrimitive.int
                assertEquals("returned 字段必须等于 matches 数组长度", ret, matches.size)
                if (page == 1) firstPageNonEmpty = matches.isNotEmpty()
                for (el in matches) {
                    linesFound.add(el.jsonObject["line"]!!.jsonPrimitive.int)
                }
                val nextInt = res["nextOffset"]!!.jsonPrimitive.intOrNull
                val trunc = res["truncated"]!!.jsonPrimitive.boolean
                if (!trunc) {
                    assertEquals(null, nextInt)
                    break
                }
                assertEquals("分页 nextOffset 必须等于 offset + returned，不得越过未返回的匹配", offset + ret, nextInt)
                assertTrue(nextInt != null && nextInt > offset)
                offset = nextInt!!
            }
            assertTrue("第一页必须把超长路径下的首条匹配返回出来，不能静默丢弃后只给 nextOffset", firstPageNonEmpty)
            assertEquals(listOf(1, 3), linesFound)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun c26GlobSlashPatternIsRelativeToBaseDirPathParameter() = runBlocking {
        val root = Files.createTempDirectory("c26-glob-base").toFile()
        try {
            val ws = WorkspaceFiles(root)
            ws.restoreBytes("src/docs/a.md", "hello".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("src/docs/b.txt", "hello".toByteArray(Charsets.UTF_8))
            val tool = FileGlobTool { ws }
            val args = buildJsonObject {
                put("pattern", "docs/*.md")
                put("path", "src")
            }.toString()
            val res = Json.parseToJsonElement(tool.execute(args)).jsonObject
            val files = res["files"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(
                "pattern 为相对 glob 且指定 path=src 基准目录时，docs/*.md 应匹配 src/docs/a.md",
                listOf("src/docs/a.md"),
                files,
            )
            assertEquals(1, res["total"]!!.jsonPrimitive.int)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun c26GlobBackslashSeparatorNormalizedAndTraversalRejected() = runBlocking {
        val root = Files.createTempDirectory("c26-glob-bs").toFile()
        try {
            val ws = WorkspaceFiles(root)
            ws.restoreBytes("docs/guide.md", "hi".toByteArray(Charsets.UTF_8))
            val tool = FileGlobTool { ws }
            val winPattern = "docs" + bs + "*.md"
            val args = buildJsonObject { put("pattern", winPattern) }.toString()
            val res = Json.parseToJsonElement(tool.execute(args)).jsonObject
            val files = res["files"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals("Windows 反斜杠分隔的 glob 应归一为 / 后正常匹配工作区相对路径", listOf("docs/guide.md"), files)
            val traversal = "a" + bs + ".." + bs + "b"
            var rejected = false
            try {
                WorkspaceGlob.toRegex(traversal)
            } catch (e: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("反斜杠分隔的 .. 段在归一化后同样必须被拒绝", rejected)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun c26StandardForwardSlashGlobAndNormalGrepPaginationPositiveControl() = runBlocking {
        val root = Files.createTempDirectory("c26-positive").toFile()
        try {
            val ws = WorkspaceFiles(root)
            ws.restoreBytes("docs/a.md", "alpha".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("src/docs/a.md", "alpha".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("src/docs/deep/c.md", "alpha".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("notes.txt", listOf("alpha one", "beta", "alpha two", "").joinToString(lf.toString()).toByteArray(Charsets.UTF_8))
            val glob = FileGlobTool { ws }

            val g1 = Json.parseToJsonElement(glob.execute(buildJsonObject {
                put("pattern", "**/*.md")
                put("path", ".")
            }.toString())).jsonObject
            assertEquals(
                listOf("docs/a.md", "src/docs/a.md", "src/docs/deep/c.md"),
                g1["files"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals(3, g1["total"]!!.jsonPrimitive.int)

            val g2 = Json.parseToJsonElement(glob.execute(buildJsonObject {
                put("pattern", "*.md")
                put("path", "src")
            }.toString())).jsonObject
            assertEquals(
                listOf("src/docs/a.md", "src/docs/deep/c.md"),
                g2["files"]!!.jsonArray.map { it.jsonPrimitive.content },
            )

            val grep = FileGrepTool { ws }
            val p1 = Json.parseToJsonElement(grep.execute(buildJsonObject {
                put("query", "alpha")
                put("path", "notes.txt")
                put("limit", 1)
                put("offset", 0)
                put("maxBytes", 12288)
            }.toString())).jsonObject
            assertEquals(listOf(1), p1["matches"]!!.jsonArray.map { it.jsonObject["line"]!!.jsonPrimitive.int })
            assertEquals(true, p1["truncated"]!!.jsonPrimitive.boolean)
            assertEquals(1, p1["nextOffset"]!!.jsonPrimitive.intOrNull)

            val p2 = Json.parseToJsonElement(grep.execute(buildJsonObject {
                put("query", "alpha")
                put("path", "notes.txt")
                put("limit", 1)
                put("offset", 1)
                put("maxBytes", 12288)
            }.toString())).jsonObject
            assertEquals(listOf(3), p2["matches"]!!.jsonArray.map { it.jsonObject["line"]!!.jsonPrimitive.int })
            assertEquals(false, p2["truncated"]!!.jsonPrimitive.boolean)
            assertEquals(null, p2["nextOffset"]!!.jsonPrimitive.intOrNull)
        } finally {
            root.deleteRecursively()
        }
    }
}

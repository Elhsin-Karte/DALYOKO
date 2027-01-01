package com.example.dalyoko.harness

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSearchPaginationAuditJvmTest {
    private fun newWs(prefix: String): Pair<File, WorkspaceFiles> {
        val dir = Files.createTempDirectory(prefix).toFile()
        return dir to WorkspaceFiles(dir)
    }

    private fun obj(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

    private fun hasUnpairedSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isHighSurrogate() -> {
                    if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return true
                    i += 2
                }
                c.isLowSurrogate() -> return true
                else -> i++
            }
        }
        return false
    }

    // ---------- N138 ----------

    @Test
    fun n138_stringBooleanFractionalAndOverflowIntegersAreRejectedAcrossSearchTools() = runBlocking {
        val (dir, ws) = newWs("n138-strict")
        try {
            ws.restoreBytes("a.txt", (1..12).joinToString("\n") { "line$it needle" }.toByteArray(Charsets.UTF_8))
            val glob = FileGlobTool { ws }
            val grep = FileGrepTool { ws }
            val range = FileReadRangeTool { ws }

            val badCases: List<Pair<Tool, String>> = listOf(
                glob to """{"pattern":"*.txt","limit":"3"}""",
                glob to """{"pattern":"*.txt","limit":true}""",
                glob to """{"pattern":"*.txt","limit":false}""",
                glob to """{"pattern":"*.txt","limit":3.5}""",
                glob to """{"pattern":"*.txt","limit":2147483648}""",
                glob to """{"pattern":"*.txt","offset":"0"}""",
                glob to """{"pattern":"*.txt","offset":-1}""",
                glob to """{"pattern":"*.txt","offset":1.5}""",
                grep to """{"query":"needle","limit":"5"}""",
                grep to """{"query":"needle","offset":"abc"}""",
                grep to """{"query":"needle","maxBytes":true}""",
                grep to """{"query":"needle","maxBytes":"2048"}""",
                grep to """{"query":"needle","offset":2.5}""",
                grep to """{"query":"needle","limit":0}""",
                range to """{"path":"a.txt","startLine":"1"}""",
                range to """{"path":"a.txt","startLine":1.5}""",
                range to """{"path":"a.txt","endLine":"2"}""",
                range to """{"path":"a.txt","endLine":2.5}""",
                range to """{"path":"a.txt","endLine":true}""",
                range to """{"path":"a.txt","limit":"10"}""",
                range to """{"path":"a.txt","maxBytes":"512"}""",
                range to """{"path":"a.txt","startLine":2,"endLine":1}""",
            )
            for ((tool, args) in badCases) {
                val result = runCatching { tool.execute(args) }
                assertTrue(
                    "expected IllegalArgumentException for ${tool.spec.name} args=$args, got $result",
                    result.exceptionOrNull() is IllegalArgumentException,
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun n138_integralDecimalExponentNullAndMissingDefaultsRemainAccepted() = runBlocking {
        val (dir, ws) = newWs("n138-valid")
        try {
            for (i in 1..12) {
                ws.restoreBytes("f$i.txt", (1..12).joinToString("\n") { "line$it needle" }.toByteArray(Charsets.UTF_8))
            }
            val glob = FileGlobTool { ws }
            val range = FileReadRangeTool { ws }
            val floatIntegral = obj(glob.execute("""{"pattern":"*.txt","limit":3.0}"""))
            assertEquals(3, floatIntegral["files"]!!.jsonArray.size)
            val expIntegral = obj(glob.execute("""{"pattern":"*.txt","limit":1e1}"""))
            assertEquals(10, expIntegral["files"]!!.jsonArray.size)
            val defaultLimit = obj(glob.execute("""{"pattern":"*.txt","limit":null}"""))
            assertEquals(12, defaultLimit["files"]!!.jsonArray.size)
            val rangePage = obj(range.execute("""{"path":"f1.txt","startLine":2,"endLine":null,"limit":2.0}"""))
            assertEquals(2, rangePage["lines"]!!.jsonArray.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- N136 ----------

    private suspend fun pageThroughLossless(tool: FileReadRangeTool, path: String, maxBytes: Int): List<String> {
        val byLine = sortedMapOf<Int, StringBuilder>()
        var curLine = 1
        var curCol = 1
        var guard = 0
        while (true) {
            guard++
            assertTrue("pagination did not terminate within page guard (cur=$curLine:$curCol)", guard < 3000)
            val colPart = if (curCol > 1) ""","nextColumn":$curCol""" else ""
            val args = """{"path":${JsonPrimitive(path)},"startLine":$curLine$colPart,"maxBytes":$maxBytes}"""
            val out = tool.execute(args)
            val byteCount = out.toByteArray(Charsets.UTF_8).size
            assertTrue("read_range output $byteCount bytes exceeds maxBytes=$maxBytes: $out", byteCount <= maxBytes)
            val o = obj(out)
            assertTrue("unexpected error page on budget $maxBytes: $out", o["error"] == null || o["error"] is JsonNull)
            val eof = (o["eof"] as JsonPrimitive).booleanOrNull == true
            val nextStartEl = o["nextStartLine"]
            val nextStartNull = nextStartEl == null || nextStartEl is JsonNull
            assertEquals("invariant eof == (nextStartLine == null) violated: $out", eof, nextStartNull)

            val arr = o["lines"]!!.jsonArray
            for (el in arr) {
                val s = el.jsonPrimitive.content
                val sep = s.indexOf(": ")
                assertTrue("line entry must start with '<lineNo>: ': $s", sep > 0)
                val lnum = s.substring(0, sep).toInt()
                val part = s.substring(sep + 2)
                byLine.getOrPut(lnum) { StringBuilder() }.append(part)
            }
            if (eof) break

            val prevLine = curLine
            val prevCol = curCol
            val lineTruncated = (o["lineTruncated"] as? JsonPrimitive)?.booleanOrNull == true
            if (lineTruncated) {
                curLine = o["resumeLine"]!!.jsonPrimitive.int
                curCol = o["resumeColumn"]!!.jsonPrimitive.int
            } else {
                curLine = nextStartEl!!.jsonPrimitive.int
                curCol = (o["nextColumn"] as? JsonPrimitive)?.intOrNull ?: 1
            }
            assertTrue(
                "cursor must strictly advance ($prevLine,$prevCol) -> ($curLine,$curCol) for non-eof page: $out",
                curLine > prevLine || (curLine == prevLine && curCol > prevCol),
            )
        }
        return byLine.values.map { it.toString() }
    }

    @Test
    fun n136_longLineAndMixedLinePagesAreByteExactWithoutFakeEllipsesOrLoss() = runBlocking {
        val (dir, ws) = newWs("n136-lossless")
        try {
            val longLine = buildString {
                repeat(900) { append("甲🙂乙").append(it % 10).append("x: y-") }
            }
            val line2 = "second line 第二行"
            val line3 = "third line 第三行"
            ws.restoreBytes("mixed.txt", "$longLine\n$line2\n$line3".toByteArray(Charsets.UTF_8))
            val tool = FileReadRangeTool { ws }

            for (cap in listOf(512, 300)) {
                val reconstructed = pageThroughLossless(tool, "mixed.txt", cap)
                assertEquals(listOf(longLine, line2, line3), reconstructed)
            }

            val onlyLine = buildString { repeat(1500) { append("🙂汉字abc").append(it % 7) } }
            ws.restoreBytes("only.txt", onlyLine.toByteArray(Charsets.UTF_8))
            for (cap in listOf(512, 256)) {
                val reconstructed = pageThroughLossless(tool, "only.txt", cap)
                assertEquals(listOf(onlyLine), reconstructed)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun n136_nextColumnResumesExactUtf16OffsetWithoutSplittingSurrogatePairs() = runBlocking {
        val (dir, ws) = newWs("n136-nextcol")
        try {
            ws.restoreBytes("a.txt", "0123456789🙂abcdef\nline2\n".toByteArray(Charsets.UTF_8))
            val tool = FileReadRangeTool { ws }
            val r1 = obj(tool.execute("""{"path":"a.txt","startLine":1,"endLine":1,"nextColumn":4,"maxBytes":512}"""))
            val lines1 = r1["lines"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("1: 3456789🙂abcdef"), lines1)

            // 1-based column 12 points at the low surrogate of 🙂 (high at col 11, low at col 12): never split pair.
            val r2 = obj(tool.execute("""{"path":"a.txt","startLine":1,"endLine":1,"nextColumn":12,"maxBytes":512}"""))
            val lines2 = r2["lines"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(1, lines2.size)
            assertFalse("resumed slice must not contain unpaired surrogate: $lines2", hasUnpairedSurrogate(lines2[0]))
            assertEquals("1: abcdef", lines2[0])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun n136_shortLinePagesWithinByteBudgetAndEofInvariantMatrix() = runBlocking {
        val (dir, ws) = newWs("n136-short")
        try {
            val content = (1..120).joinToString("\n") { "第${it}行-正文内容-abcdefghij" } + "\n"
            ws.restoreBytes("big.txt", content.toByteArray(Charsets.UTF_8))
            val exactLines = content.trimEnd('\n').split('\n')
            val tool = FileReadRangeTool { ws }

            val collected = mutableListOf<String>()
            var start = 1
            var guard = 0
            while (true) {
                val out = tool.execute("""{"path":"big.txt","startLine":$start,"limit":100,"maxBytes":512}""")
                assertTrue("short-line page exceeds 512 bytes: ${out.toByteArray(Charsets.UTF_8).size}", out.toByteArray(Charsets.UTF_8).size <= 512)
                val o = obj(out)
                val arr = o["lines"]!!.jsonArray.map { it.jsonPrimitive.content }
                assertTrue(arr.isNotEmpty())
                for (s in arr) {
                    val lnum = s.substringBefore(": ").toInt()
                    collected += s.removePrefix("$lnum: ")
                }
                val eof = o["eof"]!!.jsonPrimitive.booleanOrNull == true
                val nextNull = o["nextStartLine"] == null || o["nextStartLine"] is JsonNull
                assertEquals(eof, nextNull)
                if (eof) break
                val next = o["nextStartLine"]!!.jsonPrimitive.int
                assertTrue(next > start)
                start = next
                guard++
                assertTrue(guard < 100)
            }
            assertEquals(exactLines, collected)

            val ten = (1..10).joinToString("\n") { "行$it" }
            ws.restoreBytes("ten.txt", ten.toByteArray())
            val matrix = listOf(
                """{"path":"ten.txt","startLine":1,"limit":3}""",
                """{"path":"ten.txt","startLine":9,"limit":3}""",
                """{"path":"ten.txt","startLine":10}""",
                """{"path":"ten.txt","startLine":12}""",
                """{"path":"ten.txt","startLine":2,"endLine":2}""",
            )
            for (q in matrix) {
                val o = obj(tool.execute(q))
                val eof = o["eof"]!!.jsonPrimitive.booleanOrNull == true
                val nNull = o["nextStartLine"] == null || o["nextStartLine"] is JsonNull
                assertEquals("eof == (nextStartLine == null) for $q", eof, nNull)
            }
            assertFalse(obj(tool.execute("""{"path":"ten.txt","startLine":2,"endLine":5}"""))["eof"]!!.jsonPrimitive.booleanOrNull == true)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- N137 ----------

    @Test
    fun n137_grepBudgetStopsNeverSkipUnreturnedMatchesOrExceedByteBudget() = runBlocking {
        val (dir, ws) = newWs("n137-no-skip")
        try {
            val deepDir = "deep_" + "x".repeat(52)
            val rel = "$deepDir/file.txt"
            ws.restoreBytes(rel, "needle 第一行内容\nneedle 第二行内容\nneedle 第三行内容\n".toByteArray(Charsets.UTF_8))
            val grep = FileGrepTool { ws }

            val maxBytes = 512
            var offset = 0
            var truncated: Boolean
            val seen = mutableListOf<String>()
            var pages = 0
            do {
                pages++
                assertTrue("grep pagination did not terminate", pages < 20)
                val out = grep.execute("""{"query":"needle","path":"$deepDir","limit":30,"offset":$offset,"maxBytes":$maxBytes}""")
                val bytes = out.toByteArray(Charsets.UTF_8).size
                assertTrue("grep output bytes $bytes must <= $maxBytes: $out", bytes <= maxBytes)
                val o = obj(out)
                val matches = o["matches"]!!.jsonArray.map { it.jsonObject }
                val returned = (o["returned"]!!.jsonPrimitive.intOrNull) ?: -1
                truncated = (o["truncated"] as? JsonPrimitive)?.booleanOrNull ?: false
                val hasError = o["error"] != null && o["error"] !is JsonNull
                assertFalse(
                    "budget stop must never return zero matches with truncated=true and no error (silently drops matches): $out",
                    returned == 0 && matches.isEmpty() && truncated && !hasError,
                )
                assertEquals(returned, matches.size)
                for (m in matches) {
                    val path = m["path"]!!.jsonPrimitive.content
                    val line = m["line"]!!.jsonPrimitive.int
                    assertEquals(rel, path)
                    seen += "$path:$line"
                }
                val nextEl = o["nextOffset"]
                if (truncated) {
                    assertTrue("truncated page must carry non-null nextOffset", nextEl != null && nextEl !is JsonNull)
                    val next = nextEl!!.jsonPrimitive.int
                    assertTrue("nextOffset must advance on non-error pages ($offset -> $next)", next > offset || hasError)
                    offset = next
                } else {
                    assertTrue("non-truncated page must have null nextOffset", nextEl == null || nextEl is JsonNull)
                }
            } while (truncated)

            assertEquals(listOf("$rel:1", "$rel:2", "$rel:3"), seen)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun n137_grepPreservesFullQueryWhenItActuallyFitsInSerializedByteBudget() = runBlocking {
        val (dir, ws) = newWs("n137-long-query")
        try {
            val query = "词".repeat(90)
            ws.restoreBytes("q.txt", "$query ${"x".repeat(60)}\n".toByteArray(Charsets.UTF_8))
            val grep = FileGrepTool { ws }
            val out = grep.execute("""{"query":"$query","path":"q.txt","limit":10,"maxBytes":512}""")
            assertTrue("grep output must stay within 512 bytes: ${out.toByteArray(Charsets.UTF_8).size}", out.toByteArray(Charsets.UTF_8).size <= 512)
            val o = obj(out)
            assertEquals(1, o["returned"]!!.jsonPrimitive.int)
            val snippet = o["matches"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
            assertTrue("full 90-char query fits in 512 bytes and must not be cut: $snippet", snippet.contains(query))
            assertFalse(hasUnpairedSurrogate(snippet))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun n137_grepSnippetWindowEllipsesNeverSplitSurrogatePairs() = runBlocking {
        val (dir, ws) = newWs("n137-emoji")
        try {
            val line = "a".repeat(62) + "🙂" + "b".repeat(36) + "MATCHQ" + "c".repeat(94)
            assertEquals(200, line.length)
            ws.restoreBytes("emoji.txt", "$line\n".toByteArray(Charsets.UTF_8))
            val grep = FileGrepTool { ws }
            val out = grep.execute("""{"query":"MATCHQ","path":"emoji.txt"}""")
            val o = obj(out)
            assertEquals(1, o["returned"]!!.jsonPrimitive.int)
            val m = o["matches"]!!.jsonArray.single().jsonObject
            val snippet = m["text"]!!.jsonPrimitive.content
            assertEquals(101, m["column"]!!.jsonPrimitive.int)
            assertTrue(snippet.contains("MATCHQ"))
            assertFalse("snippet contains unpaired surrogate: ${snippet.take(10)}", hasUnpairedSurrogate(snippet))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun n137_grepMultiPageReassemblyMatchesExactOriginalMatchOrder() = runBlocking {
        val (dir, ws) = newWs("n137-multipage")
        try {
            for (f in 0 until 3) {
                val sb = StringBuilder()
                repeat(20) { i ->
                    if (i % 2 == 0) sb.append("第${i}行 催化剂 内容ABCDEFGH").append("填充".repeat(10)).append('\n')
                    else sb.append("普通行").append('\n')
                }
                ws.restoreBytes("notes/n$f.md", sb.toString().toByteArray(Charsets.UTF_8))
            }
            val grep = FileGrepTool { ws }
            val expected = (0 until 3).flatMap { f -> (0..18 step 2).map { "notes/n$f.md:${it + 1}" } }
            val got = mutableListOf<String>()
            var offset = 0
            var guard = 0
            while (true) {
                val out = grep.execute("""{"query":"催化剂","glob":"*.md","limit":100,"offset":$offset,"maxBytes":640}""")
                assertTrue(out.toByteArray(Charsets.UTF_8).size <= 640)
                val o = obj(out)
                for (el in o["matches"]!!.jsonArray) {
                    val m = el.jsonObject
                    got += "${m["path"]!!.jsonPrimitive.content}:${m["line"]!!.jsonPrimitive.int}"
                }
                val truncated = (o["truncated"] as? JsonPrimitive)?.booleanOrNull == true
                if (!truncated) {
                    assertTrue(o["nextOffset"] == null || o["nextOffset"] is JsonNull)
                    break
                }
                val next = o["nextOffset"]!!.jsonPrimitive.int
                assertTrue(next > offset)
                offset = next
                guard++
                assertTrue(guard < 40)
            }
            assertEquals(expected, got)
        } finally {
            dir.deleteRecursively()
        }
    }
}

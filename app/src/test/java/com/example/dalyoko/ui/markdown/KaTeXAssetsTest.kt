package com.example.dalyoko.ui.markdown

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guard for the bundled offline KaTeX distribution: every recorded checksum must still match and
 * the renderer shell must not reach a CDN (only the fake local origin `https://katex.local/` is
 * allowed, which LatexRenderer serves from assets and blocks everything else).
 */
class KaTeXAssetsTest {
    @Test
    fun recordedChecksumsMatchBundledAssets() {
        val dir = locateKatexDir()
        val lines = File(dir, "assets-sha256.txt").readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        assertEquals(65, lines.size)

        for (line in lines) {
            val parts = line.split(Regex("\\s+"))
            assertEquals("malformed checksum line: $line", 2, parts.size)
            val expected = parts[0]
            val relative = parts[1]
            val file = File(dir, relative)
            assertTrue("missing bundled asset: $relative", file.isFile)
            assertEquals("checksum mismatch for $relative", expected, sha256(file))
        }
    }

    @Test
    fun rendererShellIsSelfContainedAndOffline() {
        val dir = locateKatexDir()
        val html = File(dir, "renderer.html").readText()
        assertTrue(html.contains("katex.min.js"))
        assertTrue(html.contains("katex.min.css"))
        assertFalse(html.contains("unpkg", ignoreCase = true))
        assertFalse(html.contains("jsdelivr", ignoreCase = true))

        val remoteUrls = Regex("https?://[^\\s\"'<>]+")
            .findAll(html)
            .map { it.value }
            .filterNot { it.startsWith("https://katex.local") }
            .toList()
        assertTrue("unexpected remote URLs in renderer shell: $remoteUrls", remoteUrls.isEmpty())

        listOf(
            "katex.min.js",
            "katex.min.css",
            "LICENSE",
            "provenance.json",
            "renderer.html",
            "assets-sha256.txt",
        ).forEach { name ->
            assertTrue("missing bundled file: $name", File(dir, name).isFile)
        }
        assertTrue("fonts directory missing", File(dir, "fonts").isDirectory)
    }

    private fun locateKatexDir(): File {
        val starts = buildList {
            runCatching {
                File(KaTeXAssetsTest::class.java.protectionDomain.codeSource.location.toURI())
            }.getOrNull()?.let(::add)
            System.getProperty("user.dir")?.let { add(File(it)) }
        }
        for (start in starts) {
            var dir: File? = start.absoluteFile
            var depth = 0
            while (dir != null && depth < 10) {
                for (relative in listOf("app/src/main/assets/katex", "src/main/assets/katex")) {
                    val candidate = File(dir, relative)
                    if (candidate.isDirectory) return candidate
                }
                dir = dir.parentFile
                depth += 1
            }
        }
        error("KaTeX assets directory not found from: ${starts.joinToString()}")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") {
            (it.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }
}

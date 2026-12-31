package com.example.dalyoko.data

import com.example.dalyoko.data.document.DocxCodec
import com.example.dalyoko.harness.sanitizeDiagnosticText
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgW1DocAndSanitizerRedJvmTest {

    @Test
    fun bug2ReadToMarkdownZipBombMediaRejectedInBoundedHeapChildJvm() {
        val dir = tempDir()
        try {
            val zip = File(dir, "bomb.docx")
            writeZip(
                zip,
                linkedMapOf(
                    "word/document.xml" to minimalDocXml().toByteArray(Charsets.UTF_8),
                    "word/media/payload.bin" to ByteArray(220 * 1024 * 1024),
                ),
            )
            assertTrue("zip bomb 压缩包本身应很小", zip.length() < 5L * 1024 * 1024)
            val (code, out, err) = runChildJvm(listOf("-Xmx64m"), listOf("read", zip.absolutePath))
            assertEquals("ZIP 炸弹超大解压体积应在流式读取中被干净拒绝（IllegalArgumentException）而不是 OOM 崩溃；exit=$code stdout=$out stderr=${err.take(800)}", 0, code)
            assertTrue("子进程应打印 EXPECTED_REJECTED：$out", out.contains("EXPECTED_REJECTED"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug2MarkdownToDocxTemplateZipBombRejectedInBoundedHeapChildJvm() {
        val dir = tempDir()
        try {
            val zip = File(dir, "tpl-bomb.docx")
            writeZip(
                zip,
                linkedMapOf(
                    "word/document.xml" to minimalDocXml().toByteArray(Charsets.UTF_8),
                    "word/embeddings/huge.bin" to ByteArray(220 * 1024 * 1024),
                ),
            )
            val (code, out, err) = runChildJvm(listOf("-Xmx96m"), listOf("tpl", zip.absolutePath))
            assertEquals("模板 ZIP 炸弹超大条目应在写入输出前干净拒绝而非 OOM；exit=$code stdout=$out stderr=${err.take(800)}", 0, code)
            assertTrue("子进程应打印 EXPECTED_REJECTED：$out", out.contains("EXPECTED_REJECTED"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug11DocxEscStripsNoncharactersAndLoneSurrogatesAndKeepsValidEmoji() {
        val out = ByteArrayOutputStream()
        DocxCodec.markdownToDocx("开头 \uFFFE 中段 \uFFFF 孤立\uD800与\uDC00 结束 笑脸 😀 正常控制符\u0001剔除", out)
        val docXmlBytes = readZipEntries(out.toByteArray())["word/document.xml"]
            ?: error("missing word/document.xml")
        val xml = String(docXmlBytes, Charsets.UTF_8)
        assertFalse("XML 不能包含 U+FFFE 非字符", xml.contains('\uFFFE'))
        assertFalse("XML 不能包含 U+FFFF 非字符", xml.contains('\uFFFF'))
        assertTrue("合法代理对 emoji 应保留", xml.contains("😀"))
        assertFalse("ASCII 非法控制字符应剔除", xml.contains('\u0001'))
    }

    @Test
    fun bug4JsonQuotedSecretsAndXApiKeyHeaderAreRedacted() {
        val raw = buildString {
            appendLine("""{"apiKey": "json-secret-value-123456", "password": "json-pw-secret-789", "token": "tok-json-secret-555"}""")
            appendLine("x-api-key: anth-header-secret-ABCDEF123456")
            appendLine("""{"x-api-key": "anth-json-header-secret-999"}""")
            appendLine("Authorization: Bearer header-bearer-secret-777")
            appendLine("""{"Authorization": "Bearer json-bearer-secret-888"}""")
        }
        val out = sanitizeDiagnosticText(raw)
        for (secret in listOf(
            "json-secret-value-123456", "json-pw-secret-789", "tok-json-secret-555",
            "anth-header-secret-ABCDEF123456", "anth-json-header-secret-999",
            "header-bearer-secret-777", "json-bearer-secret-888",
        )) {
            assertFalse("脱敏后仍泄露 [$secret]：\n$out", out.contains(secret))
        }
        assertTrue("应包含脱敏占位符", out.contains("<REDACTED"))
    }

    @Test
    fun bug4NewTokenPrefixesAndNonUsersPathsAreRedacted() {
        val raw = listOf(
            "gemini=AIzaSyD1234567890abcdefghijklmnopqrst",
            "gh=ghp_abcdefghijklmnopqrst1234567890",
            "ghpat=github_pat_11ABCDEFGHIJ_abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG",
            "aws=AKIAIOSFODNN7EXAMPLE",
            "jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyMTIzIn0.signature-part-9999",
            "win=D:\\Elhsin\\机密目录\\密码清单.txt",
            "posix1=/Users/jingyi/private/notes.txt",
            "posix2=/home/bob/秘密/backup.txt",
        ).joinToString("\n")
        val out = sanitizeDiagnosticText(raw)
        for (secret in listOf(
            "AIzaSyD1234567890", "ghp_abcdefghijklmnop", "github_pat_11ABCDEFGHIJ",
            "AKIAIOSFODNN7EXAMPLE", "eyJhbGciOiJIUzI1NiJ9",
            "Elhsin", "机密目录", "密码清单", "jingyi", "private", "bob", "秘密", "backup.txt",
        )) {
            assertFalse("脱敏后仍泄露 [$secret]：\n$out", out.contains(secret))
        }
    }

    private fun runChildJvm(jvmArgs: List<String>, mainArgs: List<String>): Triple<Int, String, String> {
        val javaExe = File(System.getProperty("java.home"), "bin/java.exe").let { f -> if (f.isFile) f else File(System.getProperty("java.home"), "bin/java") }
        val cp = System.getProperty("java.class.path")
        val cmd = listOf(javaExe.absolutePath) + jvmArgs + listOf("-cp", cp, AgW1DocAndSanitizerRedJvmTest::class.java.name) + mainArgs
        val pb = ProcessBuilder(cmd).redirectErrorStream(false)
        val p = pb.start()
        val outText = p.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val errText = p.errorStream.bufferedReader(Charsets.UTF_8).readText()
        val finished = p.waitFor(60, TimeUnit.SECONDS)
        if (!finished) {
            p.destroyForcibly()
            error("child JVM timed out; stdout=$outText stderr=$errText")
        }
        return Triple(p.exitValue(), outText, errText)
    }

    private fun minimalDocXml(): String =
        """<?xml version="1.0" encoding="UTF-8"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>正常正文</w:t></w:r></w:p></w:body></w:document>"""

    private fun writeZip(file: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(file.outputStream().buffered()).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
    }

    private fun readZipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val map = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) map[e.name] = zis.readBytes()
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        return map
    }

    private fun tempDir(): File =
        File(System.getProperty("java.io.tmpdir"), "ag-w1-doc-${UUID.randomUUID()}").apply { mkdirs() }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val mode = args[0]
            val bytes = File(args[1]).readBytes()
            try {
                if (mode == "read") {
                    DocxCodec.readToMarkdown(ByteArrayInputStream(bytes))
                } else {
                    DocxCodec.markdownToDocx("# 标题\n\n正文", ByteArrayOutputStream(), ByteArrayInputStream(bytes))
                }
                println("UNEXPECTED_SUCCESS")
            } catch (e: IllegalArgumentException) {
                println("EXPECTED_REJECTED:" + (e.message ?: ""))
            }
        }
    }
}

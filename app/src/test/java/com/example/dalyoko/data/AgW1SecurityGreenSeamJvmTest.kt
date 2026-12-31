package com.example.dalyoko.data

import com.example.dalyoko.data.backup.DalyokoBackupCrypto
import com.example.dalyoko.data.document.DocxCodec
import com.example.dalyoko.harness.sanitizeDiagnosticText
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgW1SecurityGreenSeamJvmTest {

    @Test
    fun cryptoSweepHelperOnlyDeletesOldExactTargetTmpAndNeverMutatesCallerPassword() = runBlocking {
        val dir = File(System.getProperty("java.io.tmpdir"), "ag-w1-seam-crypto-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val target = File(dir, "t.dalyoko")
            val oldTmp = File(dir, "t.dalyoko.dec-aaaa.tmp").apply {
                writeText("old")
                setLastModified(System.currentTimeMillis() - 3_600_000L)
            }
            val freshTmp = File(dir, "t.dalyoko.dec-bbbb.tmp").apply {
                writeText("fresh")
                setLastModified(System.currentTimeMillis())
            }
            val notTmp = File(dir, "t.dalyoko.dec-cccc.bin").apply {
                writeText("not-tmp")
                setLastModified(System.currentTimeMillis() - 3_600_000L)
            }
            val removed = DalyokoBackupCrypto.sweepStaleTempFilesForTest(target, ".dec-")
            assertEquals(1, removed)
            assertFalse(oldTmp.exists())
            assertTrue(freshTmp.exists())
            assertTrue(notTmp.exists())

            val plain = File(dir, "p.dalyoko").apply { writeBytes(ByteArray(3000) { (it % 31).toByte() }) }
            val enc = File(dir, "p.enc")
            val pwd = "my-password-12345".toCharArray()
            val pwdCopy = pwd.copyOf()
            assertTrue(DalyokoBackupCrypto.encryptFileToEncrypted(plain, enc, pwd).ok)
            assertTrue("加密绝不能修改调用方传入的密码数组", pwd.contentEquals(pwdCopy))
            val out = File(dir, "p.out")
            assertTrue(DalyokoBackupCrypto.decryptEncryptedToPlain(enc, out, pwd).ok)
            assertTrue("解密绝不能修改调用方传入的密码数组", pwd.contentEquals(pwdCopy))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun docxDtdOrDoctypeIsRejectedStrictlyOnJvmRuntime() {
        val xml = """<?xml version="1.0"?><!DOCTYPE w:document [<!ENTITY xxe "INJECTED">]><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body></w:document>"""
        val zipBytes = java.io.ByteArrayOutputStream().also { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("word/document.xml"))
                zos.write(xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()
        try {
            val out = DocxCodec.readToMarkdown(ByteArrayInputStream(zipBytes))
            assertFalse("DOCTYPE 内实体绝不能展开", out.contains("INJECTED"))
            fail("带 DOCTYPE 的文档必须被拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("Word") || e.message.orEmpty().contains("XML"))
        }
    }

    @Test
    fun sanitizerKeepsBenignFieldsAndProducesCleanQuotedJson() {
        val out = sanitizeDiagnosticText("""{"apiKey": "secret-value-123", "token": "tok-secret-456"} versionName=8.6.2 status=OK""")
        assertTrue(out.contains("versionName=8.6.2"))
        assertTrue(out.contains("status=OK"))
        assertFalse(out.contains("secret-value-123"))
        assertFalse(out.contains("tok-secret-456"))
        assertTrue(out.contains("\"<REDACTED>\"") || out.contains("'<REDACTED>'") || out.contains("<REDACTED>"))
    }
}

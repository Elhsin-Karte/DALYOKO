package com.example.dalyoko.data.backup

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V832BackupCryptoAndHealthJvmTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun tempDir(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "dalyoko-crypto-test-${UUID.randomUUID()}").apply { mkdirs() }
        return dir
    }

    @Test
    fun cryptoRoundTripProducesAuthenticatedBinaryAndDecryptsExactBytes() = runBlocking {
        val dir = tempDir()
        try {
            val plain = File(dir, "plain.dalyoko")
            val canary = "绝密对话正文哨兵_CANARY_ENC_77441"
            val content = (canary.repeat(3000) + "附件原始字节").toByteArray(Charsets.UTF_8) + ByteArray(50_000) { (it % 251).toByte() }
            plain.writeBytes(content)
            val enc = File(dir, "enc.dalyoko.enc")
            val pwd = "correct-horse-battery-99".toCharArray()

            val encRes = DalyokoBackupCrypto.encryptFileToEncrypted(plain, enc, pwd)
            assertTrue("加密导出应成功：${encRes.reason}", encRes.ok)
            assertTrue(DalyokoBackupCrypto.isEncryptedBackupFile(enc))
            assertFalse(DalyokoBackupCrypto.isEncryptedBackupFile(plain))
            assertTrue("加密文件应带格式头与 GCM 认证开销，长度大于原始明文：enc=${enc.length()} plain=${plain.length()}", enc.length() > plain.length())
            val rawEnc = enc.readBytes()
            assertFalse("加密后的原始文件字节绝不能包含明文中文哨兵", String(rawEnc, Charsets.ISO_8859_1).contains(canary))
            val encBytesStr = String(rawEnc, Charsets.UTF_8)
            assertFalse("UTF-8 解码也不应找到明文哨兵", encBytesStr.contains(canary))

            val decOut = File(dir, "decrypted.dalyoko")
            val decRes = DalyokoBackupCrypto.decryptEncryptedToPlain(enc, decOut, pwd.copyOf())
            assertTrue("正确密码解密应成功：${decRes.reason}", decRes.ok)
            assertEquals(sha(content), sha(decOut.readBytes()))
            assertEquals(content.size.toLong(), decRes.bytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cryptoWrongPasswordFailsFastAndLeavesDestAndSourceUntouched() = runBlocking {
        val dir = tempDir()
        try {
            val plain = File(dir, "plain2.dalyoko").apply { writeBytes("秘密内容".repeat(1000).toByteArray(Charsets.UTF_8)) }
            val enc = File(dir, "enc2.dalyoko.enc")
            assertTrue(DalyokoBackupCrypto.encryptFileToEncrypted(plain, enc, "right-password-888".toCharArray()).ok)
            val encShaBefore = sha(enc.readBytes())

            val dest = File(dir, "existing-dest.dalyoko").apply { writeText("KEEP_EXISTING_DEST_BYTES") }
            val bad = DalyokoBackupCrypto.decryptEncryptedToPlain(enc, dest, "wrong-password-999".toCharArray())
            assertFalse("错误密码必须解密失败", bad.ok)
            assertTrue("失败原因应提示密码错误或密文损坏：${bad.reason}", bad.reason.contains("密码") || bad.reason.contains("损坏"))
            assertEquals("失败后已有目标文件不得被覆盖破坏", "KEEP_EXISTING_DEST_BYTES", dest.readText())
            assertEquals("原始加密文件字节必须保持不变", encShaBefore, sha(enc.readBytes()))

            val shortPwd = DalyokoBackupCrypto.encryptFileToEncrypted(plain, File(dir, "short.enc"), "123".toCharArray())
            assertFalse("过短密码应被拒绝加密", shortPwd.ok)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cryptoTamperedCiphertextOrHeaderFailsGcmAuthentication() = runBlocking {
        val dir = tempDir()
        try {
            val plain = File(dir, "p3.dalyoko").apply { writeBytes(ByteArray(100_000) { (it * 7 % 256).toByte() }) }
            val enc = File(dir, "e3.dalyoko.enc")
            assertTrue(DalyokoBackupCrypto.encryptFileToEncrypted(plain, enc, "password-tamper-test".toCharArray()).ok)
            val orig = enc.readBytes()

            val tamperedBody = orig.copyOf().also { it[it.size - 20] = (it[it.size - 20].toInt() xor 0x40).toByte() }
            val tamFile = File(dir, "tampered-body.enc").apply { writeBytes(tamperedBody) }
            val r1 = DalyokoBackupCrypto.decryptEncryptedToPlain(tamFile, File(dir, "out1.bin"), "password-tamper-test".toCharArray())
            assertFalse("密文尾部/Tag 篡改 1 字节必须认证失败", r1.ok)
            assertFalse(File(dir, "out1.bin").exists())

            val tamperedIv = orig.copyOf().also { idx -> idx[45] = (idx[45].toInt() xor 0x01).toByte() }
            val tamIvFile = File(dir, "tampered-iv.enc").apply { writeBytes(tamperedIv) }
            val r2 = DalyokoBackupCrypto.decryptEncryptedToPlain(tamIvFile, File(dir, "out2.bin"), "password-tamper-test".toCharArray())
            assertFalse("头部 IV/盐被篡改也必须认证失败", r2.ok)
            assertFalse(File(dir, "out2.bin").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cryptoRejectsHostileHeaderIterationCountBeforeExpensiveKdf() = runBlocking {
        val dir = tempDir()
        try {
            val f = File(dir, "hostile.enc")
            val bytes = java.io.ByteArrayOutputStream().apply {
                write(DalyokoBackupCrypto.MAGIC)
                write(byteArrayOf(0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()))
                write(ByteArray(16))
                write(ByteArray(12))
                write(ByteArray(64))
            }.toByteArray()
            f.writeBytes(bytes)
            val t0 = System.currentTimeMillis()
            val res = DalyokoBackupCrypto.decryptEncryptedToPlain(f, File(dir, "hostile.out"), "password-12345".toCharArray())
            val dt = System.currentTimeMillis() - t0
            assertFalse(res.ok)
            assertTrue("拒绝伪造超大迭代次数头部应在 5 秒内快速失败（实际 ${dt}ms）", dt < 5_000L)
            assertTrue("原因应说明头部参数非法：${res.reason}", res.reason.contains("迭代") || res.reason.contains("头部") || res.reason.contains("参数"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun backupHealthSummaryComputesDaysNewCountsAndAdviceBranches() {
        val now = 1_000_000_000_000L
        val never = summarizeBackupHealth(BackupHealthState(null, 100, 10, 34, now))
        assertNull(never.daysSinceLast)
        assertTrue(never.lastBackupLabel.contains("从未备份"))
        assertTrue(never.advice.contains("备份"))

        val stored7Days = StoredBackupHealth(
            lastSuccessAtMs = now - 7L * 86_400_000L, messageCount = 11_000L, attachmentCount = 82L,
            conversationCount = 25, integrityVerifiedAtDestination = true, encrypted = false,
        )
        val s7 = summarizeBackupHealth(BackupHealthState(stored7Days, 11_462L, 100L, 34, now))
        assertEquals(7L, s7.daysSinceLast)
        assertEquals(462L, s7.newMessagesSince)
        assertEquals(18L, s7.newAttachmentsSince)
        assertTrue(s7.lastBackupLabel.contains("7 天前"))
        assertTrue(s7.newItemsLabel.contains("462") && s7.newItemsLabel.contains("18"))
        assertTrue(s7.integrityLabel.contains("已验证"))
        assertTrue(s7.workspaceLabel.contains("34"))
        assertTrue(s7.fullText.contains("7 天前") && s7.fullText.contains("462"))

        val shrunk = summarizeBackupHealth(BackupHealthState(stored7Days, 10_000L, 50L, 10, now))
        assertEquals("计数变小时新增数下限应为 0 而非负数", 0L, shrunk.newMessagesSince)
        assertEquals(0L, shrunk.newAttachmentsSince)

        val unverified = summarizeBackupHealth(
            BackupHealthState(stored7Days.copy(lastSuccessAtMs = now - 2L * 86_400_000L, integrityVerifiedAtDestination = false), 11_000L, 82L, 0, now),
        )
        assertEquals(2L, unverified.daysSinceLast)
        assertTrue("未完成目标回读验证时应如实标注而非已验证：${unverified.integrityLabel}", !unverified.integrityLabel.contains("已验证") || unverified.integrityLabel.contains("未"))
    }
}

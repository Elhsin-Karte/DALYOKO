package com.example.dalyoko.data.backup

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgW1CryptoTempRedJvmTest {

    @Test
    fun bug3StaleDecryptTempOrphansSweptBeforeDecryptWithoutTouchingUnrelatedFiles() = runBlocking {
        val dir = File(System.getProperty("java.io.tmpdir"), "ag-w1-crypto-dec-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val plain = File(dir, "src.dalyoko").apply { writeBytes("机密聊天正文-测试".repeat(5000).toByteArray(Charsets.UTF_8)) }
            val enc = File(dir, "src.dalyoko.enc")
            val pwd = "password-12345678".toCharArray()
            assertTrue(DalyokoBackupCrypto.encryptFileToEncrypted(plain, enc, pwd).ok)

            val dest = File(dir, "restored.dalyoko")
            val orphan = File(dir, dest.name + ".dec-00000000-1111-2222-3333-444444444444.tmp").apply {
                writeText("UNAUTHENTICATED_ORPHAN_PLAINTEXT")
                setLastModified(System.currentTimeMillis() - 3_600_000L)
            }
            val unrelated = File(dir, "user-notes.tmp").apply { writeText("KEEP_USER_TMP") }
            val decPrefixOtherTarget = File(dir, "other.dalyoko.dec-00000000-1111-2222-3333-555555555555.tmp").apply {
                writeText("OTHER_TARGET_FILE")
                setLastModified(System.currentTimeMillis() - 3_600_000L)
            }

            val res = DalyokoBackupCrypto.decryptEncryptedToPlain(enc, dest, pwd)
            assertTrue("解密本身应成功：${res.reason}", res.ok)
            assertFalse("旧进程断电遗留的同目标 .dec-*.tmp 伪造明文文件必须被清理", orphan.exists())
            assertTrue("不相关的用户 .tmp 文件绝不能被误删", unrelated.exists() && unrelated.readText() == "KEEP_USER_TMP")
            assertTrue("其他目标文件名的 .tmp 不能被跨目标误删（保护并发操作）", decPrefixOtherTarget.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug3StaleEncryptPartTempOrphansSweptBeforeEncryptWithoutTouchingUnrelatedFiles() = runBlocking {
        val dir = File(System.getProperty("java.io.tmpdir"), "ag-w1-crypto-enc-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val plain = File(dir, "plain2.dalyoko").apply { writeBytes("backup body".repeat(2000).toByteArray(Charsets.UTF_8)) }
            val outEnc = File(dir, "out2.dalyoko.enc")
            val stalePart = File(dir, outEnc.name + ".part-99999999-1111-2222-3333-444444444444.tmp").apply {
                writeBytes(ByteArray(1024) { 0x55 })
                setLastModified(System.currentTimeMillis() - 3_600_000L)
            }
            val keepTmp = File(dir, "keep-me.part-custom.tmp").apply { writeText("KEEP") }

            val res = DalyokoBackupCrypto.encryptFileToEncrypted(plain, outEnc, "password-87654321".toCharArray())
            assertTrue("加密本身应成功：${res.reason}", res.ok)
            assertFalse("旧进程中断遗留的同目标 .part-*.tmp 临时密文碎片应被清理", stalePart.exists())
            assertTrue("名称不同的用户文件不应被误删", keepTmp.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}

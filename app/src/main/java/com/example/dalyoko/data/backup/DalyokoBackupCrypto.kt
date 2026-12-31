package com.example.dalyoko.data.backup

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CryptoResult(
    val ok: Boolean,
    val reason: String = "",
    val bytes: Long = 0L,
)

object DalyokoBackupCrypto {
    val MAGIC: ByteArray = byteArrayOf('D'.code.toByte(), 'L'.code.toByte(), 'Y'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'C'.code.toByte(), '1'.code.toByte())
    const val PBKDF2_ITERATIONS: Int = 210_000
    const val MIN_PASSWORD_LENGTH: Int = 8

    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val HEADER_LEN = 7 + 4 + SALT_LEN + IV_LEN
    private const val MIN_ITERATIONS = 50_000
    private const val MAX_ITERATIONS = 1_000_000
    private const val CHUNK = 64 * 1024

    private val random = SecureRandom()

    fun isEncryptedBackupFile(file: File): Boolean {
        if (!file.isFile || file.length() < HEADER_LEN + 16) return false
        return runCatching {
            file.inputStream().buffered().use { input ->
                val head = ByteArray(MAGIC.size)
                var off = 0
                while (off < head.size) {
                    val n = input.read(head, off, head.size - off)
                    if (n < 0) return@runCatching false
                    off += n
                }
                head.contentEquals(MAGIC)
            }
        }.getOrDefault(false)
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val copy = password.copyOf()
        try {
            val spec = PBEKeySpec(copy, salt, iterations, 256)
            try {
                val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                val rawKey = factory.generateSecret(spec).encoded
                try {
                    return SecretKeySpec(rawKey, "AES")
                } finally {
                    rawKey.fill(0)
                }
            } finally {
                spec.clearPassword()
            }
        } finally {
            copy.fill('\u0000')
        }
    }

    private const val STALE_TEMP_MIN_AGE_MS = 10L * 60L * 1000L

    internal fun sweepStaleTempFilesForTest(target: File, marker: String): Int = sweepStaleTempFiles(target, marker)

    private fun sweepStaleTempFiles(target: File, marker: String): Int {
        val parent = target.absoluteFile.parentFile ?: return 0
        val prefix = target.name + marker
        val now = System.currentTimeMillis()
        val files = parent.listFiles() ?: return 0
        var removed = 0
        for (f in files) {
            if (!f.isFile) continue
            if (!f.name.startsWith(prefix) || !f.name.endsWith(".tmp")) continue
            val modified = f.lastModified()
            if (modified <= 0L || now - modified >= STALE_TEMP_MIN_AGE_MS) {
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            }
        }
        return removed
    }

    private fun headerBytes(iterations: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(HEADER_LEN)
        out.write(MAGIC)
        out.write((iterations ushr 24) and 0xff)
        out.write((iterations ushr 16) and 0xff)
        out.write((iterations ushr 8) and 0xff)
        out.write(iterations and 0xff)
        out.write(salt)
        out.write(iv)
        return out.toByteArray()
    }

    private fun readExact(input: java.io.InputStream, len: Int): ByteArray? {
        val b = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(b, off, len - off)
            if (n < 0) return null
            off += n
        }
        return b
    }

    private fun atomicReplace(tmp: File, dest: File) {
        try {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    suspend fun encryptFileToEncrypted(plainFile: File, outEncryptedFile: File, password: CharArray): CryptoResult =
        withContext(Dispatchers.IO) {
            if (password.size < MIN_PASSWORD_LENGTH) {
                return@withContext CryptoResult(false, "密码长度至少需 ${MIN_PASSWORD_LENGTH} 位，已拒绝加密")
            }
            if (!plainFile.isFile) {
                return@withContext CryptoResult(false, "待加密明文备份文件不存在")
            }
            val parent = outEncryptedFile.absoluteFile.parentFile ?: return@withContext CryptoResult(false, "输出路径无父目录")
            if (!parent.exists() && !parent.mkdirs()) return@withContext CryptoResult(false, "无法创建输出目录")
            sweepStaleTempFiles(outEncryptedFile, ".part-")
            val tmp = File(parent, outEncryptedFile.name + ".part-${UUID.randomUUID()}.tmp")
            try {
                val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
                val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
                val key = deriveKey(password, salt, PBKDF2_ITERATIONS)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
                val header = headerBytes(PBKDF2_ITERATIONS, salt, iv)
                cipher.updateAAD(header)

                var plainCount = 0L
                tmp.outputStream().buffered(CHUNK).use { output ->
                    output.write(header)
                    plainFile.inputStream().buffered(CHUNK).use { input ->
                        val buf = ByteArray(CHUNK)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                val enc = cipher.update(buf, 0, n)
                                if (enc != null && enc.isNotEmpty()) output.write(enc)
                                plainCount += n
                            }
                        }
                    }
                    val tail = cipher.doFinal()
                    if (tail.isNotEmpty()) output.write(tail)
                    output.flush()
                }
                atomicReplace(tmp, outEncryptedFile)
                CryptoResult(true, "PBKDF2 + AES-GCM 加密完成", plainCount)
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                CryptoResult(false, "加密失败（未改动原文件）：${e.javaClass.simpleName}")
            }
        }

    suspend fun decryptEncryptedToPlain(encryptedFile: File, destPlainFile: File, password: CharArray): CryptoResult =
        withContext(Dispatchers.IO) {
            if (!encryptedFile.isFile) return@withContext CryptoResult(false, "加密备份文件不存在")
            if (!isEncryptedBackupFile(encryptedFile)) return@withContext CryptoResult(false, "不是 DALYOKO 加密备份格式（缺少文件头标识）")
            if (password.size < MIN_PASSWORD_LENGTH) return@withContext CryptoResult(false, "密码长度至少需 ${MIN_PASSWORD_LENGTH} 位")

            try {
                encryptedFile.inputStream().buffered(CHUNK).use { input ->
                    val head = readExact(input, HEADER_LEN)
                        ?: return@withContext CryptoResult(false, "备份文件头长度不足")
                    val iterations = ((head[7].toInt() and 0xff) shl 24) or
                        ((head[8].toInt() and 0xff) shl 16) or
                        ((head[9].toInt() and 0xff) shl 8) or
                        (head[10].toInt() and 0xff)
                    if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
                        return@withContext CryptoResult(false, "备份头部参数非法：PBKDF2 迭代次数超出允许范围")
                    }
                    val salt = head.copyOfRange(11, 11 + SALT_LEN)
                    val iv = head.copyOfRange(11 + SALT_LEN, HEADER_LEN)
                    val key = deriveKey(password, salt, iterations)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                    cipher.updateAAD(head)

                    val parent = destPlainFile.absoluteFile.parentFile ?: return@withContext CryptoResult(false, "目标路径无父目录")
                    if (!parent.exists() && !parent.mkdirs()) return@withContext CryptoResult(false, "无法创建目标目录")
                    // Streaming GCM trade-off: unauthenticated update() bytes go only to our tmp file, never dest, until doFinal() verifies tag.
                    // Best-effort sweep of old orphaned same-target temp files from power loss / SIGKILL (only >=10 min old, never other targets).
                    sweepStaleTempFiles(destPlainFile, ".dec-")
                    val tmp = File(parent, destPlainFile.name + ".dec-${UUID.randomUUID()}.tmp")
                    try {
                        var plainCount = 0L
                        tmp.outputStream().buffered(CHUNK).use { output ->
                            val buf = ByteArray(CHUNK)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) {
                                    val dec = cipher.update(buf, 0, n)
                                    if (dec != null && dec.isNotEmpty()) {
                                        output.write(dec)
                                        plainCount += dec.size
                                    }
                                }
                            }
                            val tail = cipher.doFinal()
                            if (tail != null && tail.isNotEmpty()) {
                                output.write(tail)
                                plainCount += tail.size
                            }
                            output.flush()
                        }
                        atomicReplace(tmp, destPlainFile)
                        CryptoResult(true, "解密并认证通过", plainCount)
                    } catch (e: Exception) {
                        runCatching { tmp.delete() }
                        val isAuth = e is AEADBadTagException || e is javax.crypto.BadPaddingException
                        CryptoResult(false, if (isAuth) "密码错误或备份文件已损坏（GCM 认证未通过），未写入目标文件" else "解密失败（文件损坏或读写异常）：${e.javaClass.simpleName}")
                    }
                }
            } catch (e: AEADBadTagException) {
                CryptoResult(false, "密码错误或备份文件已损坏（GCM 认证未通过），未写入目标文件")
            } catch (e: javax.crypto.BadPaddingException) {
                CryptoResult(false, "密码错误或备份文件已损坏，未写入目标文件")
            } catch (e: Exception) {
                CryptoResult(false, "解密失败（文件损坏或格式参数异常）：${e.javaClass.simpleName}")
            }
        }
}

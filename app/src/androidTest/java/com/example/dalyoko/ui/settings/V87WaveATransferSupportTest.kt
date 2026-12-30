package com.example.dalyoko.ui.settings

import android.content.Context
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveATransferSupportTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun copyUriToCacheSelfCleaningDeletesPartialFileOnIoFailureLimitAndCancellation(): Unit = runBlocking {
        val prefixUri = Uri.parse("test://fake-backup")
        val cache = context.cacheDir
        val before = cache.listFiles()?.mapTo(HashSet()) { it.name } ?: emptySet()
        try {
            // 1. Mid-copy IOException after ~200 KiB written
            val big = ByteArray(256 * 1024) { (it % 127).toByte() }
            val failingIn = object : FilterInputStream(ByteArrayInputStream(big)) {
                var served = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n > 0) {
                        served += n
                        if (served > 100 * 1024) throw IOException("simulated source disconnect mid-copy")
                    }
                    return n
                }
            }
            val err = runCatching {
                copyUriToCacheSelfCleaning(context, prefixUri, ".dalyoko-full.zip", openInput = { failingIn })
            }.exceptionOrNull()
            assertTrue("IO 异常必须向上抛出，实际 $err", err is IOException)
            val after1 = cache.listFiles()?.map { it.name }?.toSet() ?: emptySet()
            assertEquals("读取中途失败后缓存目录绝不能留下 picked-mig 半成品", before, after1)

            // 2. Size limit exceeded (small cap so test fast, same logic branch as 8 GiB cap)
            val errLimit = runCatching {
                copyUriToCacheSelfCleaning(context, prefixUri, ".dalyoko-full.zip", maxBytes = 4096L, openInput = { ByteArrayInputStream(big) })
            }.exceptionOrNull()
            assertTrue(errLimit is IOException)
            assertEquals("超过上限后也不能留下半成品文件", before, cache.listFiles()?.map { it.name }?.toSet())

            // 3. Cancellation during read -> CancellationException rethrown (not wrapped) and partial file deleted
            val cancelIn = object : FilterInputStream(ByteArrayInputStream(big)) {
                var served = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n > 0) {
                        served += n
                        if (served > 50 * 1024) throw CancellationException("user closed dialog mid-copy")
                    }
                    return n
                }
            }
            val errCancel = runCatching {
                copyUriToCacheSelfCleaning(context, prefixUri, ".dalyoko-full.zip", openInput = { cancelIn })
            }.exceptionOrNull()
            assertTrue("取消异常必须原样向上传播而不是被吞，实际 $errCancel", errCancel is CancellationException)
            assertEquals("取消后也不能留下半成品文件", before, cache.listFiles()?.map { it.name }?.toSet())
        } finally {
            // clean any stray created by test
            cache.listFiles()?.forEach { f -> if (f.name.startsWith("picked-mig-") && f.name !in before) runCatching { f.delete() } }
        }
        Unit
    }

    @Test
    fun writeFileToUriShaVerifiedRejectsEqualLengthByteCorruptionAndMissingReadback(): Unit = runBlocking {
        val src = File(context.cacheDir, "src-${UUID.randomUUID()}.zip")
        src.writeText("ABCDEFGH-0123456789")
        try {
            val sink = ByteArrayOutputStream()
            // 1. Same length but middle byte flipped in readback
            val flipped = src.readBytes().apply { this[5] = (this[5].toInt() xor 0xFF).toByte() }
            val rCorrupt = writeFileToUriShaVerified(
                src, Uri.parse("test://out"),
                openOutput = { ByteArrayOutputStream() },
                openInput = { ByteArrayInputStream(flipped) },
            )
            assertFalse("等长单字节损坏绝不能通过校验（REG-14）", rCorrupt.ok)
            assertTrue(rCorrupt.reason.contains("SHA-256"))

            // 2. Truncated readback
            val rShort = writeFileToUriShaVerified(
                src, Uri.parse("test://out"),
                openOutput = { ByteArrayOutputStream() },
                openInput = { ByteArrayInputStream(src.readBytes().copyOf(src.length().toInt() - 2)) },
            )
            assertFalse(rShort.ok)

            // 3. Provider does not support readback -> must NOT claim full verification success
            val rNoRead = writeFileToUriShaVerified(
                src, Uri.parse("test://out"),
                openOutput = { ByteArrayOutputStream() },
                openInput = { null },
            )
            assertFalse(rNoRead.ok)
            assertTrue(rNoRead.reason.contains("回读"))

            // 4. Exact content written & read back -> ok == true
            val good = writeFileToUriShaVerified(
                src, Uri.parse("test://out"),
                openOutput = { sink },
                openInput = { ByteArrayInputStream(sink.toByteArray()) },
            )
            assertTrue("正常写入且内容一致时必须返回 ok=true：${good.reason}", good.ok)
        } finally {
            src.delete()
        }
        Unit
    }

    @Test
    fun reduceVerifiedSelectionNeverRestoresOldFileAndPreservesRetryTargetFile(): Unit = runBlocking {
        val dir = File(context.cacheDir, "sel-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val a = File(dir, "A.zip").apply { writeText("valid-A") }
            val b = File(dir, "B-bad.zip").apply { writeText("bad-B") }
            val retry = File(dir, "retry-pref.zip").apply { writeText("partial-pref-source") }

            // A verified -> then B fails (verifiedNow = null): new current is null (buttons hidden), A file scheduled for deletion
            val (afterB, del1) = reduceVerifiedSelection(a, null, null)
            assertNull("合法 A 后选坏 B 绝不能再提供 A 的恢复按钮", afterB)
            assertEquals(a, del1)
            del1?.delete()

            // Legal A -> legal B: only B selected and old A selected for deletion
            val a2 = File(dir, "A2.zip").apply { writeText("valid-A2") }
            val (afterB2, delA) = reduceVerifiedSelection(a2, b, null)
            assertEquals(b, afterB2)
            assertEquals(a2, delA)
            delA?.delete()
            assertFalse(a2.exists())

            // Preserve file (partial preference retry target) is never deleted by selection change
            val (_, delRetry) = reduceVerifiedSelection(retry, null, retry)
            assertNull(delRetry)
            assertTrue("偏好重试仍引用的文件不能被清理误删", retry.exists())
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }
}

package com.example.dalyoko.data

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.KeyStore
import java.security.InvalidKeyException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApiKeyInvalidatedResaveRedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun cleanAliasOnly(profileId: String) {
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val alias = "daleko.provider.${profileId}.api_key"
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }

    @Test
    fun c6_resaveAfterKeyPermanentlyInvalidatedMustRebuildAliasAndSucceed() {
        val store = ApiKeyStore(context)
        val pid = "c6a_" + System.currentTimeMillis()
        try {
            store.clear(pid)
            store.save("OLD_SECRET_KEY_111", pid)
            val vBefore = store.credentialVersion(pid).toLong()

            val attempts = AtomicInteger(0)
            store.encryptCipherInitHookForTest = { cipher, key ->
                val n = attempts.incrementAndGet()
                if (n == 1) {
                    throw KeyPermanentlyInvalidatedException("simulated permanent invalidation on existing keystore alias")
                } else {
                    cipher.init(Cipher.ENCRYPT_MODE, key)
                }
            }
            val res = runCatching { store.save("NEW_SECRET_KEY_222", pid) }
            store.encryptCipherInitHookForTest = null

            assertTrue(
                "按界面提示在密钥永久失效后重新输入 API Key 应自动删除失效别名并重建密钥成功，实际异常=${res.exceptionOrNull()?.javaClass?.simpleName}: ${res.exceptionOrNull()?.message}",
                res.isSuccess,
            )
            assertEquals("重存成功后必须能用新密钥真实解密读回新 Key", "NEW_SECRET_KEY_222", store.load(pid))
            assertEquals("自愈重存版本号必须且只递增 1 次", vBefore + 1L, store.credentialVersion(pid).toLong())
            assertTrue("重存后槽位有效", store.hasKey(pid))
            assertEquals("首次失效异常 + 重建后第二次成功初始化共 2 次尝试", 2, attempts.get())
        } finally {
            store.encryptCipherInitHookForTest = null
            runCatching { store.clear(pid) }
            cleanAliasOnly(pid)
        }
    }

    @Test
    fun c6_nonInvalidationKeyFailureMustNotDeleteAliasOrOverwriteOldSecret() {
        val store = ApiKeyStore(context)
        val pid = "c6b_" + System.currentTimeMillis()
        try {
            store.clear(pid)
            store.save("KEEP_ME_ORIGINAL", pid)
            val vBefore = store.credentialVersion(pid).toLong()

            store.encryptCipherInitHookForTest = { _, _ ->
                throw InvalidKeyException("generic non-permanent invalid key test failure")
            }
            val res = runCatching { store.save("SHOULD_FAIL_NOT_OVERWRITE", pid) }
            store.encryptCipherInitHookForTest = null

            assertTrue("非永久失效的普通 InvalidKeyException 不应被静默吞掉，save 必须报错", res.isFailure)
            assertEquals("失败的保存绝不能覆盖原有可用密钥", "KEEP_ME_ORIGINAL", store.load(pid))
            assertEquals("失败保存不得递增版本号", vBefore, store.credentialVersion(pid).toLong())
        } finally {
            store.encryptCipherInitHookForTest = null
            runCatching { store.clear(pid) }
            cleanAliasOnly(pid)
        }
    }

    @Test
    fun c6_normalSaveLoadAndClearVersionSemanticsUnchanged() {
        val store = ApiKeyStore(context)
        val pid = "c6c_" + System.currentTimeMillis()
        try {
            store.clear(pid)
            assertFalse(store.hasKey(pid))
            store.save("first-key-1", pid)
            val v1 = store.credentialVersion(pid).toLong()
            assertEquals("first-key-1", store.load(pid))
            store.save("second-key-2", pid)
            val v2 = store.credentialVersion(pid).toLong()
            assertEquals(v1 + 1L, v2)
            assertEquals("second-key-2", store.load(pid))
            store.clear(pid)
            assertFalse(store.hasKey(pid))
            assertEquals(v2 + 1L, store.credentialVersion(pid).toLong())
        } finally {
            runCatching { store.clear(pid) }
            cleanAliasOnly(pid)
        }
    }
}

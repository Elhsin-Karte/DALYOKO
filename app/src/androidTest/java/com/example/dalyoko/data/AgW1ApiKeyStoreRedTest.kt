package com.example.dalyoko.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgW1ApiKeyStoreRedTest {

    @Test
    fun bug1FailedDecryptLoadNeverDeletesStoredCiphertextOrBumpsVersion() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = ApiKeyStore(context)
        val profileId = "agk1_" + System.currentTimeMillis()
        val prefs = context.getSharedPreferences("daleko_secrets", Context.MODE_PRIVATE)
        val ctKey = "provider_${profileId}_ciphertext"
        val ivKey = "provider_${profileId}_iv"
        try {
            store.clear(profileId)
            store.save("sk-original-secret-abcdef123456", profileId)
            val vAfterSave = store.credentialVersion(profileId).toLong()

            val badCiphertext = Base64.encodeToString(ByteArray(48) { 0x3c }, Base64.NO_WRAP)
            assertTrue(prefs.edit().putString(ctKey, badCiphertext).commit())
            val ctBefore = prefs.getString(ctKey, null)
            val ivBefore = prefs.getString(ivKey, null)

            val loaded = store.load(profileId)
            assertNull("损坏密文解密失败应返回 null", loaded)
            assertEquals("解密/Keystore 临时异常绝不能在 load 内静默永久删除已存密文", ctBefore, prefs.getString(ctKey, null))
            assertEquals("IV 也不应被静默删除", ivBefore, prefs.getString(ivKey, null))
            assertTrue("凭据槽位仍存在（供重试或用户确认后重输）", store.hasKey(profileId))
            assertEquals("load 失败不得像 clear 那样改变凭据版本号", vAfterSave, store.credentialVersion(profileId).toLong())
        } finally {
            store.clear(profileId)
        }
    }

    @Test
    fun bug1ConcurrentSavesSerializeVersionIncrementsWithoutLostUpdates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = ApiKeyStore(context)
        val profileId = "agk2_" + System.currentTimeMillis()
        try {
            store.clear(profileId)
            store.save("sk-warmup-key", profileId)
            val v0 = store.credentialVersion(profileId).toLong()
            val threads = 24
            val rounds = 3
            val pool = Executors.newFixedThreadPool(threads)
            try {
                for (r in 0 until rounds) {
                    val barrier = CyclicBarrier(threads)
                    val futures = (0 until threads).map { t ->
                        pool.submit {
                            barrier.await(10, TimeUnit.SECONDS)
                            store.save("sk-concurrent-$r-$t", profileId)
                        }
                    }
                    futures.forEach { it.get(20, TimeUnit.SECONDS) }
                }
            } finally {
                pool.shutdownNow()
            }
            val delta = store.credentialVersion(profileId).toLong() - v0
            assertEquals("72 次并发保存的版本号递增不得丢失", 72L, delta)
            assertNotNull(store.load(profileId))
            assertTrue(store.hasKey(profileId))
        } finally {
            store.clear(profileId)
        }
    }
}

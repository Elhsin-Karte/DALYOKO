package com.example.dalyoko.data

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgW1ApiKeyStoreGreenSeamTest {

    @Test
    fun failureKindAndMessageExposedAndClearedOnSaveOrClearAndHasKeyValidatesId() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = ApiKeyStore(context)
        val p = "agseam_" + System.currentTimeMillis()
        val prefs = context.getSharedPreferences("daleko_secrets", Context.MODE_PRIVATE)
        val ctKey = "provider_${p}_ciphertext"
        try {
            store.clear(p)
            assertEquals(KeyLoadFailureKind.NONE, store.lastLoadFailureKind(p))
            try {
                store.hasKey("非法 id!")
                fail("hasKey 对非法 profileId 必须抛 IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
            }

            store.save("sk-seam-initial-123456", p)
            assertEquals("sk-seam-initial-123456", store.load(p))
            assertEquals(KeyLoadFailureKind.NONE, store.lastLoadFailureKind(p))

            val badCt = Base64.encodeToString(ByteArray(40) { 0x21 }, Base64.NO_WRAP)
            prefs.edit().putString(ctKey, badCt).commit()
            assertEquals(null, store.load(p))
            assertEquals(KeyLoadFailureKind.AUTH_TAG_MISMATCH, store.lastLoadFailureKind(p))
            val msg = store.lastLoadFailureMessage(p).orEmpty()
            assertTrue("失败提示应说明原密文保留未删：$msg", msg.contains("保留") || msg.contains("未删除"))

            assertEquals(KeyLoadFailureKind.KEY_PERMANENTLY_INVALIDATED, store.classifyKeyLoadFailureForTest(KeyPermanentlyInvalidatedException("test")))
            assertEquals(KeyLoadFailureKind.CORRUPT_ENTRY, store.classifyKeyLoadFailureForTest(IllegalArgumentException("bad base64")))

            store.save("sk-seam-replaced-654321", p)
            assertEquals(KeyLoadFailureKind.NONE, store.lastLoadFailureKind(p))
            assertEquals("sk-seam-replaced-654321", store.load(p))
        } finally {
            store.clear(p)
        }
    }

    @Test
    fun concurrentMixedSaveLoadOnBrandNewProfileNeverThrowsKeyInvalidated() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = ApiKeyStore(context)
        val p = "agmix_" + System.currentTimeMillis()
        try {
            val pool = Executors.newFixedThreadPool(8)
            try {
                val futures = (0 until 16).map { idx ->
                    pool.submit {
                        for (k in 0 until 8) {
                            if ((idx + k) % 3 == 0) store.load(p) else store.save("sk-mix-$idx-$k", p)
                        }
                    }
                }
                for (f in futures) f.get(30, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
            }
            assertTrue(store.hasKey(p))
            assertNotNull(store.load(p))
        } finally {
            store.clear(p)
        }
    }
}

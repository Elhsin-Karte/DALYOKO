package com.example.dalyoko.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApiKeyStoreProfileTest {
    @Test
    fun profileSlotsAreIsolatedAndLegacyMethodsMatchDeepSeekSlot() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = ApiKeyStore(context)
        val suffix = System.currentTimeMillis().toString()
        val customA = "test_a_$suffix"
        val customB = "test_b_$suffix"
        try {
            store.clear()
            store.clear(customA)
            store.clear(customB)

            store.save("sk-deepseek-legacy", DEEPSEEK_PROFILE_ID)
            store.save("sk-custom-alpha", customA)
            store.save("sk-custom-beta", customB)

            assertEquals("sk-deepseek-legacy", store.load())
            assertEquals("sk-deepseek-legacy", store.load(DEEPSEEK_PROFILE_ID))
            assertEquals("sk-custom-alpha", store.load(customA))
            assertEquals("sk-custom-beta", store.load(customB))
            assertTrue(store.hasKey())
            assertTrue(store.hasKey(customA))

            store.clear(customA)
            assertFalse(store.hasKey(customA))
            assertNull(store.load(customA))
            assertEquals("sk-deepseek-legacy", store.load())
            assertEquals("sk-custom-beta", store.load(customB))
        } finally {
            store.clear(customA)
            store.clear(customB)
            store.clear(DEEPSEEK_PROFILE_ID)
        }
    }
}

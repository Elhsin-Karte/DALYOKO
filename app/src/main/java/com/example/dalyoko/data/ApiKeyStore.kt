package com.example.dalyoko.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class KeyLoadFailureKind {
    NONE,
    KEYSTORE_TRANSIENT,
    KEY_PERMANENTLY_INVALIDATED,
    AUTH_TAG_MISMATCH,
    CORRUPT_ENTRY,
    OTHER,
}

class ApiKeyStore(context: Context) {
    private val basePrefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    internal var prefsOverrideForTest: android.content.SharedPreferences? = null
    internal var keyForLoadHookForTest: (() -> javax.crypto.SecretKey)? = null
    internal var encryptCipherInitHookForTest: ((Cipher, SecretKey) -> Unit)? = null
    private val prefs: android.content.SharedPreferences get() = prefsOverrideForTest ?: basePrefs

    fun hasKey(profileId: String = DEFAULT_PROFILE_ID): Boolean = synchronized(STORE_LOCK) {
        val id = validatedId(profileId)
        prefs.contains(ciphertextKey(id)) && prefs.contains(ivKey(id))
    }

    fun save(apiKey: String, profileId: String = DEFAULT_PROFILE_ID) {
        require(apiKey.isNotBlank()) { "API key must not be blank" }
        val id = validatedId(profileId)
        synchronized(STORE_LOCK) {
            for (attempt in 0 until 2) {
                try {
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    val key = if (attempt == 0) getOrCreateKey(id) else generateFreshKey(id)
                    initEncryptCipherForSave(cipher, key)
                    val ciphertext = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
                    val okCommit = prefs.edit()
                        .putString(ciphertextKey(id), Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                        .putString(ivKey(id), Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                        .putLong(versionKey(id), prefs.getLong(versionKey(id), 0L) + 1L)
                        .commit()
                    check(okCommit) { "API key 凭据写入磁盘失败" }
                    lastLoadFailures.remove(id)
                    return
                } catch (e: Exception) {
                    if (!isPermanentlyInvalidatedKeyException(e) || attempt == 1) throw e
                    deleteKeyAliasFromKeystore(id)
                }
            }
        }
    }

    fun credentialVersion(profileId: String = DEFAULT_PROFILE_ID): String = synchronized(STORE_LOCK) {
        val id = validatedId(profileId)
        prefs.getLong(versionKey(id), 0L).toString()
    }

    fun load(profileId: String = DEFAULT_PROFILE_ID): String? {
        val id = validatedId(profileId)
        return synchronized(STORE_LOCK) {
            val ciphertext = prefs.getString(ciphertextKey(id), null)
            val iv = prefs.getString(ivKey(id), null)
            if (ciphertext == null || iv == null) {
                lastLoadFailures.remove(id)
                return@synchronized null
            }
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    keyForLoadHookForTest?.invoke() ?: getOrCreateKey(id),
                    GCMParameterSpec(GCM_TAG_BITS, Base64.decode(iv, Base64.NO_WRAP)),
                )
                val plain = String(
                    cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)),
                    Charsets.UTF_8,
                )
                lastLoadFailures.remove(id)
                plain
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                val kind = classifyKeyLoadFailure(e)
                lastLoadFailures[id] = kind
                android.util.Log.w("ApiKeyStore", "API key read failed kind=$kind ex=${e.javaClass.simpleName}; stored ciphertext retained")
                null
            }
        }
    }

    fun lastLoadFailureKind(profileId: String = DEFAULT_PROFILE_ID): KeyLoadFailureKind {
        val id = validatedId(profileId)
        return lastLoadFailures[id] ?: KeyLoadFailureKind.NONE
    }

    fun lastLoadFailureMessage(profileId: String = DEFAULT_PROFILE_ID): String? {
        return when (lastLoadFailureKind(profileId)) {
            KeyLoadFailureKind.NONE -> null
            KeyLoadFailureKind.KEY_PERMANENTLY_INVALIDATED ->
                "Keystore 密钥已永久失效（如设备锁屏凭据变更），原密文已保留未删除；请重新输入 API Key"
            KeyLoadFailureKind.AUTH_TAG_MISMATCH, KeyLoadFailureKind.CORRUPT_ENTRY ->
                "本地凭据密文校验未通过（数据损坏或密钥不匹配），已保留原密文未自动删除；请核对后重新输入 API Key"
            KeyLoadFailureKind.KEYSTORE_TRANSIENT, KeyLoadFailureKind.OTHER ->
                "本次读取系统密钥库时发生异常（可能是临时锁定或状态波动），已保留原密文未删除，可稍后重试"
        }
    }

    fun clear(profileId: String = DEFAULT_PROFILE_ID) {
        val id = validatedId(profileId)
        synchronized(STORE_LOCK) {
            val okCommit = prefs.edit()
                .remove(ciphertextKey(id))
                .remove(ivKey(id))
                .putLong(versionKey(id), prefs.getLong(versionKey(id), 0L) + 1L)
                .commit()
            check(okCommit) { "删除 API key 写入磁盘失败" }
            lastLoadFailures.remove(id)
        }
    }

    internal fun classifyKeyLoadFailureForTest(t: Throwable): KeyLoadFailureKind = classifyKeyLoadFailure(t)

    private fun classifyKeyLoadFailure(t: Throwable): KeyLoadFailureKind = when (t) {
        is KeyPermanentlyInvalidatedException, is UnrecoverableKeyException -> KeyLoadFailureKind.KEY_PERMANENTLY_INVALIDATED
        is AEADBadTagException, is BadPaddingException -> KeyLoadFailureKind.AUTH_TAG_MISMATCH
        is IllegalArgumentException -> KeyLoadFailureKind.CORRUPT_ENTRY
        else -> KeyLoadFailureKind.KEYSTORE_TRANSIENT
    }

    private fun versionKey(profileId: String): String = "provider_credential_version_${validatedId(profileId)}"

    private fun ciphertextKey(profileId: String): String =
        if (profileId == DEFAULT_PROFILE_ID) KEY_CIPHERTEXT else "provider_${validatedId(profileId)}_ciphertext"

    private fun ivKey(profileId: String): String =
        if (profileId == DEFAULT_PROFILE_ID) KEY_IV else "provider_${validatedId(profileId)}_iv"

    private fun keyAlias(profileId: String): String =
        if (profileId == DEFAULT_PROFILE_ID) KEY_ALIAS else "daleko.provider.${validatedId(profileId)}.api_key"

    private fun validatedId(profileId: String): String {
        require(profileId.matches(PROFILE_ID_REGEX)) { "Invalid provider profile id" }
        return profileId
    }

    private fun initEncryptCipherForSave(cipher: Cipher, key: SecretKey) {
        val hook = encryptCipherInitHookForTest
        if (hook != null) hook.invoke(cipher, key) else cipher.init(Cipher.ENCRYPT_MODE, key)
    }

    private fun isPermanentlyInvalidatedKeyException(t: Throwable): Boolean {
        var cur: Throwable? = t
        var hops = 0
        while (cur != null && hops < 8) {
            if (cur is KeyPermanentlyInvalidatedException || cur is UnrecoverableKeyException) return true
            cur = cur.cause
            hops++
        }
        return false
    }

    private fun deleteKeyAliasFromKeystore(profileId: String) {
        val alias = keyAlias(profileId)
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private fun getOrCreateKey(profileId: String): SecretKey {
        val alias = keyAlias(profileId)
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        return generateFreshKey(profileId)
    }

    private fun generateFreshKey(profileId: String): SecretKey {
        val alias = keyAlias(profileId)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        val STORE_LOCK = Any()
        val lastLoadFailures = ConcurrentHashMap<String, KeyLoadFailureKind>()
        const val PREFS_NAME = "daleko_secrets"
        const val DEFAULT_PROFILE_ID = DEEPSEEK_PROFILE_ID
        const val KEY_CIPHERTEXT = "deepseek_api_key_ciphertext"
        const val KEY_IV = "deepseek_api_key_iv"
        const val KEY_ALIAS = "daleko.deepseek.api_key"
        val PROFILE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

package com.example.dalyoko.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ApiKeyStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasKey(profileId: String = DEFAULT_PROFILE_ID): Boolean =
        prefs.contains(ciphertextKey(profileId)) && prefs.contains(ivKey(profileId))

    fun save(apiKey: String, profileId: String = DEFAULT_PROFILE_ID) {
        require(apiKey.isNotBlank()) { "API key must not be blank" }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(profileId))
        val ciphertext = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))

        val okCommit = prefs.edit()
            .putString(ciphertextKey(profileId), Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .putString(ivKey(profileId), Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putLong(versionKey(profileId), prefs.getLong(versionKey(profileId), 0L) + 1L)
            .commit()
        check(okCommit) { "API key 凭据写入磁盘失败" }
    }

    fun credentialVersion(profileId: String = DEFAULT_PROFILE_ID): String =
        prefs.getLong(versionKey(validatedId(profileId)), 0L).toString()

    fun load(profileId: String = DEFAULT_PROFILE_ID): String? {
        val ciphertext = prefs.getString(ciphertextKey(profileId), null) ?: return null
        val iv = prefs.getString(ivKey(profileId), null) ?: return null

        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(profileId),
                GCMParameterSpec(GCM_TAG_BITS, Base64.decode(iv, Base64.NO_WRAP)),
            )
            String(
                cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)),
                Charsets.UTF_8,
            )
        }.onFailure {
            runCatching { clear(profileId) }
        }.getOrNull()
    }

    fun clear(profileId: String = DEFAULT_PROFILE_ID) {
        validatedId(profileId)
        val okCommit = prefs.edit()
            .remove(ciphertextKey(profileId))
            .remove(ivKey(profileId))
            .putLong(versionKey(profileId), prefs.getLong(versionKey(profileId), 0L) + 1L)
            .commit()
        check(okCommit) { "删除 API key 写入磁盘失败" }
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

    private fun getOrCreateKey(profileId: String): SecretKey {
        val alias = keyAlias(profileId)
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }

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

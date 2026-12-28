package com.example.dalyoko.harness

import android.content.Context
import androidx.core.content.edit
import java.security.MessageDigest

/**
 * Records which (providerProfileId, API key fingerprint) scope a remote file ID belongs to.
 * Stores ONLY a SHA-256 scope tag (never raw API keys), so cross-account or cross-provider reuse is refused.
 */
class RemoteFileScopeRegistry(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("remote_file_scope", Context.MODE_PRIVATE)

    private fun scopeTag(profileId: String, apiKey: String?): String {
        val raw = "$profileId|${apiKey.orEmpty()}"
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun record(remoteFileId: String, profileId: String, apiKey: String?) {
        if (remoteFileId.isBlank()) return
        prefs.edit { putString(remoteFileId, scopeTag(profileId, apiKey)) }
    }

    fun clear(remoteFileId: String) {
        prefs.edit { remove(remoteFileId) }
    }

    fun canReuse(remoteFileId: String, profileId: String, apiKey: String?): Boolean {
        if (remoteFileId.isBlank()) return false
        val stored = prefs.getString(remoteFileId, null) ?: return false
        return stored == scopeTag(profileId, apiKey)
    }
}

package com.example.dalyoko.harness

import android.content.Context
import androidx.core.content.edit
import java.security.MessageDigest

/**
 * Records which (providerProfileId, API key fingerprint) scope AND local content SHA-256 a remote file ID belongs to.
 * Stores ONLY a SHA-256 scope tag and file content hash (never raw API keys), so cross-account, cross-provider,
 * or changed-content reuse is refused. SharedPreferences storage (outside Room schema).
 */
class RemoteFileScopeRegistry(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("remote_file_scope", Context.MODE_PRIVATE)

    private fun scopeTag(profileId: String, apiKey: String?): String {
        val raw = "$profileId|${apiKey.orEmpty()}"
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun record(remoteFileId: String, profileId: String, apiKey: String?, contentSha256: String? = null) {
        if (remoteFileId.isBlank()) return
        val scope = scopeTag(profileId, apiKey)
        val value = if (!contentSha256.isNullOrBlank()) "$scope|$contentSha256" else scope
        prefs.edit { putString(remoteFileId, value) }
    }

    fun clear(remoteFileId: String) {
        prefs.edit { remove(remoteFileId) }
    }

    fun canReuse(remoteFileId: String, profileId: String, apiKey: String?, contentSha256: String? = null): Boolean {
        if (remoteFileId.isBlank()) return false
        val stored = prefs.getString(remoteFileId, null) ?: return false
        val scopePart = stored.substringBefore('|')
        if (scopePart != scopeTag(profileId, apiKey)) return false
        if (contentSha256 != null) {
            val storedHash = if (stored.contains('|')) stored.substringAfter('|') else null
            if (storedHash != contentSha256) return false
        }
        return true
    }
}

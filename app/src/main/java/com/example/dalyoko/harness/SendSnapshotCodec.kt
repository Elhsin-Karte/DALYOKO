package com.example.dalyoko.harness

import com.example.dalyoko.data.local.AttachmentEntity
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class AttachmentStamp(
    val id: String,
    val fileName: String,
    val localPath: String?,
    val sizeBytes: Long,
    val sha256: String?,
    val isImage: Boolean,
    val remoteFileId: String?,
)

fun sha256HexBytes(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

private val codecJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

fun encodeAttachmentStamps(stamps: List<AttachmentStamp>): String = codecJson.encodeToString(stamps)

fun decodeAttachmentStampsOrThrow(encoded: String): List<AttachmentStamp> {
    require(encoded.isNotBlank()) { "附件清单数据为空字符串（格式损坏）" }
    com.example.dalyoko.data.JsonDepthGuard.ensureWithin(encoded)
    return codecJson.decodeFromString<List<AttachmentStamp>>(encoded)
}

fun decodeAttachmentStamps(encoded: String): List<AttachmentStamp> =
    if (encoded.isBlank()) emptyList() else runCatching { decodeAttachmentStampsOrThrow(encoded) }.getOrDefault(emptyList())

fun AttachmentEntity.toStamp(computeHash: Boolean = true): AttachmentStamp {
    val path = localPath
    val file = path?.let { File(it) }
    val hash = if (computeHash && file != null && file.isFile) runCatching { sha256Hex(file) }.getOrNull() else null
    return AttachmentStamp(id, fileName, path, sizeBytes, hash, isImage, remoteFileId)
}

fun AttachmentStamp.toDraftAttachment(conversationId: String, messageId: String = ""): AttachmentEntity =
    AttachmentEntity(
        id = id,
        conversationId = conversationId,
        messageId = messageId,
        fileId = id,
        fileName = fileName,
        sizeBytes = sizeBytes,
        localPath = localPath,
        isImage = isImage,
        createdAt = System.currentTimeMillis(),
        remoteFileId = remoteFileId,
    )

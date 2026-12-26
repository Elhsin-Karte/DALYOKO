package com.example.dalyoko.data.importer

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds a synthetic DeepSeek export v3 package used by the importer instrumentation tests.
 *
 * Long conversation shape (source message ids):
 * - 823 trunk nodes with ids 1..823, chained by parent_id (1 is the root).
 * - 372 leaves with ids 859..1230, so 1195 messages in total and no ids in 824..858.
 * - Current leaf = 1230 (child of 823). Alternate leaf = 1218 (child of 816).
 * - Leaves 1215, 1216 and 1218 are siblings under 816, which also continues the trunk at 817.
 * - Current path = 1..823 + 1230 (824 messages); alternate path = 1..816 + 1218 (817 messages).
 * - 6 attachment references backed by 2 image files:
 *   dawn.png at messages 100, 700, 1215 and 1218; dusk.png at messages 1225 and 1230.
 *   The current path therefore carries dawn@100, dawn@700 and dusk@1230; the alternate path
 *   carries dawn@100, dawn@700 and dawn@1218; dusk@1225 and dawn@1215 sit on other branches.
 *
 * A second small conversation ("short", 2 messages, 1 leaf) is included for selective import.
 * Optional flags add a broken JSON session and traversal-style attachment paths.
 */
object SyntheticLongExportFixture {
    const val LONG_CONVERSATION_ID = "7a1f3c2e-9d4b-4f6a-8c1d-2b3e4f5a6b7c"
    const val SHORT_CONVERSATION_ID = "8b2e4d3f-0a5c-4e7b-9d2e-3c4f5a6b7c8d"
    const val BROKEN_SESSION_ID = "broken-session"
    const val LONG_TITLE = "长分支合成会话"
    const val SHORT_TITLE = "简短合成会话"

    const val LONG_MESSAGE_COUNT = 1195
    const val LONG_LEAF_COUNT = 372
    const val TRUNK_NODE_COUNT = 823
    const val FIRST_LEAF_SOURCE_ID = 859L
    const val CURRENT_LEAF_SOURCE_ID = 1230L
    const val ALTERNATE_LEAF_SOURCE_ID = 1218L
    const val SIBLING_LEAF_SOURCE_ID = 1215L
    const val OTHER_SIBLING_LEAF_SOURCE_ID = 1216L
    const val OTHER_BRANCH_LEAF_SOURCE_ID = 1225L
    const val SIBLING_BRANCH_PARENT_SOURCE_ID = 816L
    const val CURRENT_LEAF_PARENT_SOURCE_ID = 823L
    const val SHARED_PREFIX_LENGTH = 816

    const val SHORT_MESSAGE_COUNT = 2
    const val SHORT_LEAF_COUNT = 1
    const val SHORT_CURRENT_LEAF_SOURCE_ID = 2L

    const val ATTACHMENT_REF_COUNT = 6
    const val IMAGE_FILE_COUNT = 2
    const val IMAGE_A_ID = "0c6e5f5e-3b5f-4e1c-9ee1-7d4e00c54441"
    const val IMAGE_B_ID = "1d7f6a6f-4c60-4f2d-8ff2-8e5f11d65552"
    const val IMAGE_A_NAME = "dawn.png"
    const val IMAGE_B_NAME = "dusk.png"

    const val LONG_INSERTED_AT_ISO = "2026-12-20T00:00:00Z"
    const val LONG_UPDATED_AT_ISO = "2026-12-20T00:25:00Z"
    const val SHORT_INSERTED_AT_ISO = "2026-12-20T00:30:00Z"
    const val SHORT_UPDATED_AT_ISO = "2026-12-20T00:30:05Z"
    const val BROKEN_UPDATED_AT_ISO = "2026-12-20T00:40:05Z"

    private const val IMAGE_A_BASE64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    private const val IMAGE_B_BASE64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

    /** Extra bytes appended to [imageB] so a per-entry limit can sit between image A and image B. */
    private const val IMAGE_B_TRAILING_BYTES = 220

    data class FixtureImage(
        val fileId: String,
        val fileName: String,
        val bytes: ByteArray,
    )

    val imageA: FixtureImage = FixtureImage(
        fileId = IMAGE_A_ID,
        fileName = IMAGE_A_NAME,
        bytes = Base64.getDecoder().decode(IMAGE_A_BASE64),
    )

    val imageB: FixtureImage = FixtureImage(
        fileId = IMAGE_B_ID,
        fileName = IMAGE_B_NAME,
        bytes = Base64.getDecoder().decode(IMAGE_B_BASE64) +
            ByteArray(IMAGE_B_TRAILING_BYTES) { index -> (0x2A + index % 64).toByte() },
    )

    /** Export message id -> image referenced by that message (six refs, two files). */
    val attachmentRefs: Map<Long, FixtureImage> = linkedMapOf(
        100L to imageA,
        700L to imageA,
        SIBLING_LEAF_SOURCE_ID to imageA,
        ALTERNATE_LEAF_SOURCE_ID to imageA,
        OTHER_BRANCH_LEAF_SOURCE_ID to imageB,
        CURRENT_LEAF_SOURCE_ID to imageB,
    )

    val expectedMessageSourceIds: Set<Long> =
        (1L..TRUNK_NODE_COUNT.toLong()).toSet() +
            (FIRST_LEAF_SOURCE_ID..CURRENT_LEAF_SOURCE_ID).toSet()

    val expectedLeafSourceIds: Set<Long> =
        (FIRST_LEAF_SOURCE_ID..CURRENT_LEAF_SOURCE_ID).toSet()

    val expectedCurrentPathSourceIds: List<Long> =
        (1L..TRUNK_NODE_COUNT.toLong()).toList() + CURRENT_LEAF_SOURCE_ID

    val expectedAlternatePathSourceIds: List<Long> =
        (1L..SIBLING_BRANCH_PARENT_SOURCE_ID).toList() + ALTERNATE_LEAF_SOURCE_ID

    val evilMarker: ByteArray = "DALYOKO_EVIL_TRAVERSAL_MARKER".toByteArray(Charsets.UTF_8)

    /** A traversal-style export path that stays under the conversation prefix textually. */
    fun maliciousAttachmentExportPath(): String =
        "chat_sessions/${LONG_CONVERSATION_ID}_files/../../evil.png"

    fun exportPathFor(
        image: FixtureImage,
        sourceConversationId: String = LONG_CONVERSATION_ID,
    ): String =
        "chat_sessions/${sourceConversationId}_files/${image.fileId}_${image.fileName}"

    /**
     * Writes a fresh zip into the app cache directory. The caller owns (and should delete) the
     * returned file.
     *
     * @param maliciousPaths when true, dawn.png references use a `..` export path backed by a real
     *   traversal-named zip entry holding [evilMarker], and dusk.png uses a `..` file_name. Neither
     *   may escape the imports directory or be copied under its original name.
     */
    fun write(
        context: Context,
        includeBrokenSession: Boolean = false,
        maliciousPaths: Boolean = false,
    ): File {
        val file = File.createTempFile("dalyoko-long-export-", ".zip", context.cacheDir)
        ZipOutputStream(FileOutputStream(file).buffered()).use { zip ->
            zip.putText("manifest.json", """{"export_format_version":3}""")
            zip.putText(
                "chat_session_index.json",
                indexJson(includeBrokenSession = includeBrokenSession),
            )
            zip.putText(
                "chat_sessions/$LONG_CONVERSATION_ID.json",
                longSessionJson(maliciousPaths = maliciousPaths),
            )
            zip.putText(
                "chat_sessions/$SHORT_CONVERSATION_ID.json",
                shortSessionJson(),
            )
            if (maliciousPaths) {
                // The malicious entry exists in the archive and sits under the expected prefix,
                // but its `..` segments must make the importer reject the reference.
                zip.putBytes(maliciousAttachmentExportPath(), evilMarker)
                zip.putBytes(exportPathFor(imageB), imageB.bytes)
            } else {
                zip.putBytes(exportPathFor(imageA), imageA.bytes)
                zip.putBytes(exportPathFor(imageB), imageB.bytes)
            }
            if (includeBrokenSession) {
                zip.putText(
                    "chat_sessions/$BROKEN_SESSION_ID.json",
                    """{"id":"$BROKEN_SESSION_ID","messages":[""",
                )
            }
        }
        return file
    }

    private fun indexJson(includeBrokenSession: Boolean): String {
        val entries = mutableListOf(
            """{"id":"$LONG_CONVERSATION_ID","title":"$LONG_TITLE","pinned":false,"message_count":$LONG_MESSAGE_COUNT,"inserted_at":"$LONG_INSERTED_AT_ISO","updated_at":"$LONG_UPDATED_AT_ISO"}""",
            """{"id":"$SHORT_CONVERSATION_ID","title":"$SHORT_TITLE","pinned":false,"message_count":$SHORT_MESSAGE_COUNT,"inserted_at":"$SHORT_INSERTED_AT_ISO","updated_at":"$SHORT_UPDATED_AT_ISO"}""",
        )
        if (includeBrokenSession) {
            entries += """{"id":"$BROKEN_SESSION_ID","title":"损坏的会话","pinned":false,"message_count":1,"inserted_at":"2026-12-20T00:40:00Z","updated_at":"$BROKEN_UPDATED_AT_ISO"}"""
        }
        return entries.joinToString(prefix = "[", postfix = "]", separator = ",")
    }

    private fun longSessionJson(maliciousPaths: Boolean): String {
        val base = Instant.parse(LONG_INSERTED_AT_ISO).toEpochMilli()
        val leafParent = HashMap<Long, Long>()
        val regularLeaves = (FIRST_LEAF_SOURCE_ID..CURRENT_LEAF_SOURCE_ID)
            .filter { it != ALTERNATE_LEAF_SOURCE_ID && it != CURRENT_LEAF_SOURCE_ID }
        regularLeaves.forEachIndexed { index, leafId ->
            leafParent[leafId] = 638L + (index / 2)
        }
        leafParent[ALTERNATE_LEAF_SOURCE_ID] = SIBLING_BRANCH_PARENT_SOURCE_ID
        leafParent[CURRENT_LEAF_SOURCE_ID] = CURRENT_LEAF_PARENT_SOURCE_ID

        val messages = ArrayList<String>(LONG_MESSAGE_COUNT)
        for (id in 1L..TRUNK_NODE_COUNT.toLong()) {
            val role = if (id % 2L == 1L) "USER" else "ASSISTANT"
            val content = if (role == "USER") "主干提问 $id" else "主干回答 $id"
            val think = if (role == "USER") null else "主干思考 $id"
            messages += messageJson(
                id = id,
                parentId = if (id == 1L) null else id - 1L,
                role = role,
                insertedAt = iso(base + id * 1000L),
                content = content,
                think = think,
                image = attachmentRefs[id],
                maliciousPaths = maliciousPaths,
            )
        }
        for (leafId in FIRST_LEAF_SOURCE_ID..CURRENT_LEAF_SOURCE_ID) {
            val parent = leafParent.getValue(leafId)
            val role = if (parent % 2L == 0L) "USER" else "ASSISTANT"
            val content = if (role == "USER") "分支提问 $leafId" else "分支回答 $leafId"
            val think = if (role == "USER") null else "分支思考 $leafId"
            messages += messageJson(
                id = leafId,
                parentId = parent,
                role = role,
                insertedAt = iso(base + leafId * 1000L),
                content = content,
                think = think,
                image = attachmentRefs[leafId],
                maliciousPaths = maliciousPaths,
            )
        }

        return buildString {
            append("""{"id":"$LONG_CONVERSATION_ID","title":"$LONG_TITLE","pinned":false,"current_message_id":$CURRENT_LEAF_SOURCE_ID,"inserted_at":"$LONG_INSERTED_AT_ISO","updated_at":"$LONG_UPDATED_AT_ISO","messages":[""")
            append(messages.joinToString(","))
            append("]}")
        }
    }

    private fun shortSessionJson(): String {
        val base = Instant.parse(SHORT_INSERTED_AT_ISO).toEpochMilli()
        val messages = listOf(
            messageJson(
                id = 1L,
                parentId = null,
                role = "USER",
                insertedAt = iso(base + 1000L),
                content = "简短提问 1",
                think = null,
                image = null,
                maliciousPaths = false,
            ),
            messageJson(
                id = 2L,
                parentId = 1L,
                role = "ASSISTANT",
                insertedAt = iso(base + 2000L),
                content = "简短回答 2",
                think = "简短思考 2",
                image = null,
                maliciousPaths = false,
            ),
        )
        return """{"id":"$SHORT_CONVERSATION_ID","title":"$SHORT_TITLE","pinned":false,"current_message_id":$SHORT_CURRENT_LEAF_SOURCE_ID,"inserted_at":"$SHORT_INSERTED_AT_ISO","updated_at":"$SHORT_UPDATED_AT_ISO","messages":[${messages.joinToString(",")}]}"""
    }

    private fun messageJson(
        id: Long,
        parentId: Long?,
        role: String,
        insertedAt: String,
        content: String,
        think: String?,
        image: FixtureImage?,
        maliciousPaths: Boolean,
    ): String {
        val fragments = ArrayList<String>(3)
        if (role == "USER") {
            fragments += """{"type":"REQUEST","content":"$content"}"""
        } else {
            fragments += """{"type":"THINK","content":"${think ?: content}","elapsed_secs":0.4}"""
            fragments += """{"type":"RESPONSE","content":"$content"}"""
        }
        if (image != null) {
            val maliciousA = maliciousPaths && image.fileId == IMAGE_A_ID
            val fileName = when {
                maliciousA -> "../../evil.png"
                maliciousPaths && image.fileId == IMAGE_B_ID -> "../../dusk.png"
                else -> image.fileName
            }
            val exportPath = if (maliciousA) {
                maliciousAttachmentExportPath()
            } else {
                exportPathFor(image)
            }
            fragments += """{"type":"FILE","files":[{"id":"${image.fileId}","file_name":"$fileName","file_size":${image.bytes.size},"token_usage":0,"inserted_at":"$insertedAt","export_path":"$exportPath","is_image":true,"width":1,"height":1}]}"""
        }
        return """{"id":$id,"parent_id":${parentId ?: "null"},"role":"$role","status":"FINISHED","inserted_at":"$insertedAt","fragments":[${fragments.joinToString(",")}]}"""
    }

    private fun iso(millis: Long): String = Instant.ofEpochMilli(millis).toString()

    private fun ZipOutputStream.putText(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun ZipOutputStream.putBytes(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }
}

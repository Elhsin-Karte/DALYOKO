package com.example.dalyoko.data.importer

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.ATTACHMENT_REF_COUNT
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.ALTERNATE_LEAF_SOURCE_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.BROKEN_SESSION_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.CURRENT_LEAF_PARENT_SOURCE_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.CURRENT_LEAF_SOURCE_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.IMAGE_A_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.IMAGE_A_NAME
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.IMAGE_B_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.IMAGE_B_NAME
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.IMAGE_FILE_COUNT
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.LONG_CONVERSATION_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.LONG_MESSAGE_COUNT
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.LONG_LEAF_COUNT
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.LONG_TITLE
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.LONG_UPDATED_AT_ISO
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.OTHER_BRANCH_LEAF_SOURCE_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.SHARED_PREFIX_LENGTH
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.SHORT_CONVERSATION_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.SHORT_CURRENT_LEAF_SOURCE_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.SHORT_LEAF_COUNT
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.SHORT_MESSAGE_COUNT
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.SHORT_TITLE
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.SHORT_UPDATED_AT_ISO
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.SIBLING_LEAF_SOURCE_ID
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.evilMarker
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.imageA
import com.example.dalyoko.data.importer.SyntheticLongExportFixture.imageB
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipException
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented coverage for the selective DeepSeek export importer.
 *
 * The long fixture is built by [SyntheticLongExportFixture]: 1195 nodes, 372 leaves, current leaf
 * 1230, alternate leaf 1218, 6 attachment references backed by 2 image files, plus branch-specific
 * attachments. All tests use an in-memory Room database and a real [SettingsStore].
 */
@RunWith(AndroidJUnit4::class)
class DeepSeekExportImporterTest {
    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var settingsStore: SettingsStore
    private lateinit var importer: DeepSeekExportImporter
    private val fixtureFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settingsStore = SettingsStore(context)
        importer = DeepSeekExportImporter(context, database, settingsStore)
        fixtureFiles.clear()
        // Remove leftovers for the synthetic ids (including copies) so each test starts clean
        // without touching imports that could belong to real conversations.
        importsDir().listFiles()
            ?.filter { file ->
                file.isDirectory &&
                    (file.name.startsWith(LONG_CONVERSATION_ID) || file.name.startsWith(SHORT_CONVERSATION_ID))
            }
            ?.forEach { file -> file.deleteRecursively() }
    }

    @After
    fun tearDown() {
        runBlocking {
            val databaseIds = runCatching {
                database.conversationDao().getAll().map { it.id }
            }.getOrDefault(emptyList())
            (databaseIds + listOf(LONG_CONVERSATION_ID, SHORT_CONVERSATION_ID)).forEach { id ->
                File(importsDir(), safeName(id)).deleteRecursively()
            }
            importsDir().listFiles()
                ?.filter { file ->
                    file.isDirectory &&
                        (file.name.startsWith(LONG_CONVERSATION_ID) || file.name.startsWith(SHORT_CONVERSATION_ID))
                }
                ?.forEach { file -> file.deleteRecursively() }
        }
        runCatching {
            val remaining = importsDir().listFiles()
            if (remaining != null && remaining.isEmpty()) {
                importsDir().delete()
            }
        }
        database.close()
        fixtureFiles.forEach { file -> runCatching { file.delete() } }
        fixtureFiles.clear()
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture and helpers
    // ---------------------------------------------------------------------------------------------

    private fun newFixture(
        includeBrokenSession: Boolean = false,
        maliciousPaths: Boolean = false,
    ): File = SyntheticLongExportFixture.write(
        context = context,
        includeBrokenSession = includeBrokenSession,
        maliciousPaths = maliciousPaths,
    ).also { fixtureFiles += it }

    /**
     * Rewrites only uncompressed ZIP header occurrences of the traversal entry name, replacing `..`
     * with `__` (equal byte length, so offsets and CRCs stay intact). Session JSON is deflated and
     * untouched, so all malicious `export_path` / `file_name` references remain for importer tests.
     */
    private fun withoutTraversalZipEntryNames(source: File): File {
        val raw = String(source.readBytes(), StandardCharsets.ISO_8859_1)
        val traversalName = SyntheticLongExportFixture.maliciousAttachmentExportPath()
        var headerOccurrences = 0
        var index = raw.indexOf(traversalName)
        while (index >= 0) {
            headerOccurrences++
            index = raw.indexOf(traversalName, index + traversalName.length)
        }
        assertTrue(
            "expected local and central-directory headers for traversal entry, found $headerOccurrences",
            headerOccurrences >= 2,
        )
        val safeEntryName = traversalName.replace("..", "__")
        val target = File(context.cacheDir, "dalyoko-entry-safe-${UUID.randomUUID()}.zip")
        target.writeBytes(
            raw.replace(traversalName, safeEntryName).toByteArray(StandardCharsets.ISO_8859_1),
        )
        fixtureFiles += target
        return target
    }

    private fun uri(file: File): Uri = Uri.fromFile(file)

    private fun importerWith(limits: ImportLimits): DeepSeekExportImporter =
        DeepSeekExportImporter(context, database, settingsStore, limits)

    private fun importsDir(): File = File(context.filesDir, "imports")

    private fun conversationDir(conversationId: String): File =
        File(importsDir(), safeName(conversationId))

    private fun importsFiles(): List<File> {
        val dir = importsDir()
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown().filter { it.isFile }.toList()
    }

    private fun safeName(value: String): String =
        value.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(120)

    private fun targetId(conversationId: String, sourceMessageId: Long): String =
        "$conversationId:$sourceMessageId"

    private fun assertImageContent(
        file: File,
        image: SyntheticLongExportFixture.FixtureImage,
    ) {
        assertTrue("missing file ${file.absolutePath}", file.isFile)
        assertTrue(
            "unexpected bytes in ${file.absolutePath}",
            file.readBytes().contentEquals(image.bytes),
        )
    }

    private fun sourcePath(
        messages: List<MessageEntity>,
        targetToSource: Map<String, Long>,
        bySource: Map<Long, MessageEntity>,
        leafSourceId: Long,
    ): List<Long> {
        val byId = messages.associateBy { it.id }
        val reversed = ArrayList<Long>()
        val seen = HashSet<String>()
        var current = bySource[leafSourceId]
        while (current != null && seen.add(current.id)) {
            reversed += targetToSource.getValue(current.id)
            current = current.parentId?.let { byId[it] }
        }
        return reversed.asReversed()
    }

    private suspend fun assertShortConversation(
        conversationId: String,
        expectedSourceConversationId: String?,
    ) {
        val conversation = database.conversationDao().get(conversationId)
            ?: error("conversation $conversationId was not imported")
        assertEquals(SHORT_TITLE, conversation.title)
        assertEquals("default", conversation.workspaceId)
        assertEquals(expectedSourceConversationId, conversation.sourceConversationId)
        assertEquals(
            targetId(conversationId, SHORT_CURRENT_LEAF_SOURCE_ID),
            conversation.currentLeafId,
        )
        val messages = database.messageDao().getByConversation(conversationId)
            .sortedBy { it.sourceMessageId }
        assertEquals(SHORT_MESSAGE_COUNT, messages.size)
        assertEquals(listOf("1", "2"), messages.map { it.sourceMessageId })
        assertEquals("USER", messages[0].role)
        assertEquals("简短提问 1", messages[0].content)
        assertNull(messages[0].parentId)
        assertEquals("ASSISTANT", messages[1].role)
        assertEquals("简短回答 2", messages[1].content)
        assertEquals("简短思考 2", messages[1].reasoningContent)
        assertEquals(targetId(conversationId, 1L), messages[1].parentId)
        assertTrue(database.attachmentDao().getByConversation(conversationId).isEmpty())
    }

    /**
     * Verifies the full long tree, current/alternate paths, branch preservation and attachment
     * distribution for an imported conversation (direct import or COPY).
     */
    private suspend fun assertLongTreePreserved(
        conversationId: String,
        expectedTitle: String,
        expectedSourceConversationId: String?,
    ) {
        val conversation = database.conversationDao().get(conversationId)
            ?: error("conversation $conversationId was not imported")
        assertEquals(expectedTitle, conversation.title)
        assertEquals("default", conversation.workspaceId)
        assertEquals(expectedSourceConversationId, conversation.sourceConversationId)
        assertEquals(
            targetId(conversationId, CURRENT_LEAF_SOURCE_ID),
            conversation.currentLeafId,
        )

        val messages = database.messageDao().getByConversation(conversationId)
        assertEquals(LONG_MESSAGE_COUNT, messages.size)
        val byId = messages.associateBy { it.id }
        val bySource = messages.associateBy { it.sourceMessageId?.toLongOrNull() ?: -1L }
        assertEquals("every message needs a sourceMessageId", LONG_MESSAGE_COUNT, bySource.size)
        assertEquals(SyntheticLongExportFixture.expectedMessageSourceIds, bySource.keys)
        assertTrue("ids 824..858 should stay absent", bySource.keys.none { it in 824L..858L })
        messages.forEach { message ->
            val sourceId = message.sourceMessageId?.toLongOrNull()
                ?: error("missing sourceMessageId on ${message.id}")
            assertEquals(targetId(conversationId, sourceId), message.id)
            assertEquals(conversationId, message.conversationId)
            assertEquals("IMPORT", message.source)
            assertEquals("COMPLETED", message.status)
            assertEquals("deepseek", message.provider)
        }
        val targetToSource = messages.associate { message ->
            message.id to (message.sourceMessageId?.toLongOrNull() ?: -1L)
        }
        val roots = messages.filter { it.parentId == null }
        assertEquals(1, roots.size)
        assertEquals(targetId(conversationId, 1L), roots.single().id)
        messages.forEach { message ->
            message.parentId?.let { parentId ->
                assertTrue("dangling parent $parentId on ${message.id}", byId.containsKey(parentId))
            }
        }
        val parentSourceIds = messages.mapNotNull { it.parentId }
            .map { targetToSource.getValue(it) }
            .toSet()
        val leafSourceIds = bySource.keys - parentSourceIds
        assertEquals(SyntheticLongExportFixture.expectedLeafSourceIds, leafSourceIds)
        assertEquals(LONG_LEAF_COUNT, leafSourceIds.size)

        // Branch structure: 1215/1216/1218 are siblings under 816; 1230 hangs off the trunk end 823.
        assertEquals(targetId(conversationId, 816L), bySource.getValue(1215L).parentId)
        assertEquals(targetId(conversationId, 816L), bySource.getValue(1216L).parentId)
        assertEquals(targetId(conversationId, 816L), bySource.getValue(1218L).parentId)
        assertEquals(targetId(conversationId, 823L), bySource.getValue(1230L).parentId)
        assertEquals(targetId(conversationId, 820L), bySource.getValue(1225L).parentId)

        // Content, roles and preserved fragments.
        assertEquals("USER", bySource.getValue(1L).role)
        assertEquals("主干提问 1", bySource.getValue(1L).content)
        assertEquals("USER", bySource.getValue(823L).role)
        assertEquals("主干提问 823", bySource.getValue(823L).content)
        assertEquals("ASSISTANT", bySource.getValue(1230L).role)
        assertEquals("分支回答 1230", bySource.getValue(1230L).content)
        assertTrue(
            "reasoning text should be imported",
            bySource.getValue(1230L).reasoningContent?.contains("分支思考 1230") == true,
        )
        assertEquals("USER", bySource.getValue(1218L).role)
        assertEquals("分支提问 1218", bySource.getValue(1218L).content)
        assertTrue(
            bySource.getValue(100L).fragmentsJson?.contains("\"type\":\"FILE\"") == true,
        )
        assertTrue(
            bySource.getValue(100L).fragmentsJson?.contains("\"type\":\"RESPONSE\"") == true,
        )
        assertTrue(
            bySource.getValue(1218L).fragmentsJson?.contains("\"type\":\"REQUEST\"") == true,
        )
        assertTrue(
            bySource.getValue(1230L).fragmentsJson?.contains("\"type\":\"FILE\"") == true,
        )
        assertTrue(
            bySource.getValue(1230L).fragmentsJson?.contains("\"type\":\"RESPONSE\"") == true,
        )

        val currentPath = sourcePath(
            messages,
            targetToSource,
            bySource,
            CURRENT_LEAF_SOURCE_ID,
        )
        val alternatePath = sourcePath(
            messages,
            targetToSource,
            bySource,
            ALTERNATE_LEAF_SOURCE_ID,
        )
        assertEquals(SyntheticLongExportFixture.expectedCurrentPathSourceIds, currentPath)
        assertEquals(SyntheticLongExportFixture.expectedAlternatePathSourceIds, alternatePath)
        assertEquals(
            currentPath.take(SHARED_PREFIX_LENGTH),
            alternatePath.take(SHARED_PREFIX_LENGTH),
        )
        assertEquals(817L, currentPath[SHARED_PREFIX_LENGTH])
        assertEquals(ALTERNATE_LEAF_SOURCE_ID, alternatePath[SHARED_PREFIX_LENGTH])
        assertTrue(currentPath.contains(CURRENT_LEAF_PARENT_SOURCE_ID))
        assertFalse(alternatePath.contains(CURRENT_LEAF_PARENT_SOURCE_ID))

        // Room helpers added for the import/repair contract.
        assertEquals(
            LONG_MESSAGE_COUNT,
            database.messageDao().getBySourceMessageIds(conversationId).size,
        )
        assertEquals(
            "分支回答 1230",
            database.messageDao().getBySourceMessageId(conversationId, "1230")?.content,
        )
        assertEquals(
            "分支提问 1218",
            database.messageDao().getBySourceMessageId(conversationId, "1218")?.content,
        )

        // Attachments: 6 refs over 2 files, mirrored on the expected messages and branches.
        val attachments = database.attachmentDao().getByConversation(conversationId)
        assertEquals(ATTACHMENT_REF_COUNT, attachments.size)
        assertEquals(ATTACHMENT_REF_COUNT, attachments.map { it.id }.toSet().size)
        val messageSources = attachments.associate { attachment ->
            targetToSource.getValue(attachment.messageId) to attachment
        }
        assertEquals(SyntheticLongExportFixture.attachmentRefs.keys, messageSources.keys)
        val expectedDirectory = conversationDir(conversationId).canonicalPath + File.separator
        attachments.forEach { attachment ->
            val localPath = attachment.localPath ?: error("localPath missing for ${attachment.id}")
            val file = File(localPath)
            assertTrue("missing local file $localPath", file.isFile)
            assertTrue(
                "file escaped the conversation imports dir: $localPath",
                file.canonicalPath.startsWith(expectedDirectory),
            )
            val expectedImage = SyntheticLongExportFixture.attachmentRefs.getValue(
                targetToSource.getValue(attachment.messageId),
            )
            assertImageContent(file, expectedImage)
            assertTrue("isImage for ${attachment.id}", attachment.isImage)
            assertEquals("image/png", attachment.mimeType)
            assertEquals(expectedImage.fileId, attachment.fileId)
        }
        assertEquals(IMAGE_FILE_COUNT, attachments.map { it.localPath }.toSet().size)

        val currentSources = currentPath.toSet()
        val alternateSources = alternatePath.toSet()
        val currentAttachments = attachments.filter {
            targetToSource.getValue(it.messageId) in currentSources
        }
        val alternateAttachments = attachments.filter {
            targetToSource.getValue(it.messageId) in alternateSources
        }
        assertEquals(3, currentAttachments.size)
        assertEquals(3, alternateAttachments.size)
        // Current path: dawn at 100 and 700 share a file, dusk at 1230 is the second file.
        assertEquals(2, currentAttachments.map { it.localPath }.toSet().size)
        // Alternate path: dawn at 100, 700 and 1218 all share one file.
        assertEquals(1, alternateAttachments.map { it.localPath }.toSet().size)
        assertEquals(
            1,
            attachments.count { targetToSource.getValue(it.messageId) == SIBLING_LEAF_SOURCE_ID },
        )
        assertEquals(
            1,
            attachments.count { targetToSource.getValue(it.messageId) == OTHER_BRANCH_LEAF_SOURCE_ID },
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Preview
    // ---------------------------------------------------------------------------------------------

    @Test
    fun preview_reportsLongTreeAndAttachmentReferencesWithoutWriting() = runBlocking {
        val file = newFixture()
        val preview = importer.preview(uri(file))

        assertEquals(3, preview.exportFormatVersion)
        assertEquals(2, preview.sessions.size)
        assertEquals(0, preview.duplicateCount)
        assertTrue("preview must not write conversations", database.conversationDao().getAll().isEmpty())
        assertTrue("preview must not copy files", importsFiles().isEmpty())

        val long = preview.sessions.first { it.sourceId == LONG_CONVERSATION_ID }
        assertEquals(LONG_TITLE, long.title)
        assertEquals(LONG_MESSAGE_COUNT, long.messageCount)
        assertEquals(LONG_LEAF_COUNT, long.leafCount)
        assertEquals(CURRENT_LEAF_SOURCE_ID, long.currentLeafSourceId)
        assertEquals(ATTACHMENT_REF_COUNT, long.attachmentCount)
        assertEquals(IMAGE_FILE_COUNT, long.imageCount)
        assertEquals(IMAGE_FILE_COUNT, long.distinctAttachmentFiles)
        assertFalse(long.duplicate)
        assertNull(long.error)
        assertEquals(Instant.parse(LONG_UPDATED_AT_ISO).toEpochMilli(), long.updatedAt ?: -1L)

        val short = preview.sessions.first { it.sourceId == SHORT_CONVERSATION_ID }
        assertEquals(SHORT_TITLE, short.title)
        assertEquals(SHORT_MESSAGE_COUNT, short.messageCount)
        assertEquals(SHORT_LEAF_COUNT, short.leafCount)
        assertEquals(SHORT_CURRENT_LEAF_SOURCE_ID, short.currentLeafSourceId)
        assertEquals(0, short.attachmentCount)
        assertEquals(0, short.imageCount)
        assertEquals(0, short.distinctAttachmentFiles)
        assertFalse(short.duplicate)
        assertNull(short.error)
        assertEquals(Instant.parse(SHORT_UPDATED_AT_ISO).toEpochMilli(), short.updatedAt ?: -1L)

        assertEquals(LONG_MESSAGE_COUNT + SHORT_MESSAGE_COUNT, preview.totalMessageCount)
        assertEquals(ATTACHMENT_REF_COUNT, preview.totalAttachmentCount)
        assertEquals(2, preview.validSessions.size)
    }

    @Test
    fun preview_isolatesBrokenSessionAndSelectedImportReportsFailure() = runBlocking {
        val file = newFixture(includeBrokenSession = true)
        val preview = importer.preview(uri(file))
        assertEquals(3, preview.sessions.size)
        assertEquals(2, preview.validSessions.size)
        val broken = preview.sessions.first { it.sourceId == BROKEN_SESSION_ID }
        assertNotNull(broken.error)
        assertTrue(broken.error!!.contains("无法解析"))
        assertEquals("无法读取的会话", broken.title)
        assertEquals(0, broken.messageCount)
        assertNull(preview.sessions.first { it.sourceId == LONG_CONVERSATION_ID }.error)
        assertNull(preview.sessions.first { it.sourceId == SHORT_CONVERSATION_ID }.error)

        val progress = mutableListOf<ImportProgress>()
        val summary = importer.importSelected(
            uri = uri(file),
            selectedSourceIds = setOf(SHORT_CONVERSATION_ID, BROKEN_SESSION_ID),
            duplicatePolicy = ImportDuplicatePolicy.SKIP,
            onProgress = { progress += it },
        )
        assertEquals(1, summary.conversations)
        assertEquals(SHORT_MESSAGE_COUNT, summary.messages)
        assertEquals(0, summary.attachments)
        assertEquals(0, summary.skipped)
        assertEquals(1, summary.failed)
        assertEquals(1, summary.failures.size)
        assertEquals(BROKEN_SESSION_ID, summary.failures.single().sourceId)
        assertTrue(summary.failures.single().message.contains("无法解析"))
        assertEquals(listOf(SHORT_CONVERSATION_ID), summary.importedConversationIds)
        val shortConversation = database.conversationDao().get(SHORT_CONVERSATION_ID)
            ?: error("short conversation was not imported")
        assertNull(shortConversation.sourceConversationId)
        assertEquals(targetId(SHORT_CONVERSATION_ID, 2L), shortConversation.currentLeafId)
        assertEquals(2, database.messageDao().getByConversation(SHORT_CONVERSATION_ID).size)
        assertNull(database.conversationDao().get(LONG_CONVERSATION_ID))
        assertTrue(progress.isNotEmpty())
        assertEquals(1, progress.first().total)
        assertEquals(0, progress.first().current)
        assertEquals(1, progress.last().current)
    }

    // ---------------------------------------------------------------------------------------------
    // Selection and progress
    // ---------------------------------------------------------------------------------------------

    @Test
    fun importSelected_importsOnlyChosenSessionAndMarksItDuplicate() = runBlocking {
        val file = newFixture()
        val summary = importer.importSelected(
            uri = uri(file),
            selectedSourceIds = setOf(SHORT_CONVERSATION_ID),
            duplicatePolicy = ImportDuplicatePolicy.SKIP,
        )
        assertEquals(1, summary.conversations)
        assertEquals(SHORT_MESSAGE_COUNT, summary.messages)
        assertEquals(0, summary.attachments)
        assertEquals(0, summary.skipped)
        assertEquals(0, summary.copied)
        assertEquals(0, summary.failed)
        assertEquals(0, summary.repairedConversations)
        assertEquals(0, summary.repairedAttachments)
        assertTrue(summary.failures.isEmpty())
        assertEquals(listOf(SHORT_CONVERSATION_ID), summary.importedConversationIds)
        assertEquals(1, database.conversationDao().getAll().size)
        assertNull(database.conversationDao().get(LONG_CONVERSATION_ID))
        assertShortConversation(SHORT_CONVERSATION_ID, expectedSourceConversationId = null)

        val refreshed = importer.preview(uri(file))
        assertTrue(refreshed.sessions.first { it.sourceId == SHORT_CONVERSATION_ID }.duplicate)
        assertFalse(refreshed.sessions.first { it.sourceId == LONG_CONVERSATION_ID }.duplicate)
        assertEquals(1, refreshed.duplicateCount)
    }

    @Test
    fun importSelected_reportsProgressForMultipleSessions() = runBlocking {
        val file = newFixture()
        val progress = mutableListOf<ImportProgress>()
        val summary = importer.importSelected(
            uri = uri(file),
            selectedSourceIds = setOf(LONG_CONVERSATION_ID, SHORT_CONVERSATION_ID),
            duplicatePolicy = ImportDuplicatePolicy.SKIP,
            onProgress = { progress += it },
        )
        assertEquals(2, summary.conversations)
        assertEquals(LONG_MESSAGE_COUNT + SHORT_MESSAGE_COUNT, summary.messages)
        assertEquals(ATTACHMENT_REF_COUNT, summary.attachments)
        assertEquals(0, summary.failed)
        assertEquals(2, database.conversationDao().getAll().size)
        assertEquals(LONG_MESSAGE_COUNT, database.messageDao().getByConversation(LONG_CONVERSATION_ID).size)
        assertEquals(SHORT_MESSAGE_COUNT, database.messageDao().getByConversation(SHORT_CONVERSATION_ID).size)

        assertTrue("progress should be emitted", progress.isNotEmpty())
        assertEquals(0, progress.first().current)
        assertEquals(2, progress.first().total)
        assertEquals(2, progress.last().current)
        assertEquals(2, progress.last().total)
        assertTrue(progress.all { it.total == 2 && it.current in 0..2 })
        assertTrue(
            "progress must never move backwards",
            progress.zipWithNext().all { (before, after) -> before.current <= after.current },
        )
        val titles = progress.map { it.sessionTitle }.filter { it.isNotBlank() }.toSet()
        assertEquals(setOf(LONG_TITLE, SHORT_TITLE), titles)
        assertTrue(progress.any { it.current == 1 && it.total == 2 && it.sessionTitle.isNotBlank() })
    }

    // ---------------------------------------------------------------------------------------------
    // SKIP / COPY
    // ---------------------------------------------------------------------------------------------

    @Test
    fun importSelected_skipsExistingConversationWithoutChangingIt() = runBlocking {
        val file = newFixture()
        val first = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        assertEquals(1, first.conversations)
        assertEquals(LONG_MESSAGE_COUNT, first.messages)
        assertEquals(ATTACHMENT_REF_COUNT, first.attachments)
        assertLongTreePreserved(LONG_CONVERSATION_ID, LONG_TITLE, null)
        val beforeConversation = database.conversationDao().get(LONG_CONVERSATION_ID)
        val beforeMessages = database.messageDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }
        val beforeAttachments = database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }

        val preview = importer.preview(uri(file))
        assertTrue(preview.sessions.first { it.sourceId == LONG_CONVERSATION_ID }.duplicate)

        val skipped = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        assertEquals(0, skipped.conversations)
        assertEquals(0, skipped.messages)
        assertEquals(0, skipped.attachments)
        assertEquals(1, skipped.skipped)
        assertEquals(0, skipped.copied)
        assertEquals(0, skipped.failed)
        assertTrue(skipped.imported.isEmpty())
        assertEquals(1, database.conversationDao().getAll().size)
        assertEquals(beforeConversation, database.conversationDao().get(LONG_CONVERSATION_ID))
        assertEquals(beforeMessages, database.messageDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id })
        assertEquals(
            beforeAttachments,
            database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id },
        )
    }

    @Test
    fun importSelected_copiesDuplicateWithIndependentBranchesAndAttachments() = runBlocking {
        val file = newFixture()
        val first = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        assertEquals(1, first.conversations)
        val originalConversation = database.conversationDao().get(LONG_CONVERSATION_ID)
        val originalMessages = database.messageDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }
        val originalAttachments = database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }

        val preview = importer.preview(uri(file))
        assertTrue(preview.sessions.first { it.sourceId == LONG_CONVERSATION_ID }.duplicate)
        assertEquals(1, preview.duplicateCount)

        val copySummary = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.COPY)
        assertEquals(1, copySummary.conversations)
        assertEquals(LONG_MESSAGE_COUNT, copySummary.messages)
        assertEquals(ATTACHMENT_REF_COUNT, copySummary.attachments)
        assertEquals(0, copySummary.skipped)
        assertEquals(1, copySummary.copied)
        assertEquals(0, copySummary.failed)
        assertEquals(0, copySummary.repairedConversations)
        assertEquals(0, copySummary.repairedAttachments)
        val copiedRef = copySummary.imported.single()
        assertTrue(copiedRef.copied)
        assertEquals(LONG_MESSAGE_COUNT, copiedRef.messageCount)
        val copyId = copiedRef.conversationId
        assertNotEquals(LONG_CONVERSATION_ID, copyId)
        assertTrue(
            "copy id should derive from the source id: $copyId",
            copyId.startsWith("$LONG_CONVERSATION_ID-copy-"),
        )
        assertEquals("$LONG_TITLE（副本）", copiedRef.title)
        assertEquals(2, database.conversationDao().getAll().size)
        val copyConversation = database.conversationDao().get(copyId) ?: error("copy conversation missing")
        assertEquals(LONG_CONVERSATION_ID, copyConversation.sourceConversationId)
        assertEquals("default", copyConversation.workspaceId)
        assertEquals("$LONG_TITLE（副本）", copyConversation.title)

        // The original is untouched and the copy keeps the complete tree and its own files.
        assertEquals(originalConversation, database.conversationDao().get(LONG_CONVERSATION_ID))
        assertEquals(originalMessages, database.messageDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id })
        assertEquals(
            originalAttachments,
            database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id },
        )
        assertLongTreePreserved(LONG_CONVERSATION_ID, LONG_TITLE, null)
        assertLongTreePreserved(copyId, "$LONG_TITLE（副本）", LONG_CONVERSATION_ID)

        val originalPaths = originalAttachments.mapNotNull { it.localPath }.toSet()
        val copyPaths = database.attachmentDao().getByConversation(copyId).mapNotNull { it.localPath }.toSet()
        assertTrue("copy files must live in a separate directory", originalPaths.intersect(copyPaths).isEmpty())
        copyPaths.forEach { path ->
            assertTrue(
                File(path).canonicalPath.startsWith(conversationDir(copyId).canonicalPath + File.separator),
            )
        }

        // A second copy still creates a distinct conversation id.
        val thirdSummary = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.COPY)
        assertEquals(1, thirdSummary.conversations)
        assertEquals(1, thirdSummary.copied)
        assertEquals(3, database.conversationDao().getAll().size)
        val thirdId = thirdSummary.imported.single().conversationId
        assertNotEquals(LONG_CONVERSATION_ID, thirdId)
        assertNotEquals(copyId, thirdId)
        assertEquals(LONG_MESSAGE_COUNT, database.messageDao().getByConversation(thirdId).size)
    }

    @Test
    fun duplicateDetection_findsCopiesWhenOriginalIsGone() = runBlocking {
        val file = newFixture()
        importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        val copyId = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.COPY)
            .imported.single().conversationId
        database.conversationDao().delete(LONG_CONVERSATION_ID)
        assertNull(database.conversationDao().get(LONG_CONVERSATION_ID))
        assertEquals(listOf(copyId), database.conversationDao().getBySourceConversationId(LONG_CONVERSATION_ID).map { it.id })

        val preview = importer.preview(uri(file))
        val long = preview.sessions.first { it.sourceId == LONG_CONVERSATION_ID }
        assertTrue("a surviving copy must still mark the session as duplicate", long.duplicate)

        val skipped = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        assertEquals(0, skipped.conversations)
        assertEquals(1, skipped.skipped)
        assertEquals(0, skipped.failed)
        assertEquals(listOf(copyId), database.conversationDao().getAll().map { it.id })
    }

    // ---------------------------------------------------------------------------------------------
    // REPAIR (only fill missing attachments)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun repair_fillsMissingAttachmentFilesAndRowsOnly() = runBlocking {
        val file = newFixture()
        val initial = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        assertEquals(1, initial.conversations)
        val beforeConversation = database.conversationDao().get(LONG_CONVERSATION_ID)
        val beforeMessages = database.messageDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }
        val beforeAttachments = database.attachmentDao().getByConversation(LONG_CONVERSATION_ID)
            .associateBy { it.id }

        val target100 = targetId(LONG_CONVERSATION_ID, 100L)
        val target700 = targetId(LONG_CONVERSATION_ID, 700L)
        val target1215 = targetId(LONG_CONVERSATION_ID, 1215L)
        val target1218 = targetId(LONG_CONVERSATION_ID, 1218L)
        val target1225 = targetId(LONG_CONVERSATION_ID, 1225L)
        val target1230 = targetId(LONG_CONVERSATION_ID, 1230L)
        val aRow100 = beforeAttachments.getValue("$target100:$IMAGE_A_ID")
        val aRow700 = beforeAttachments.getValue("$target700:$IMAGE_A_ID")
        val aRow1215 = beforeAttachments.getValue("$target1215:$IMAGE_A_ID")
        val aRow1218 = beforeAttachments.getValue("$target1218:$IMAGE_A_ID")
        val bRow1225 = beforeAttachments.getValue("$target1225:$IMAGE_B_ID")
        val bRow1230 = beforeAttachments.getValue("$target1230:$IMAGE_B_ID")
        val aPath = aRow100.localPath ?: error("dawn local path missing")
        val bPath = bRow1225.localPath ?: error("dusk local path missing")
        assertEquals(aPath, aRow700.localPath)
        assertEquals(aPath, aRow1215.localPath)
        assertEquals(aPath, aRow1218.localPath)
        assertEquals(bPath, bRow1230.localPath)
        assertImageContent(File(aPath), imageA)
        assertImageContent(File(bPath), imageB)

        // 1) delete the dusk file; 2) clear localPath on one dusk row; 3) delete the 1215 row;
        // 4) add an unrelated attachment that repair must leave alone.
        assertTrue(File(bPath).delete())
        database.attachmentDao().update(bRow1230.copy(localPath = null))
        val removedId = "$target1215:$IMAGE_A_ID"
        database.openHelper.writableDatabase.execSQL(
            "DELETE FROM attachments WHERE id = ?",
            arrayOf<Any?>(removedId),
        )
        val extraFile = File(conversationDir(LONG_CONVERSATION_ID), "extra.txt")
        extraFile.writeText("extra")
        val extra = AttachmentEntity(
            id = "$target100:extra-file",
            conversationId = LONG_CONVERSATION_ID,
            messageId = target100,
            fileId = "extra-file",
            fileName = "extra.txt",
            mimeType = "text/plain",
            sizeBytes = extraFile.length(),
            localPath = extraFile.absolutePath,
            exportPath = null,
            isImage = false,
            createdAt = aRow100.createdAt,
        )
        database.attachmentDao().insert(extra)
        assertEquals(6, database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).size)

        val repair = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.REPAIR)
        assertEquals(0, repair.conversations)
        assertEquals(0, repair.messages)
        assertEquals(0, repair.attachments)
        assertEquals(0, repair.skipped)
        assertEquals(0, repair.copied)
        assertEquals(0, repair.failed)
        assertEquals(1, repair.repairedConversations)
        assertEquals(3, repair.repairedAttachments)
        assertTrue(repair.imported.isEmpty())
        assertTrue(repair.failures.isEmpty())

        // Conversation, messages and untouched attachments are unchanged.
        assertEquals(beforeConversation, database.conversationDao().get(LONG_CONVERSATION_ID))
        assertEquals(beforeMessages, database.messageDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id })
        val after = database.attachmentDao().getByConversation(LONG_CONVERSATION_ID)
        assertEquals(7, after.size) // six export refs + unrelated row
        val afterById = after.associateBy { it.id }
        assertEquals(aRow100, afterById.getValue("$target100:$IMAGE_A_ID"))
        assertEquals(aRow700, afterById.getValue("$target700:$IMAGE_A_ID"))
        assertEquals(aRow1218, afterById.getValue("$target1218:$IMAGE_A_ID"))
        assertEquals(extra, afterById.getValue(extra.id))

        // The deleted row is reinserted with its original id and the shared dawn file.
        val restored1215 = afterById.getValue(removedId)
        assertEquals(aPath, restored1215.localPath)
        assertEquals(aRow1215.sizeBytes, restored1215.sizeBytes)
        assertImageContent(File(aPath), imageA)

        // Both dusk rows point at the restored file.
        val restored1225 = afterById.getValue("$target1225:$IMAGE_B_ID")
        val restored1230 = afterById.getValue("$target1230:$IMAGE_B_ID")
        assertEquals(bPath, restored1225.localPath)
        assertEquals(bPath, restored1230.localPath)
        assertImageContent(File(bPath), imageB)

        val exportRows = after.filter { it.id != extra.id }
        assertEquals(ATTACHMENT_REF_COUNT, exportRows.size)
        assertEquals(
            setOf(
                "$target100:$IMAGE_A_ID",
                "$target700:$IMAGE_A_ID",
                "$target1215:$IMAGE_A_ID",
                "$target1218:$IMAGE_A_ID",
                "$target1225:$IMAGE_B_ID",
                "$target1230:$IMAGE_B_ID",
            ),
            exportRows.map { it.id }.toSet(),
        )
        exportRows.forEach { row ->
            val path = row.localPath ?: error("localPath still missing for ${row.id}")
            assertTrue("missing file after repair for ${row.id}", File(path).isFile)
        }

        // A second repair finds nothing missing and changes nothing.
        val second = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.REPAIR)
        assertEquals(0, second.conversations)
        assertEquals(0, second.attachments)
        assertEquals(0, second.failed)
        assertEquals(1, second.repairedConversations)
        assertEquals(0, second.repairedAttachments)
        assertTrue(second.failures.isEmpty())
        assertEquals(
            after.sortedBy { it.id },
            database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id },
        )
    }

    @Test
    fun repair_checksDirectAndCopiedConversations() = runBlocking {
        val file = newFixture()
        importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        val copySummary = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.COPY)
        val copyId = copySummary.imported.single().conversationId
        val copyAttachments = database.attachmentDao().getByConversation(copyId)
        val copyDuskRows = copyAttachments.filter { it.fileName == IMAGE_B_NAME }
        assertEquals(2, copyDuskRows.size)
        val copyDuskPath = copyDuskRows.first().localPath ?: error("copy dusk path missing")
        assertTrue(File(copyDuskPath).delete())
        val originalBefore = database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }

        val repair = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.REPAIR)
        assertEquals(0, repair.conversations)
        assertEquals(0, repair.attachments)
        assertEquals(0, repair.failed)
        assertEquals(2, repair.repairedConversations)
        // Both dusk rows share one file; restoring it fixes both rows, and only the first
        // missing row needs to be updated because the second row already points at that path.
        assertEquals(1, repair.repairedAttachments)
        assertTrue(repair.failures.isEmpty())

        assertImageContent(File(copyDuskPath), imageB)
        database.attachmentDao().getByConversation(copyId)
            .filter { it.fileName == IMAGE_B_NAME }
            .forEach { row ->
                assertEquals(copyDuskPath, row.localPath)
                assertImageContent(File(row.localPath!!), imageB)
            }
        assertEquals(
            originalBefore,
            database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id },
        )
        assertLongTreePreserved(LONG_CONVERSATION_ID, LONG_TITLE, null)
        assertLongTreePreserved(copyId, "$LONG_TITLE（副本）", LONG_CONVERSATION_ID)

        val second = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.REPAIR)
        assertEquals(2, second.repairedConversations)
        assertEquals(0, second.repairedAttachments)
        assertEquals(0, second.failed)
        assertTrue(second.failures.isEmpty())
    }

    @Test
    fun repairFailure_rollsBackAndCleansFilesCreatedThisRun() = runBlocking {
        val file = newFixture()
        importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        val beforeConversation = database.conversationDao().get(LONG_CONVERSATION_ID)
        val beforeMessages = database.messageDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }
        val beforeAttachments = database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }
        val aPath = beforeAttachments.first { it.fileName == IMAGE_A_NAME }.localPath
            ?: error("dawn local path missing")
        val bPath = beforeAttachments.first { it.fileName == IMAGE_B_NAME }.localPath
            ?: error("dusk local path missing")
        // Both shared files are gone, so repair first restores dawn and then hits the oversized dusk.
        assertTrue(File(aPath).delete())
        assertTrue(File(bPath).delete())
        val limitBytes = imageA.bytes.size + 16L
        assertTrue("image A must fit the test limit", imageA.bytes.size <= limitBytes)
        assertTrue("image B must exceed the test limit", imageB.bytes.size > limitBytes)
        val limited = importerWith(ImportLimits(maxAttachmentBytes = limitBytes))

        val repair = limited.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.REPAIR)
        assertEquals(0, repair.conversations)
        assertEquals(0, repair.messages)
        assertEquals(0, repair.attachments)
        assertEquals(0, repair.skipped)
        assertEquals(1, repair.repairedConversations)
        assertEquals(0, repair.repairedAttachments)
        assertEquals(1, repair.failed)
        val failure = repair.failures.single()
        assertEquals(LONG_CONVERSATION_ID, failure.sourceId)
        assertEquals(LONG_TITLE, failure.title)
        assertTrue("unexpected repair failure: ${failure.message}", failure.message.contains("补齐附件失败"))
        assertTrue(
            "the oversized dusk attachment should be named: ${failure.message}",
            failure.message.contains("超过单文件大小上限"),
        )

        // The repair transaction rolled back: conversation, messages and attachment rows are untouched.
        assertEquals(beforeConversation, database.conversationDao().get(LONG_CONVERSATION_ID))
        assertEquals(beforeMessages, database.messageDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id })
        assertEquals(
            beforeAttachments,
            database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id },
        )
        // dawn was restored during the attempt and must be removed again; dusk was never written.
        assertFalse("repaired dawn file must be cleaned on failure", File(aPath).exists())
        assertFalse("oversized dusk file must not exist", File(bPath).exists())
        assertTrue(
            "no copied attachment may remain after a failed repair",
            importsFiles().none { fileOnDisk ->
                val bytes = fileOnDisk.readBytes()
                bytes.contentEquals(imageA.bytes) || bytes.contentEquals(imageB.bytes)
            },
        )
    }

    @Test
    fun repair_importsNormallyWhenNoDuplicateExists() = runBlocking {
        val file = newFixture()
        val summary = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.REPAIR)
        assertEquals(1, summary.conversations)
        assertEquals(LONG_MESSAGE_COUNT, summary.messages)
        assertEquals(ATTACHMENT_REF_COUNT, summary.attachments)
        assertEquals(0, summary.skipped)
        assertEquals(0, summary.copied)
        assertEquals(0, summary.failed)
        assertEquals(0, summary.repairedConversations)
        assertEquals(0, summary.repairedAttachments)
        assertTrue(summary.failures.isEmpty())
        assertEquals(listOf(LONG_CONVERSATION_ID), summary.importedConversationIds)
        assertLongTreePreserved(LONG_CONVERSATION_ID, LONG_TITLE, null)
    }

    // ---------------------------------------------------------------------------------------------
    // Traversal, oversize, cleanup and legacy compatibility
    // ---------------------------------------------------------------------------------------------

    @Test
    fun traversalStylePathsAreRejectedAndRepairReportsUnresolvedAttachments() = runBlocking {
        val crafted = newFixture(maliciousPaths = true)
        val traversalEntryName = SyntheticLongExportFixture.maliciousAttachmentExportPath()
        val file = try {
            ZipFile(crafted).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                assertTrue(
                    "fixture must contain the traversal entry: $names",
                    names.contains(traversalEntryName),
                )
            }
            crafted
        } catch (platformRejection: ZipException) {
            // Android 16 SafeZipPathValidatorCallback throws inside ZipFile's constructor (initCEN).
            assertTrue(
                "unexpected platform ZipException: ${platformRejection.message}",
                platformRejection.message.orEmpty().contains("Invalid zip entry path", ignoreCase = true) ||
                    platformRejection.message.orEmpty().contains("evil.png"),
            )

            // Production also opens archives with ZipFile, so on Android 16 it rejects the raw archive
            // up front. Verify that rejection is safe: no copies and no database rows.
            val previewFailure = runCatching { importer.preview(uri(crafted)) }.exceptionOrNull()
            assertTrue(
                "expected DeepSeekExportException from platform-rejected preview, got $previewFailure",
                previewFailure is DeepSeekExportException,
            )
            val importFailure = runCatching {
                importer.importSelected(
                    uri(crafted),
                    setOf(LONG_CONVERSATION_ID),
                    ImportDuplicatePolicy.SKIP,
                )
            }.exceptionOrNull()
            assertTrue(
                "expected DeepSeekExportException from platform-rejected import, got $importFailure",
                importFailure is DeepSeekExportException,
            )
            assertNull(database.conversationDao().get(LONG_CONVERSATION_ID))
            assertTrue("rejected import must not copy files", importsFiles().isEmpty())

            // Rename only ZIP header entry names so production ZipFile can open the package, keeping
            // JSON traversal export_path/file_name values intact to test importer's own checks.
            withoutTraversalZipEntryNames(crafted).also { neutralized ->
                ZipFile(neutralized).use { zip ->
                    val names = zip.entries().asSequence().map { it.name }.toList()
                    assertTrue("neutralized zip still has '..' segments: $names", names.none { name -> name.split('/').contains("..") })
                    assertTrue(names.contains(traversalEntryName.replace("..", "__")))
                    assertTrue(names.contains(SyntheticLongExportFixture.exportPathFor(imageB)))
                }
            }
        }
        val preview = importer.preview(uri(file))
        val longPreview = preview.sessions.first { it.sourceId == LONG_CONVERSATION_ID }
        assertNull(longPreview.error)
        assertEquals(ATTACHMENT_REF_COUNT, longPreview.attachmentCount)
        assertEquals(IMAGE_FILE_COUNT, longPreview.imageCount)
        assertEquals(IMAGE_FILE_COUNT, longPreview.distinctAttachmentFiles)
        assertTrue("preview must not copy files", importsFiles().isEmpty())

        val summary = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        assertEquals(1, summary.conversations)
        assertEquals(LONG_MESSAGE_COUNT, summary.messages)
        assertEquals(ATTACHMENT_REF_COUNT, summary.attachments)
        assertEquals(0, summary.failed)
        val conversation = database.conversationDao().get(LONG_CONVERSATION_ID)
            ?: error("long conversation was not imported")
        assertEquals(targetId(LONG_CONVERSATION_ID, CURRENT_LEAF_SOURCE_ID), conversation.currentLeafId)

        val attachments = database.attachmentDao().getByConversation(LONG_CONVERSATION_ID)
        val rejectedRows = attachments.filter { it.fileName == "../../evil.png" }
        assertEquals(4, rejectedRows.size)
        rejectedRows.forEach { row ->
            assertNull("traversal attachment must not resolve: ${row.id}", row.localPath)
        }
        val duskRows = attachments.filter { it.fileName == "../../dusk.png" }
        assertEquals(2, duskRows.size)
        val duskPaths = duskRows.mapNotNull { it.localPath }.toSet()
        assertEquals(1, duskPaths.size)
        val duskPath = duskPaths.single()
        assertTrue(
            File(duskPath).canonicalPath.startsWith(
                conversationDir(LONG_CONVERSATION_ID).canonicalPath + File.separator,
            ),
        )
        assertImageContent(File(duskPath), imageB)
        assertFalse("sanitized filename must not keep separators", File(duskPath).name.contains('/'))

        assertFalse("evil entry must not be extracted next to app files", File(context.filesDir, "evil.png").exists())
        assertFalse(File(context.filesDir.parentFile, "evil.png").exists())
        val filesOnDisk = context.filesDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue(
            "no file may carry the traversal marker",
            filesOnDisk.none { it.readBytes().contentEquals(evilMarker) },
        )
        assertTrue(
            "no extracted file may keep an evil name: ${filesOnDisk.filter { it.name.contains("evil", ignoreCase = true) }}",
            filesOnDisk.none { it.name.contains("evil", ignoreCase = true) },
        )

        // Repair cannot fill the four rejected references; it must report them and change nothing.
        val repair = importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.REPAIR)
        assertEquals(0, repair.conversations)
        assertEquals(0, repair.attachments)
        assertEquals(1, repair.failed)
        assertEquals(1, repair.repairedConversations)
        assertEquals(0, repair.repairedAttachments)
        val failure = repair.failures.single()
        assertEquals(LONG_CONVERSATION_ID, failure.sourceId)
        assertEquals(LONG_TITLE, failure.title)
        assertTrue(
            "unexpected repair failure: ${failure.message}",
            failure.message.contains("4 处附件无法补齐"),
        )
        assertEquals(
            attachments.sortedBy { it.id },
            database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id },
        )
        assertEquals(
            LONG_MESSAGE_COUNT,
            database.messageDao().getByConversation(LONG_CONVERSATION_ID).size,
        )
        assertTrue(
            "repair must not extract the traversal entry either",
            context.filesDir.walkTopDown().filter { it.isFile }.none { it.readBytes().contentEquals(evilMarker) },
        )
    }

    @Test
    fun oversizedAttachment_failsConversationAndCleansFilesCreatedThisRun() = runBlocking {
        val file = newFixture()
        val limitBytes = imageA.bytes.size + 16L
        assertTrue("image B must exceed the test limit", imageB.bytes.size > limitBytes)
        val limited = importerWith(ImportLimits(maxAttachmentBytes = limitBytes))

        val preview = limited.preview(uri(file))
        val longPreview = preview.sessions.first { it.sourceId == LONG_CONVERSATION_ID }
        assertNotNull(longPreview.error)
        assertTrue(longPreview.error!!.contains("超过单文件大小上限"))
        assertNull(preview.sessions.first { it.sourceId == SHORT_CONVERSATION_ID }.error)
        assertTrue("preview must not copy files", importsFiles().isEmpty())

        val summary = limited.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        assertEquals(0, summary.conversations)
        assertEquals(0, summary.messages)
        assertEquals(0, summary.attachments)
        assertEquals(0, summary.skipped)
        assertEquals(0, summary.copied)
        assertEquals(1, summary.failed)
        val failure = summary.failures.single()
        assertEquals(LONG_CONVERSATION_ID, failure.sourceId)
        assertTrue("unexpected failure: ${failure.message}", failure.message.contains("超过单文件大小上限"))

        assertTrue(database.conversationDao().getAll().isEmpty())
        assertTrue(database.messageDao().getByConversation(LONG_CONVERSATION_ID).isEmpty())
        assertTrue(database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).isEmpty())
        assertFalse(
            "conversation directory must be removed after the failed import",
            conversationDir(LONG_CONVERSATION_ID).exists(),
        )
        assertTrue(
            "no copied attachment may remain after cleanup",
            importsFiles().none { fileOnDisk ->
                val bytes = fileOnDisk.readBytes()
                bytes.contentEquals(imageA.bytes) || bytes.contentEquals(imageB.bytes)
            },
        )
    }

    @Test
    fun oversizedSessionEntryAndPackageAreRejectedSafely() = runBlocking {
        val file = newFixture()
        val (shortSize, longSize) = ZipFile(file).use { zip ->
            val shortEntry = zip.getEntry("chat_sessions/$SHORT_CONVERSATION_ID.json")
            val longEntry = zip.getEntry("chat_sessions/$LONG_CONVERSATION_ID.json")
            (shortEntry?.size ?: -1L) to (longEntry?.size ?: -1L)
        }
        assertTrue("short JSON should be smaller than long JSON", shortSize > 0L && shortSize < longSize)
        val sessionLimit = shortSize + (longSize - shortSize) / 2
        val limitedSession = importerWith(ImportLimits(maxSessionBytes = sessionLimit))

        val preview = limitedSession.preview(uri(file))
        val longPreview = preview.sessions.first { it.sourceId == LONG_CONVERSATION_ID }
        assertNotNull(longPreview.error)
        assertTrue(longPreview.error!!.contains("超过大小上限"))
        val shortPreview = preview.sessions.first { it.sourceId == SHORT_CONVERSATION_ID }
        assertNull(shortPreview.error)
        assertEquals(SHORT_MESSAGE_COUNT, shortPreview.messageCount)

        val selected = limitedSession.importSelected(
            uri = uri(file),
            selectedSourceIds = setOf(LONG_CONVERSATION_ID),
            duplicatePolicy = ImportDuplicatePolicy.SKIP,
        )
        assertEquals(0, selected.conversations)
        assertEquals(1, selected.failed)
        assertTrue(selected.failures.single().message.contains("超过大小上限"))
        assertTrue(database.conversationDao().getAll().isEmpty())

        val legacyError = runCatching { limitedSession.importFromUri(uri(file)) }.exceptionOrNull()
        assertTrue("legacy import should throw", legacyError is DeepSeekExportException)
        assertTrue(legacyError?.message?.contains("超过大小上限") == true)
        assertTrue(database.conversationDao().getAll().isEmpty())

        val packageLimit = (file.length() / 2).coerceAtLeast(1L)
        val limitedPackage = importerWith(ImportLimits(maxPackageBytes = packageLimit))
        val packageError = runCatching { limitedPackage.preview(uri(file)) }.exceptionOrNull()
        assertTrue("package over limit should throw", packageError is DeepSeekExportException)
        assertTrue(packageError?.message?.contains("导出包") == true)
        assertTrue(packageError?.message?.contains("超过大小上限") == true)
        assertTrue(database.conversationDao().getAll().isEmpty())
    }

    @Test
    fun databaseFailure_rollsBackAndCleansFilesCreatedThisRun() = runBlocking {
        val file = newFixture()
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_attachment_insert BEFORE INSERT ON attachments " +
                "WHEN NEW.conversationId = '$LONG_CONVERSATION_ID' " +
                "BEGIN SELECT RAISE(ABORT, 'forced attachment failure'); END",
        )
        val summary = try {
            importer.importSelected(uri(file), setOf(LONG_CONVERSATION_ID), ImportDuplicatePolicy.SKIP)
        } finally {
            database.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_attachment_insert")
        }
        assertEquals(0, summary.conversations)
        assertEquals(0, summary.messages)
        assertEquals(0, summary.attachments)
        assertEquals(1, summary.failed)
        assertTrue(
            "unexpected failure: ${summary.failures.single().message}",
            summary.failures.single().message.contains("导入失败"),
        )
        assertTrue(database.conversationDao().getAll().isEmpty())
        assertTrue(database.messageDao().getByConversation(LONG_CONVERSATION_ID).isEmpty())
        assertTrue(database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).isEmpty())
        assertFalse(
            "conversation directory must be removed after rollback",
            conversationDir(LONG_CONVERSATION_ID).exists(),
        )
        assertTrue(
            "no copied attachment may remain after rollback",
            importsFiles().none { fileOnDisk ->
                val bytes = fileOnDisk.readBytes()
                bytes.contentEquals(imageA.bytes) || bytes.contentEquals(imageB.bytes)
            },
        )
    }

    @Test
    fun importFromUri_keepsLegacyAllSessionsSemanticsAndSkipsById() = runBlocking {
        val file = newFixture()
        val first = importer.importFromUri(uri(file))
        assertEquals(2, first.conversations)
        assertEquals(LONG_MESSAGE_COUNT + SHORT_MESSAGE_COUNT, first.messages)
        assertEquals(ATTACHMENT_REF_COUNT, first.attachments)
        assertEquals(0, first.skipped)
        assertEquals(0, first.copied)
        assertEquals(0, first.failed)
        assertEquals(0, first.repairedConversations)
        assertEquals(0, first.repairedAttachments)
        assertTrue(first.failures.isEmpty())
        assertEquals(
            setOf(LONG_CONVERSATION_ID, SHORT_CONVERSATION_ID),
            first.imported.map { it.sourceId }.toSet(),
        )
        assertEquals(2, database.conversationDao().getAll().size)
        assertLongTreePreserved(LONG_CONVERSATION_ID, LONG_TITLE, null)
        assertShortConversation(SHORT_CONVERSATION_ID, expectedSourceConversationId = null)

        val messagesBefore = database.messageDao().getByConversation(LONG_CONVERSATION_ID).size
        val attachmentsBefore = database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id }
        val second = importer.importFromUri(uri(file))
        assertEquals(0, second.conversations)
        assertEquals(0, second.messages)
        assertEquals(0, second.attachments)
        assertEquals(2, second.skipped)
        assertTrue(second.imported.isEmpty())
        assertEquals(2, database.conversationDao().getAll().size)
        assertEquals(messagesBefore, database.messageDao().getByConversation(LONG_CONVERSATION_ID).size)
        assertEquals(
            attachmentsBefore,
            database.attachmentDao().getByConversation(LONG_CONVERSATION_ID).sortedBy { it.id },
        )
    }
}

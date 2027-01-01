package com.example.dalyoko.ui.studio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentStudioAuditJvmTest {
    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { it.deleteOnExit() }

    private fun zipBytes(entries: Map<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            entries.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    // ---------- N131 ----------

    @Test
    fun n131_reversedAndOutOfBoundsSelectionIsNormalizedBeforeSlicing() {
        assertEquals(3 to 8, normalizeStudioSelection(11, 8, 3))
        assertEquals(0 to 11, normalizeStudioSelection(11, 99, -5))
        assertEquals(2 to 5, normalizeStudioSelection(11, 2, 5))
        val text = "hello world"
        val (s, e) = normalizeStudioSelection(text.length, 8, 3)
        val replaced = text.substring(0, s) + "X" + text.substring(e)
        assertEquals("helXrld", replaced)
    }

    // ---------- N132 / N134 / N142 ----------

    @Test
    fun n132_selectionOnlyChangeDoesNotDirtyDocumentButTextEditDoes() {
        val clean = StudioDirtyState(modified = false, revision = 10L, generation = 2L)
        val afterSelect = reduceStudioTextChange(clean, "abc", "abc")
        assertFalse("selection-only change must not mark modified", afterSelect.modified)
        assertEquals("selection-only change must not bump revision", clean.revision, afterSelect.revision)

        val afterEdit = reduceStudioTextChange(afterSelect, "abc", "abcd")
        assertTrue(afterEdit.modified)
        assertEquals(afterSelect.revision + 1, afterEdit.revision)
    }

    @Test
    fun n134_shareAppendAndFailedIoNeverClearDirtyFlagWhileRealSaveDoes() {
        val dirty = StudioDirtyState(modified = true, revision = 5L, generation = 1L)
        val kindsThatDoNotPersistCleanState = listOf(
            StudioIoKind.SHARE_DOCUMENT,
            StudioIoKind.APPEND_TEXT_PAGE,
            StudioIoKind.PDF_PAGE_EDIT,
            StudioIoKind.OTHER,
        )
        for (kind in kindsThatDoNotPersistCleanState) {
            val after = completeStudioIo(dirty, kind, opRevision = 5L, opGeneration = 1L, success = true)
            assertTrue("$kind success must not clear modified flag", after.modified)
        }
        assertTrue("failed save must keep dirty", completeStudioIo(dirty, StudioIoKind.SAVE_WORKSPACE, 5L, 1L, success = false).modified)
        assertTrue("failed export must keep dirty", completeStudioIo(dirty, StudioIoKind.EXPORT_DOCUMENT, 5L, 1L, success = false).modified)
        assertFalse("successful export clears dirty", completeStudioIo(dirty, StudioIoKind.EXPORT_DOCUMENT, 5L, 1L, success = true).modified)
        assertFalse("successful workspace save clears dirty", completeStudioIo(dirty, StudioIoKind.SAVE_WORKSPACE, 5L, 1L, success = true).modified)
    }

    @Test
    fun n142_staleIoCompletionCannotClearConcurrentEditsOrNewlyLoadedDoc() {
        val opStart = StudioDirtyState(modified = true, revision = 5L, generation = 1L)
        val editedDuringIo = reduceStudioTextChange(opStart, "a", "ab")
        val afterStaleSave = completeStudioIo(editedDuringIo, StudioIoKind.SAVE_WORKSPACE, opRevision = 5L, opGeneration = 1L, success = true)
        assertTrue("edit made while save IO was running must remain dirty", afterStaleSave.modified)

        val loaded = resetStudioDirtyForLoadedDoc(editedDuringIo)
        assertFalse(loaded.modified)
        assertEquals("loading a new document must advance generation", editedDuringIo.generation + 1, loaded.generation)
        val editedNewDoc = markStudioEdited(loaded)
        assertTrue(editedNewDoc.modified)
        val afterOldDocIo = completeStudioIo(editedNewDoc, StudioIoKind.EXPORT_DOCUMENT, opRevision = opStart.revision, opGeneration = opStart.generation, success = true)
        assertTrue("IO started on previous document generation must not clear current document dirty state", afterOldDocIo.modified)
    }

    // ---------- N133 ----------

    @Test
    fun n133_dirtyOpenButtonRequiresConfirmationAndConfirmKeepsDirtyUntilLoaded() {
        assertEquals("open", onOpenButtonClicked(modified = true))
        assertNull(onOpenButtonClicked(modified = false))
        assertTrue("confirming open must not clear dirty before new document is actually loaded", modifiedAfterDiscardConfirm("open", true))
        assertFalse(modifiedAfterDiscardConfirm("new", true))
        assertFalse(modifiedAfterDiscardConfirm("back", true))
    }

    @Test
    fun n133_cancelledOrFailedOpenPreservesContentDirtySelectionAndUndoHistory() {
        val current = StudioOpenState(
            title = "未保存草稿",
            text = "这是未保存的正文内容",
            sourceLabel = "手机文件：draft.md",
            isPdfMode = false,
            selectionStart = 3,
            selectionEnd = 9,
            modified = true,
            undoDepth = 4,
            redoDepth = 2,
            generation = 7L,
        )
        assertEquals(current, reduceOpenDocumentResult(current, StudioOpenOutcome.Cancelled))
        assertEquals(current, reduceOpenDocumentResult(current, StudioOpenOutcome.Failed("Word 解析失败")))

        val loaded = reduceOpenDocumentResult(current, StudioOpenOutcome.Loaded("新文档", "新正文", "手机文件：new.txt", false))
        assertEquals("新文档", loaded.title)
        assertEquals("新正文", loaded.text)
        assertFalse(loaded.modified)
        assertEquals(0, loaded.undoDepth)
        assertEquals(0, loaded.redoDepth)
        assertEquals("新正文".length, loaded.selectionStart)
        assertEquals("新正文".length, loaded.selectionEnd)
        assertEquals(current.generation + 1, loaded.generation)
    }

    // ---------- N135 / Prompt 15 ----------

    @Test
    fun n135_savedStateStoresOnlyPathsAndMetadataNeverLargeBodyOrTemplateBytes() {
        val dir = tempDir("studio-saved-state")
        try {
            val sentinel = "DRAFT_BODY_SENTINEL_9F3A"
            val bigDraft = sentinel + "正文内容🙂".repeat(15_000)
            val draftFile = File(dir, "draft.txt")
            writeStudioDraftFile(draftFile, bigDraft)
            assertEquals(bigDraft, readStudioDraftFile(draftFile.absolutePath))
            writeStudioDraftFile(draftFile, bigDraft)
            assertEquals(bigDraft, readStudioDraftFile(draftFile.absolutePath))

            val tplFile = File(dir, "template.docx")
            writeStudioBytesFile(tplFile, ByteArray(60_000) { 0x41 })

            val state = StudioSavedState(
                isPdfMode = true,
                previewMode = false,
                title = "合并后的文档",
                sourceLabel = "手机文件：a.pdf",
                textDraftPath = draftFile.absolutePath,
                templateDocxPath = tplFile.absolutePath,
                pdfPages = listOf(StudioPdfPageKey("src-a", 2), StudioPdfPageKey("src-b", 0)),
                pdfInitialPages = listOf(StudioPdfPageKey("src-a", 0), StudioPdfPageKey("src-a", 1), StudioPdfPageKey("src-a", 2)),
                pdfSources = listOf(
                    StudioPdfSourceState("src-a", "/cache/pdf-sources/a.pdf", "a.pdf"),
                    StudioPdfSourceState("src-b", "/cache/pdf-sources/b.pdf", "b.pdf"),
                ),
                selectionStart = 4,
                selectionEnd = 12,
                modified = true,
                loadedInitialPath = null,
            )
            val encoded = StudioSavedStateCodec.encode(state)
            assertTrue("saved state JSON must stay small metadata only, was ${encoded.length} chars", encoded.length < 16_384)
            assertFalse("draft body must never be embedded into saved state JSON", encoded.contains(sentinel))
            assertFalse("template bytes must never be base64-embedded into saved state JSON", encoded.contains("AAAAAAAAAAAAAAAA"))
            assertEquals(state, StudioSavedStateCodec.decode(encoded))
            assertNull(StudioSavedStateCodec.decode("not valid json {"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun n135_pdfSourceRestoreChecksExistenceAndInitialWorkspaceSkipRespectsSnapshot() {
        val dir = tempDir("studio-pdf-restore")
        try {
            val f1 = File(dir, "p1.pdf").apply { writeText("pdf1") }
            val f2 = File(dir, "p2.pdf").apply { writeText("pdf2") }
            val sources = listOf(
                StudioPdfSourceState("k1", f1.absolutePath, "p1.pdf"),
                StudioPdfSourceState("k2", f2.absolutePath, "p2.pdf"),
            )
            assertTrue(canRestorePdfSources(sources) { File(it).exists() })
            assertFalse(
                canRestorePdfSources(listOf(sources[0], StudioPdfSourceState("k3", File(dir, "missing.pdf").absolutePath, "m.pdf"))) { File(it).exists() },
            )
            assertFalse("empty source list cannot restore PDF mode", canRestorePdfSources(emptyList()) { true })

            // Process death with legacy rememberSaveable loadedInitialPath surviving but PDF pages lost:
            assertFalse(
                "must not skip initial workspace load when studio snapshot was not restored",
                shouldSkipInitialWorkspaceLoad("/ws/a.pdf", "/ws/a.pdf", hasRestoredSnapshot = false),
            )
            assertTrue(
                "when full snapshot was restored, skip reloading initial workspace over restored state",
                shouldSkipInitialWorkspaceLoad("/ws/a.pdf", "/ws/a.pdf", hasRestoredSnapshot = true),
            )
            assertFalse(shouldSkipInitialWorkspaceLoad(null, "/ws/a.pdf", hasRestoredSnapshot = false))
            assertTrue(shouldSkipInitialWorkspaceLoad(null, null, hasRestoredSnapshot = false))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- N141 ----------

    @Test
    fun n141_importClassificationUsesMagicBytesAndStrictUtf8InsteadOfExtensionOnly() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64)
        assertEquals(StudioFileKind.IMAGE, classifyStudioImport(png, "photo.png").kind)

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(32)
        assertEquals(StudioFileKind.IMAGE, classifyStudioImport(jpeg, "no-extension").kind)

        val xlsx = zipBytes(mapOf("xl/workbook.xml" to "<workbook/>".toByteArray(Charsets.UTF_8)))
        assertEquals(StudioFileKind.XLSX, classifyStudioImport(xlsx, "sheet.xlsx").kind)

        val docx = zipBytes(mapOf("word/document.xml" to "<document/>".toByteArray(Charsets.UTF_8)))
        assertEquals(StudioFileKind.DOCX, classifyStudioImport(docx, "renamed.bin").kind)

        val pdfBytes = "%PDF-1.7\n%âãÏÓ\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals(StudioFileKind.PDF, classifyStudioImport(pdfBytes, "no-extension-pdf").kind)

        val fakePdf = classifyStudioImport("plain text pretending to be pdf".toByteArray(), "fake.pdf")
        assertEquals(StudioFileKind.UNSUPPORTED_BINARY, fakePdf.kind)

        val fakeDocx = classifyStudioImport("plain text pretending to be docx".toByteArray(), "fake.docx")
        assertEquals(StudioFileKind.UNSUPPORTED_BINARY, fakeDocx.kind)

        val randomBinary = byteArrayOf(0x00, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0x01, 0x02, 0x00, 0xC3.toByte())
        val binResult = classifyStudioImport(randomBinary, "notes.txt")
        assertEquals(StudioFileKind.UNSUPPORTED_BINARY, binResult.kind)
        assertNull("rejected binary must not expose mojibake text", binResult.text)

        val plainText = "你好，工作室\n第二行 $ 100".toByteArray(Charsets.UTF_8)
        val textResult = classifyStudioImport(plainText, "notes.txt")
        assertEquals(StudioFileKind.TEXT, textResult.kind)
        assertEquals("你好，工作室\n第二行 $ 100", textResult.text)

        val bomText = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "BOM 文本".toByteArray(Charsets.UTF_8)
        val bomResult = classifyStudioImport(bomText, "bom.txt")
        assertEquals(StudioFileKind.TEXT, bomResult.kind)
        assertEquals("BOM 文本", bomResult.text)
    }

    // ---------- N143 ----------

    @Test
    fun n143_resetPdfPageOrderPreservesDirtyInsteadOfFalseSavedState() {
        val current = listOf("page-2", "page-1", "page-3")
        val initial = listOf("page-1", "page-2", "page-3")
        val (resetPages, dirtyAfterReset) = resetPdfPagesState(current, initial, modifiedBefore = true)
        assertEquals(initial, resetPages)
        assertTrue("resetting pages while document already dirty (or title edited) must not clear dirty", dirtyAfterReset)

        val (unchangedPages, unchangedDirty) = resetPdfPagesState(initial, initial, modifiedBefore = false)
        assertEquals(initial, unchangedPages)
        assertFalse(unchangedDirty)
    }

    // ---------- N144 ----------

    @Test
    fun n144_shareExportsUseUniqueTargetsAndCleanupRemovesExpiredDirsRecursively() {
        val root = tempDir("studio-share-cleanup")
        try {
            val now = System.currentTimeMillis()
            val dayMs = 86_400_000L
            val targetA = uniqueShareTarget(root, "季度报告", "pdf", uniqueId = "share-uuid-1")
            val targetB = uniqueShareTarget(root, "季度报告", "pdf", uniqueId = "share-uuid-2")
            assertTrue("two shares of same title must not overwrite the same FileProvider path", targetA.absolutePath != targetB.absolutePath)
            assertEquals("季度报告.pdf", targetA.name)
            assertEquals(root.canonicalFile, targetA.parentFile!!.parentFile.canonicalFile)

            val expiredDir = File(root, "expired-share-dir").apply { mkdirs() }
            val expiredInner = File(expiredDir, "报告.pdf").apply { writeText("old pdf") }
            expiredInner.setLastModified(now - 2 * dayMs)
            expiredDir.setLastModified(now - 2 * dayMs)

            val expiredLegacyFile = File(root, "old-flat.pdf").apply { writeText("old flat") }
            expiredLegacyFile.setLastModified(now - 2 * dayMs)

            val freshDir = File(root, "fresh-share-dir").apply { mkdirs() }
            val freshInner = File(freshDir, "keep.pdf").apply { writeText("fresh pdf") }
            freshInner.setLastModified(now)
            freshDir.setLastModified(now)

            val removed = cleanupExpiredShareExports(root, now, dayMs)
            assertFalse("expired non-empty share directory must be deleted recursively", expiredDir.exists())
            assertFalse("expired legacy flat export must be deleted", expiredLegacyFile.exists())
            assertTrue("non-expired share directory must remain", freshDir.isDirectory)
            assertTrue("non-expired inner file must remain", freshInner.isFile)
            assertEquals(2, removed)
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------- N147 ----------

    @Test
    fun n147_importStreamOverLimitOrMidReadFailureDeletesPartialTargetFile() {
        val dir = tempDir("studio-import-clean")
        try {
            val overLimitTarget = File(dir, "over-limit.bin")
            val overLimit = runCatching {
                copyImportStreamToCache(ByteArrayInputStream(ByteArray(200_000) { 0x42 }), overLimitTarget, maxBytes = 65_536L)
            }
            assertTrue(overLimit.isFailure)
            assertTrue(overLimit.exceptionOrNull() is IllegalArgumentException)
            assertFalse("partial file must be deleted when import exceeds size limit", overLimitTarget.exists())

            val midFailTarget = File(dir, "mid-fail.bin")
            val brokenInput = object : InputStream() {
                private var remaining = 48 * 1024
                override fun read(): Int {
                    val b = ByteArray(1)
                    val n = read(b, 0, 1)
                    return if (n < 0) -1 else b[0].toInt() and 0xFF
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0) throw IOException("simulated stream failure")
                    val n = minOf(len, remaining, 8192)
                    b.fill(0x5A.toByte(), off, off + n)
                    remaining -= n
                    return n
                }
            }
            val failed = runCatching { copyImportStreamToCache(brokenInput, midFailTarget, maxBytes = 10L * 1024 * 1024) }
            assertTrue(failed.isFailure)
            assertTrue(failed.exceptionOrNull() is IOException)
            assertFalse("partial file must be deleted on mid-stream failure", midFailTarget.exists())

            val okTarget = File(dir, "ok.bin")
            val okBytes = ByteArray(10_000) { (it % 251).toByte() }
            val copied = copyImportStreamToCache(ByteArrayInputStream(okBytes), okTarget, maxBytes = 20_000L)
            assertEquals(10_000L, copied)
            assertTrue(okTarget.isFile)
            assertTrue(okBytes.contentEquals(okTarget.readBytes()))
            assertNotNull(okTarget.parentFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}

package com.example.dalyoko.ui.studio

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Pure JVM logic for DocumentStudioScreen. Must NOT reference Android classes or PdfPageTool (LruCache).

fun normalizeStudioSelection(textLength: Int, start: Int, end: Int): Pair<Int, Int> {
    val lo = minOf(start, end).coerceIn(0, textLength)
    val hi = maxOf(start, end).coerceIn(0, textLength)
    return lo to hi
}

enum class StudioIoKind { SAVE_WORKSPACE, EXPORT_DOCUMENT, SHARE_DOCUMENT, APPEND_TEXT_PAGE, PDF_PAGE_EDIT, OTHER }

data class StudioDirtyState(
    val modified: Boolean = false,
    val revision: Long = 0L,
    val generation: Long = 0L,
)

fun reduceStudioTextChange(state: StudioDirtyState, oldText: String, newText: String): StudioDirtyState {
    return if (oldText != newText) state.copy(modified = true, revision = state.revision + 1) else state
}

fun markStudioEdited(state: StudioDirtyState): StudioDirtyState {
    return state.copy(modified = true, revision = state.revision + 1)
}

fun completeStudioIo(
    state: StudioDirtyState,
    kind: StudioIoKind,
    opRevision: Long,
    opGeneration: Long,
    success: Boolean,
): StudioDirtyState {
    val persistsClean = kind == StudioIoKind.SAVE_WORKSPACE || kind == StudioIoKind.EXPORT_DOCUMENT
    return if (success && persistsClean && state.revision == opRevision && state.generation == opGeneration) {
        state.copy(modified = false)
    } else {
        state
    }
}

fun resetStudioDirtyForLoadedDoc(state: StudioDirtyState): StudioDirtyState {
    return StudioDirtyState(modified = false, revision = state.revision + 1, generation = state.generation + 1)
}

fun onOpenButtonClicked(modified: Boolean): String? = if (modified) "open" else null

fun modifiedAfterDiscardConfirm(action: String, modifiedBefore: Boolean): Boolean = when (action) {
    "open" -> modifiedBefore
    "new", "back" -> false
    else -> modifiedBefore
}

data class StudioOpenState(
    val title: String,
    val text: String,
    val sourceLabel: String,
    val isPdfMode: Boolean,
    val selectionStart: Int,
    val selectionEnd: Int,
    val modified: Boolean,
    val undoDepth: Int,
    val redoDepth: Int,
    val generation: Long,
)

sealed interface StudioOpenOutcome {
    data object Cancelled : StudioOpenOutcome
    data class Failed(val message: String) : StudioOpenOutcome
    data class Loaded(val title: String, val text: String, val sourceLabel: String, val isPdfMode: Boolean) : StudioOpenOutcome
}

fun reduceOpenDocumentResult(current: StudioOpenState, outcome: StudioOpenOutcome): StudioOpenState {
    return when (outcome) {
        StudioOpenOutcome.Cancelled -> current
        is StudioOpenOutcome.Failed -> current
        is StudioOpenOutcome.Loaded -> StudioOpenState(
            title = outcome.title,
            text = outcome.text,
            sourceLabel = outcome.sourceLabel,
            isPdfMode = outcome.isPdfMode,
            selectionStart = outcome.text.length,
            selectionEnd = outcome.text.length,
            modified = false,
            undoDepth = 0,
            redoDepth = 0,
            generation = current.generation + 1,
        )
    }
}

@Serializable
data class StudioPdfPageKey(
    val sourceKey: String,
    val pageIndex: Int,
)

@Serializable
data class StudioPdfSourceState(
    val sourceKey: String,
    val absolutePath: String,
    val displayName: String,
)

@Serializable
data class StudioSavedState(
    val isPdfMode: Boolean = false,
    val previewMode: Boolean = false,
    val title: String = "未命名文档",
    val sourceLabel: String = "新建文档",
    val textDraftPath: String? = null,
    val templateDocxPath: String? = null,
    val pdfPages: List<StudioPdfPageKey> = emptyList(),
    val pdfInitialPages: List<StudioPdfPageKey> = emptyList(),
    val pdfSources: List<StudioPdfSourceState> = emptyList(),
    val selectionStart: Int = 0,
    val selectionEnd: Int = 0,
    val modified: Boolean = false,
    val loadedInitialPath: String? = null,
    val nonPageDirty: Boolean = false,
)

object StudioSavedStateCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(state: StudioSavedState): String = json.encodeToString(state)

    fun decode(raw: String?): StudioSavedState? {
        if (raw.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<StudioSavedState>(raw) }.getOrNull()
    }
}

fun writeStudioDraftFile(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
    try {
        tmp.writeText(text, StandardCharsets.UTF_8)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

fun readStudioDraftFile(path: String?): String? {
    if (path.isNullOrBlank()) return null
    val f = File(path)
    if (!f.isFile) return null
    return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
}

fun writeStudioBytesFile(file: File, bytes: ByteArray) {
    file.parentFile?.mkdirs()
    file.writeBytes(bytes)
}

fun canRestorePdfSources(sources: List<StudioPdfSourceState>, fileExists: (String) -> Boolean): Boolean {
    return sources.isNotEmpty() && sources.all { fileExists(it.absolutePath) }
}

fun shouldSkipInitialWorkspaceLoad(
    loadedInitialPath: String?,
    initialWorkspacePath: String?,
    hasRestoredSnapshot: Boolean,
): Boolean {
    if (initialWorkspacePath.isNullOrBlank()) return true
    return hasRestoredSnapshot && loadedInitialPath == initialWorkspacePath
}

enum class StudioFileKind { PDF, DOCX, XLSX, TEXT, IMAGE, UNSUPPORTED_BINARY }

data class StudioFileClassification(
    val kind: StudioFileKind,
    val text: String? = null,
    val message: String = "",
)

private fun startsWith(bytes: ByteArray, vararg magic: Int): Boolean {
    if (bytes.size < magic.size) return false
    for (i in magic.indices) {
        if ((bytes[i].toInt() and 0xFF) != magic[i]) return false
    }
    return true
}

private fun isZipMagic(bytes: ByteArray): Boolean {
    if (!startsWith(bytes, 0x50, 0x4B)) return false
    val third = bytes[2].toInt() and 0xFF
    return third == 0x03 || third == 0x05 || third == 0x07
}

private fun decodeStrict(bytes: ByteArray, offset: Int, charset: Charset): String? {
    return try {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
    } catch (_: CharacterCodingException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun isPlainTextContent(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\u0000') return false
        if (c.code < 32 && c != '\t' && c != '\n' && c != '\r') return false
        if (Character.isHighSurrogate(c)) {
            if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
            i++
        } else if (Character.isLowSurrogate(c)) {
            return false
        }
        i++
    }
    return true
}

fun classifyStudioImport(bytes: ByteArray, fileName: String): StudioFileClassification {
    val lower = fileName.lowercase()
    if (startsWith(bytes, 0x25, 0x50, 0x44, 0x46, 0x2D)) {
        return StudioFileClassification(StudioFileKind.PDF)
    }
    if (isZipMagic(bytes)) {
        var hasDocxEntry = false
        var hasXlsxEntry = false
        runCatching {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                var count = 0
                var entry = zis.nextEntry
                while (entry != null && count < 2_000) {
                    val name = entry.name
                    if (name == "word/document.xml") hasDocxEntry = true
                    if (name == "xl/workbook.xml") hasXlsxEntry = true
                    count++
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        return when {
            hasDocxEntry -> StudioFileClassification(StudioFileKind.DOCX)
            hasXlsxEntry || lower.endsWith(".xlsx") -> StudioFileClassification(
                StudioFileKind.XLSX,
                message = "暂不支持在文档工坊中直接编辑 Excel（.xlsx）表格正文，请另存为 CSV/文本或 Word 后导入",
            )
            else -> StudioFileClassification(
                StudioFileKind.UNSUPPORTED_BINARY,
                message = "不支持的压缩包格式（非 Word .docx 或 Excel .xlsx 文档）",
            )
        }
    }

    val isPng = startsWith(bytes, 0x89, 0x50, 0x4E, 0x47)
    val isJpeg = startsWith(bytes, 0xFF, 0xD8, 0xFF)
    val isGif = startsWith(bytes, 0x47, 0x49, 0x46, 0x38)
    val isWebp = bytes.size >= 12 && startsWith(bytes, 0x52, 0x49, 0x46, 0x46) &&
        bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() && bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
    val isBmp = bytes.size >= 26 && startsWith(bytes, 0x42, 0x4D)
    val decoded: String? = when {
        startsWith(bytes, 0xEF, 0xBB, 0xBF) -> decodeStrict(bytes, 3, Charsets.UTF_8)
        startsWith(bytes, 0xFF, 0xFE) -> decodeStrict(bytes, 2, Charset.forName("UTF-16LE"))
        startsWith(bytes, 0xFE, 0xFF) -> decodeStrict(bytes, 2, Charset.forName("UTF-16BE"))
        else -> decodeStrict(bytes, 0, Charsets.UTF_8)
    }
    val isPlainText = decoded != null && isPlainTextContent(decoded)
    if ((isPng || isJpeg || isGif || isWebp || isBmp) && !isPlainText) {
        return StudioFileClassification(StudioFileKind.IMAGE, message = "图片文件不能在 Markdown 文档编辑器中直接作为文本文档打开")
    }

    if (lower.endsWith(".pdf") || lower.endsWith(".docx") || lower.endsWith(".xlsx")) {
        return StudioFileClassification(
            StudioFileKind.UNSUPPORTED_BINARY,
            message = "文件内容与扩展名不符（不是有效的 PDF / Word / Excel 文件），已拒绝按纯文本打开",
        )
    }

    if (decoded != null && isPlainText) {
        return StudioFileClassification(StudioFileKind.TEXT, text = decoded)
    }
    return StudioFileClassification(
        StudioFileKind.UNSUPPORTED_BINARY,
        text = null,
        message = "不支持的二进制或编码损坏文件（支持 PDF、Word .docx 或 UTF-8/UTF-16 纯文本）",
    )
}

fun <T> resetPdfPagesState(currentPages: List<T>, initialPages: List<T>, modifiedBefore: Boolean): Pair<List<T>, Boolean> {
    return initialPages to modifiedBefore
}

fun uniqueShareTarget(rootDir: File, baseName: String, ext: String, uniqueId: String = UUID.randomUUID().toString()): File {
    return File(File(rootDir, uniqueId), "$baseName.$ext")
}

fun cleanupExpiredShareExports(rootDir: File, nowMillis: Long, maxAgeMs: Long = 86_400_000L): Int {
    var removed = 0
    rootDir.listFiles()?.forEach { old ->
        if (nowMillis - old.lastModified() > maxAgeMs) {
            if (old.isDirectory) old.deleteRecursively() else old.delete()
            if (!old.exists()) removed++
        }
    }
    return removed
}

fun copyImportStreamToCache(input: InputStream, target: File, maxBytes: Long): Long {
    try {
        target.parentFile?.mkdirs()
        target.outputStream().use { out ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                require(total <= maxBytes) { "文件超过 ${maxBytes / 1024 / 1024} MB 导入上限" }
                out.write(buf, 0, n)
            }
            return total
        }
    } catch (t: Throwable) {
        runCatching { target.delete() }
        throw t
    }
}

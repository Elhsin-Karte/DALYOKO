package com.example.dalyoko.ui.studio

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.document.DocxCodec
import com.example.dalyoko.data.document.PdfExporter
import com.example.dalyoko.data.document.PdfPageTool
import com.example.dalyoko.data.document.TextEdit
import com.example.dalyoko.data.document.findNextOccurrence
import com.example.dalyoko.data.document.insertMarkdownBlock
import com.example.dalyoko.data.document.markdownStats
import com.example.dalyoko.data.document.replaceAllOccurrences
import com.example.dalyoko.data.document.toggleLinePrefix
import com.example.dalyoko.data.document.wrapSelection
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.ui.markdown.MarkdownText
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material3.AlertDialog

val LocalOpenInStudio = staticCompositionLocalOf<((String) -> Unit)?> { null }

private const val MAX_IMPORT_BYTES = 24L * 1024 * 1024

private val TextFieldValue.selectionStart: Int
    get() = normalizeStudioSelection(text.length, selection.start, selection.end).first
private val TextFieldValue.selectionEnd: Int
    get() = normalizeStudioSelection(text.length, selection.start, selection.end).second

private fun toast(context: Context, msg: String) {
    val appCtx = context.applicationContext
    android.os.Handler(android.os.Looper.getMainLooper()).post {
        Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
    }
}

private fun queryDisplayName(context: Context, uri: Uri, fallback: String): String {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && c.getColumnIndex(OpenableColumns.DISPLAY_NAME) >= 0) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
}

private fun readUriToCache(context: Context, uri: Uri, prefix: String): Pair<String, File> {
    val name = queryDisplayName(context, uri, "文档.bin")
    val dir = File(context.cacheDir, "doc-imports").apply { mkdirs() }
    val safeName = name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").take(80).ifBlank { "doc.bin" }
    val file = File(dir, "${prefix}-${UUID.randomUUID()}-$safeName")
    try {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("无法读取所选文件")
        input.use { copyImportStreamToCache(it, file, MAX_IMPORT_BYTES) }
    } catch (t: Throwable) {
        runCatching { file.delete() }
        throw t
    }
    return name to file
}

private fun stripExtension(name: String): String = name.substringBeforeLast('.', name).ifBlank { "文档" }

private class ParsedStudioImport(
    val title: String,
    val text: String,
    val sourceLabel: String,
    val isPdfMode: Boolean,
    val docxBytes: ByteArray?,
    val pdfFile: File?,
    val pdfRefs: List<PdfPageTool.PdfPageRef>,
    val pdfDisplayName: String?,
)

private suspend fun parseStudioImportBytes(
    context: Context,
    bytes: ByteArray,
    fileName: String,
    label: String,
): ParsedStudioImport {
    val cls = withContext(Dispatchers.IO) { classifyStudioImport(bytes, fileName) }
    return when (cls.kind) {
        StudioFileKind.PDF -> {
            val pair = withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "pdf-sources").apply { mkdirs() }
                val f = File(dir, "src-${UUID.randomUUID()}.pdf")
                try {
                    writeStudioBytesFile(f, bytes)
                    val meta = PdfPageTool.inspectPdf(f, f.absolutePath)
                    f to meta
                } catch (t: Throwable) {
                    runCatching { f.delete() }
                    throw t
                }
            }
            val f = pair.first
            val refs = (0 until pair.second.pageCount).map { PdfPageTool.PdfPageRef(f.absolutePath, it) }
            ParsedStudioImport(
                title = stripExtension(fileName),
                text = "",
                sourceLabel = label,
                isPdfMode = true,
                docxBytes = null,
                pdfFile = f,
                pdfRefs = refs,
                pdfDisplayName = fileName,
            )
        }
        StudioFileKind.DOCX -> {
            val md = withContext(Dispatchers.IO) { DocxCodec.readToMarkdown(ByteArrayInputStream(bytes)) }
            ParsedStudioImport(stripExtension(fileName), md, label, false, bytes, null, emptyList(), null)
        }
        StudioFileKind.TEXT -> {
            ParsedStudioImport(stripExtension(fileName), cls.text.orEmpty(), label, false, null, null, emptyList(), null)
        }
        else -> throw IllegalArgumentException(cls.message.ifBlank { "不支持的文件格式" })
    }
}

private class StudioSnapshotBridge {
    var buildState: (() -> StudioSavedState)? = null
    var flushDraftAndTemplate: (() -> Unit)? = null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentStudioScreen(
    container: AppContainer,
    initialWorkspacePath: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val studioVm: DocumentStudioViewModel = viewModel()

    val sessionDir = remember(studioVm.sessionId) {
        File(context.cacheDir, "doc-studio-session/${studioVm.sessionId}").apply { mkdirs() }
    }
    val draftFile = remember(sessionDir) { File(sessionDir, "draft.txt") }
    val templateFile = remember(sessionDir) { File(sessionDir, "template.docx") }

    val bridge = remember { StudioSnapshotBridge() }
    val snapshotSaver = remember(bridge) {
        Saver<String, String>(
            save = { _ ->
                val builder = bridge.buildState
                if (builder == null) {
                    "{}"
                } else {
                    val st = builder()
                    bridge.flushDraftAndTemplate?.invoke()
                    StudioSavedStateCodec.encode(st)
                }
            },
            restore = { raw -> raw },
        )
    }
    val encodedStateHolder = rememberSaveable(stateSaver = snapshotSaver) {
        mutableStateOf(studioVm.lastEncodedState ?: "")
    }
    val restored = remember { StudioSavedStateCodec.decode(encodedStateHolder.value) }
    val initialDraftText = remember { restored?.let { readStudioDraftFile(it.textDraftPath) } }
    val initialText = initialDraftText.orEmpty()
    val initialSelection = normalizeStudioSelection(
        initialText.length,
        restored?.selectionStart ?: initialText.length,
        restored?.selectionEnd ?: initialText.length,
    )

    var isPdfMode by remember { mutableStateOf(false) }
    var previewMode by remember { mutableStateOf(restored?.previewMode ?: false) }
    var title by remember { mutableStateOf(restored?.title ?: "未命名文档") }
    var sourceLabel by remember { mutableStateOf(restored?.sourceLabel ?: "新建文档") }
    var content by remember { mutableStateOf(TextFieldValue(initialText, TextRange(initialSelection.first, initialSelection.second))) }
    var templateDocx by remember { mutableStateOf<ByteArray?>(studioVm.templateDocxCache) }
    var busy by remember { mutableStateOf(false) }
    var dirtyState by remember { mutableStateOf(StudioDirtyState(modified = restored?.modified ?: false)) }
    var nonPageDirty by remember { mutableStateOf(restored?.nonPageDirty ?: false) }
    var loadedInitialPath by remember { mutableStateOf(restored?.loadedInitialPath) }
    var hasRestoredSnapshot by remember {
        mutableStateOf(restored != null && !restored.isPdfMode && initialDraftText != null)
    }
    var initialRestoreDone by remember { mutableStateOf(restored?.isPdfMode != true) }

    val undoStack = remember { ArrayDeque<TextFieldValue>() }
    val redoStack = remember { ArrayDeque<TextFieldValue>() }

    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var replaceText by remember { mutableStateOf("") }
    var showSaveWorkspaceDialog by remember { mutableStateOf(false) }
    var saveWorkspaceName by remember { mutableStateOf("") }
    var showShareDialog by remember { mutableStateOf(false) }
    var showAppendTextDialog by remember { mutableStateOf(false) }
    var appendText by remember { mutableStateOf("") }
    var pendingDiscardAction by remember { mutableStateOf<String?>(null) }

    var pdfPages by remember { mutableStateOf<List<PdfPageTool.PdfPageRef>>(emptyList()) }
    var pdfInitialPages by remember { mutableStateOf<List<PdfPageTool.PdfPageRef>>(emptyList()) }
    var pdfSources by remember { mutableStateOf<Map<String, File>>(emptyMap()) }
    var pdfSourceNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    fun pushUndo(prev: TextFieldValue) {
        if (undoStack.isEmpty() || undoStack.last().text != prev.text) {
            undoStack.addLast(prev)
            if (undoStack.size > 60) undoStack.removeFirst()
        }
        redoStack.clear()
    }

    fun setTemplateDocx(bytes: ByteArray?) {
        templateDocx = bytes
        studioVm.templateDocxCache = bytes
    }

    fun applyTextEdit(edit: TextEdit) {
        pushUndo(content)
        val sel = normalizeStudioSelection(edit.text.length, edit.selectionStart, edit.selectionEnd)
        content = TextFieldValue(edit.text, TextRange(sel.first, sel.second))
        dirtyState = markStudioEdited(dirtyState)
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(content)
        content = prev
        dirtyState = markStudioEdited(dirtyState)
    }

    fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(content)
        content = next
        dirtyState = markStudioEdited(dirtyState)
    }

    fun loadMarkdownText(text: String, docTitle: String, label: String, docxBytes: ByteArray?) {
        isPdfMode = false
        previewMode = false
        title = docTitle
        sourceLabel = label
        content = TextFieldValue(text, TextRange(text.length))
        setTemplateDocx(docxBytes)
        dirtyState = resetStudioDirtyForLoadedDoc(dirtyState)
        nonPageDirty = false
        undoStack.clear()
        redoStack.clear()
    }

    fun applyParsedImport(p: ParsedStudioImport) {
        val current = StudioOpenState(
            title = title,
            text = content.text,
            sourceLabel = sourceLabel,
            isPdfMode = isPdfMode,
            selectionStart = content.selectionStart,
            selectionEnd = content.selectionEnd,
            modified = dirtyState.modified,
            undoDepth = undoStack.size,
            redoDepth = redoStack.size,
            generation = dirtyState.generation,
        )
        val next = reduceOpenDocumentResult(
            current,
            StudioOpenOutcome.Loaded(p.title, p.text, p.sourceLabel, p.isPdfMode),
        )
        if (next.isPdfMode && p.pdfFile != null) {
            isPdfMode = true
            pdfPages = p.pdfRefs
            pdfInitialPages = p.pdfRefs
            pdfSources = mapOf(p.pdfFile.absolutePath to p.pdfFile)
            pdfSourceNames = mapOf(p.pdfFile.absolutePath to (p.pdfDisplayName ?: p.pdfFile.name))
            title = next.title
            sourceLabel = next.sourceLabel
            setTemplateDocx(null)
        } else {
            isPdfMode = false
            previewMode = false
            title = next.title
            sourceLabel = next.sourceLabel
            val sel = normalizeStudioSelection(next.text.length, next.selectionStart, next.selectionEnd)
            content = TextFieldValue(next.text, TextRange(sel.first, sel.second))
            setTemplateDocx(p.docxBytes)
        }
        dirtyState = StudioDirtyState(
            modified = next.modified,
            revision = dirtyState.revision + 1,
            generation = next.generation,
        )
        nonPageDirty = false
        undoStack.clear()
        redoStack.clear()
    }

    fun runIo(kind: StudioIoKind = StudioIoKind.OTHER, block: suspend () -> Unit) {
        if (busy) return
        val opRev = dirtyState.revision
        val opGen = dirtyState.generation
        scope.launch {
            busy = true
            try {
                block()
                dirtyState = completeStudioIo(dirtyState, kind, opRev, opGen, true)
                if (kind == StudioIoKind.EXPORT_DOCUMENT && isPdfMode &&
                    dirtyState.generation == opGen && dirtyState.revision == opRev
                ) {
                    pdfInitialPages = pdfPages
                    nonPageDirty = false
                }
            } catch (c: CancellationException) {
                dirtyState = completeStudioIo(dirtyState, kind, opRev, opGen, false)
                throw c
            } catch (e: Exception) {
                dirtyState = completeStudioIo(dirtyState, kind, opRev, opGen, false)
                toast(context, e.message ?: "操作失败")
            } finally {
                busy = false
            }
        }
    }

    suspend fun exportMarkdownPdfToUri(uri: Uri) {
        val md = content.text
        val docTitle = title.ifBlank { "文档" }
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                PdfExporter.exportMarkdownToPdf(md, docTitle, out)
            } ?: throw IllegalStateException("无法写入所选位置")
        }
        toast(context, "PDF 导出成功")
    }

    suspend fun exportDocxToUri(uri: Uri) {
        val md = content.text
        val tpl = templateDocx
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                DocxCodec.markdownToDocx(md, out, tpl?.let { ByteArrayInputStream(it) })
            } ?: throw IllegalStateException("无法写入所选位置")
        }
        toast(context, "Word（.docx）导出成功")
    }

    suspend fun exportMarkdownToUri(uri: Uri) {
        val md = content.text
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(md.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException("无法写入所选位置")
        }
        toast(context, "Markdown 文件导出成功")
    }

    fun shareDocument(format: String) {
        val md = content.text
        val docTitle = title
        val tpl = templateDocx
        runIo(StudioIoKind.SHARE_DOCUMENT) {
            val dir = File(context.cacheDir, "doc-exports")
            cleanupExpiredShareExports(dir, System.currentTimeMillis())
            val baseName = docTitle.ifBlank { "文档" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val ext = when (format) { "pdf" -> "pdf"; "docx" -> "docx"; else -> "md" }
            val file = uniqueShareTarget(dir, baseName, ext)
            file.parentFile?.mkdirs()
            try {
                withContext(Dispatchers.IO) {
                    file.outputStream().use { out ->
                        when (format) {
                            "pdf" -> PdfExporter.exportMarkdownToPdf(md, docTitle, out)
                            "docx" -> DocxCodec.markdownToDocx(md, out, tpl?.let { ByteArrayInputStream(it) })
                            else -> out.write(md.toByteArray(Charsets.UTF_8))
                        }
                    }
                }
            } catch (c: CancellationException) {
                runCatching { file.parentFile?.deleteRecursively() }
                throw c
            } catch (e: Exception) {
                runCatching { file.parentFile?.deleteRecursively() }
                throw e
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val mime = when (format) { "pdf" -> "application/pdf"; "docx" -> DocxCodec.DOCX_MIME; else -> "text/plain" }
            val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mime
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT, file.name)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(android.content.Intent.createChooser(share, "分享 ${file.name}").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun buildCurrentSavedState(): StudioSavedState {
        val sel = normalizeStudioSelection(content.text.length, content.selection.start, content.selection.end)
        return StudioSavedState(
            isPdfMode = isPdfMode,
            previewMode = previewMode,
            title = title,
            sourceLabel = sourceLabel,
            textDraftPath = draftFile.absolutePath,
            templateDocxPath = if (templateDocx != null) templateFile.absolutePath else null,
            pdfPages = pdfPages.map { StudioPdfPageKey(it.sourceKey, it.pageIndex) },
            pdfInitialPages = pdfInitialPages.map { StudioPdfPageKey(it.sourceKey, it.pageIndex) },
            pdfSources = pdfSources.entries.map { (key, f) ->
                StudioPdfSourceState(key, f.absolutePath, pdfSourceNames[key] ?: f.name)
            },
            selectionStart = sel.first,
            selectionEnd = sel.second,
            modified = dirtyState.modified,
            loadedInitialPath = loadedInitialPath,
            nonPageDirty = nonPageDirty,
        )
    }

    bridge.buildState = { buildCurrentSavedState() }
    bridge.flushDraftAndTemplate = {
        val tpl = templateDocx
        try {
            writeStudioDraftFile(draftFile, content.text)
            if (tpl != null) writeStudioBytesFile(templateFile, tpl) else templateFile.delete()
        } catch (_: Exception) {
            // Never block state saving on temporary cache IO failures.
        }
    }

    LaunchedEffect(Unit) {
        try {
            val r = restored
            if (r != null && r.isPdfMode) {
                val restoredPdf = withContext(Dispatchers.IO) {
                    runCatching {
                        val sourceList = r.pdfSources
                        if (!canRestorePdfSources(sourceList) { File(it).exists() }) {
                            null
                        } else {
                            val metas = sourceList.associate { s -> s.sourceKey to PdfPageTool.inspectPdf(File(s.absolutePath), s.sourceKey).pageCount }
                            val pagesOk = r.pdfPages.all { k -> metas[k.sourceKey]?.let { k.pageIndex in 0 until it } == true }
                            val initialOk = r.pdfInitialPages.all { k -> metas[k.sourceKey]?.let { k.pageIndex in 0 until it } == true }
                            if (!pagesOk || !initialOk) null else sourceList
                        }
                    }.getOrNull()
                }
                if (restoredPdf != null) {
                    val files = restoredPdf.associate { s -> s.sourceKey to File(s.absolutePath) }
                    pdfSources = files
                    pdfSourceNames = restoredPdf.associate { s -> s.sourceKey to s.displayName }
                    pdfPages = r.pdfPages.map { PdfPageTool.PdfPageRef(it.sourceKey, it.pageIndex) }
                    pdfInitialPages = r.pdfInitialPages.map { PdfPageTool.PdfPageRef(it.sourceKey, it.pageIndex) }
                    isPdfMode = true
                    hasRestoredSnapshot = true
                } else {
                    isPdfMode = false
                    hasRestoredSnapshot = initialDraftText != null
                    toast(context, "原 PDF 源文件已不可用，已恢复文本草稿")
                }
            }
            if (templateDocx == null) {
                val tplPath = restored?.templateDocxPath
                val tplFromDisk = withContext(Dispatchers.IO) {
                    tplPath?.let { p -> runCatching { File(p).takeIf { it.isFile }?.readBytes() }.getOrNull() }
                }
                if (tplFromDisk != null) setTemplateDocx(tplFromDisk)
            }
        } finally {
            initialRestoreDone = true
        }
    }

    LaunchedEffect(
        content.text,
        content.selection,
        title,
        sourceLabel,
        previewMode,
        isPdfMode,
        pdfPages,
        pdfInitialPages,
        pdfSources,
        pdfSourceNames,
        loadedInitialPath,
        dirtyState,
        nonPageDirty,
        initialRestoreDone,
        templateDocx,
    ) {
        if (!initialRestoreDone) return@LaunchedEffect
        val encoded = StudioSavedStateCodec.encode(buildCurrentSavedState())
        studioVm.lastEncodedState = encoded
        studioVm.templateDocxCache = templateDocx
        delay(400)
        val snapshotText = content.text
        val tpl = templateDocx
        withContext(Dispatchers.IO) {
            runCatching {
                writeStudioDraftFile(draftFile, snapshotText)
                if (tpl != null) writeStudioBytesFile(templateFile, tpl)
            }
        }
    }

    LaunchedEffect(initialWorkspacePath, initialRestoreDone) {
        if (!initialRestoreDone) return@LaunchedEffect
        if (shouldSkipInitialWorkspaceLoad(loadedInitialPath, initialWorkspacePath, hasRestoredSnapshot)) return@LaunchedEffect
        if (initialWorkspacePath.isNullOrBlank()) return@LaunchedEffect
        busy = true
        var pendingPdf: File? = null
        try {
            val parsed = withContext(Dispatchers.IO) {
                val fromDemo = initialWorkspacePath.startsWith("demo:")
                val rel = if (fromDemo) initialWorkspacePath.removePrefix("demo:") else initialWorkspacePath
                val ws = if (fromDemo) WorkspaceFiles.demoWorkspace() else WorkspaceFiles.appWorkspace()
                val bytes = ws.readBytesIfExists(rel, MAX_IMPORT_BYTES)
                    ?: throw IllegalArgumentException("工作区文件不存在：$rel")
                val name = rel.substringAfterLast('/')
                parseStudioImportBytes(context, bytes, name, (if (fromDemo) "演示工作区：" else "工作区：") + rel)
            }
            pendingPdf = parsed.pdfFile
            applyParsedImport(parsed)
            loadedInitialPath = initialWorkspacePath
            pendingPdf = null
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            toast(context, e.message ?: "打开工作区文件失败")
        } finally {
            pendingPdf?.let { runCatching { it.delete() } }
            busy = false
        }
    }

    val openFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                busy = true
                var tmpFile: File? = null
                var uncommittedPdf: File? = null
                try {
                    val (name, file) = withContext(Dispatchers.IO) { readUriToCache(context, uri, "open") }
                    tmpFile = file
                    val bytes = withContext(Dispatchers.IO) { file.readBytes() }
                    val parsed = parseStudioImportBytes(context, bytes, name, "手机文件：$name")
                    uncommittedPdf = parsed.pdfFile
                    applyParsedImport(parsed)
                    uncommittedPdf = null
                    toast(context, "已打开：$name")
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    toast(context, e.message ?: "打开失败")
                } finally {
                    tmpFile?.let { runCatching { it.delete() } }
                    uncommittedPdf?.let { runCatching { it.delete() } }
                    busy = false
                }
            }
        }
    }

    BackHandler(enabled = dirtyState.modified) { pendingDiscardAction = "back" }
    pendingDiscardAction?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingDiscardAction = null },
            title = { Text("放弃未保存的修改？") },
            text = { Text("当前文档有尚未导出或存到工作区的修改，放弃后将无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    val act = action
                    pendingDiscardAction = null
                    dirtyState = dirtyState.copy(
                        modified = modifiedAfterDiscardConfirm(act, dirtyState.modified),
                        revision = dirtyState.revision + 1,
                    )
                    when (act) {
                        "open" -> openFileLauncher.launch(arrayOf("*/*"))
                        "new" -> loadMarkdownText("", "未命名文档", "新建文档", null)
                        "back" -> onBack()
                    }
                }) { Text("放弃修改") }
            },
            dismissButton = { TextButton(onClick = { pendingDiscardAction = null }) { Text("继续编辑") } },
        )
    }

    val mergePdfLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            runIo(StudioIoKind.PDF_PAGE_EDIT) {
                val newSources = pdfSources.toMutableMap()
                val newNames = pdfSourceNames.toMutableMap()
                val addedPages = mutableListOf<PdfPageTool.PdfPageRef>()
                val addedFiles = mutableListOf<File>()
                val tmpCopies = mutableListOf<File>()
                try {
                    withContext(Dispatchers.IO) {
                        val dir = File(context.cacheDir, "pdf-sources").apply { mkdirs() }
                        for (uri in uris) {
                            val (name, tmpFile) = readUriToCache(context, uri, "merge")
                            tmpCopies += tmpFile
                            val bytes = tmpFile.readBytes()
                            val cls = classifyStudioImport(bytes, name)
                            require(cls.kind == StudioFileKind.PDF) { "所选文件不是有效的 PDF：$name" }
                            val pdfFile = File(dir, "src-${UUID.randomUUID()}.pdf")
                            writeStudioBytesFile(pdfFile, bytes)
                            addedFiles += pdfFile
                            val key = pdfFile.absolutePath
                            val meta = PdfPageTool.inspectPdf(pdfFile, key)
                            newSources[key] = pdfFile
                            newNames[key] = name
                            repeat(meta.pageCount) { idx -> addedPages += PdfPageTool.PdfPageRef(key, idx) }
                        }
                    }
                    pdfSources = newSources
                    pdfSourceNames = newNames
                    pdfPages = pdfPages + addedPages
                    dirtyState = markStudioEdited(dirtyState)
                    toast(context, "已合并 ${addedFiles.size} 个 PDF（共新增 ${addedPages.size} 页）")
                } catch (c: CancellationException) {
                    addedFiles.forEach { runCatching { it.delete() } }
                    throw c
                } catch (e: Exception) {
                    addedFiles.forEach { runCatching { it.delete() } }
                    throw e
                } finally {
                    tmpCopies.forEach { runCatching { it.delete() } }
                }
            }
        }
    }

    val pdfExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri != null) runIo(StudioIoKind.EXPORT_DOCUMENT) { exportMarkdownPdfToUri(uri) }
    }
    val pdfPagesExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri != null) {
            val pages = pdfPages
            val sources = pdfSources
            runIo(StudioIoKind.EXPORT_DOCUMENT) {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        PdfPageTool.exportPagesInOrder(pages, sources, out)
                    } ?: throw IllegalStateException("无法写入所选位置")
                }
                toast(context, "已按当前页序导出新 PDF（原文件未改动）")
            }
        }
    }
    val docxExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) runIo(StudioIoKind.EXPORT_DOCUMENT) { exportDocxToUri(uri) }
    }
    val mdExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) runIo(StudioIoKind.EXPORT_DOCUMENT) { exportMarkdownToUri(uri) }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(if (isPdfMode) "文档工坊 · PDF 页面编辑" else "文档工坊（MD / Word / PDF）", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = { if (dirtyState.modified) pendingDiscardAction = "back" else onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                },
                actions = {
                    IconButton(
                        onClick = {
                            val act = onOpenButtonClicked(dirtyState.modified)
                            if (act != null) pendingDiscardAction = act else openFileLauncher.launch(arrayOf("*/*"))
                        },
                        enabled = !busy,
                    ) {
                        Icon(Icons.Outlined.FileOpen, contentDescription = "打开文件")
                    }
                    TextButton(
                        onClick = {
                            if (dirtyState.modified) pendingDiscardAction = "new" else {
                                loadMarkdownText("", "未命名文档", "新建文档", null)
                            }
                        },
                        enabled = !busy,
                    ) { Text("新建") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; dirtyState = markStudioEdited(dirtyState); nonPageDirty = true },
                    label = { Text("文档名（不含扩展名）") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Text("来源：$sourceLabel" + if (dirtyState.modified) " · 有未导出修改" else "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)

            if (isPdfMode) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { mergePdfLauncher.launch(arrayOf("application/pdf")) }, enabled = !busy) { Text("合并 PDF…") }
                    OutlinedButton(onClick = { showAppendTextDialog = true }, enabled = !busy) { Text("插入文本页…") }
                    OutlinedButton(
                        onClick = {
                            val (resetPages, dirtyAfterReset) = resetPdfPagesState(pdfPages, pdfInitialPages, nonPageDirty)
                            pdfPages = resetPages
                            dirtyState = dirtyState.copy(modified = dirtyAfterReset, revision = dirtyState.revision + 1)
                        },
                        enabled = !busy,
                    ) { Text("重置页序") }
                    Button(
                        onClick = { pdfPagesExportLauncher.launch("${title.ifBlank { "导出文档" }}.pdf") },
                        enabled = !busy && pdfPages.isNotEmpty(),
                    ) { Text("导出为新 PDF") }
                }
                Text(
                    "共 ${pdfPages.size} 页 · 支持删页、前移/后移调页序、合并多个 PDF 与插入文本页。原 PDF 不会被修改，确认后点「导出为新 PDF」保存。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (pdfPages.isEmpty()) {
                    Text("当前页列表为空（已全部删除）。可点「重置页序」恢复最初页面，或合并其他 PDF。", color = MaterialTheme.colorScheme.error)
                }
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(pdfPages, key = { idx, ref -> "$idx:${ref.sourceKey}:${ref.pageIndex}" }) { idx, ref ->
                        val file = pdfSources[ref.sourceKey]
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val thumb by produceState<Bitmap?>(initialValue = null, file, ref.pageIndex) {
                                    value = if (file == null) null else withContext(Dispatchers.IO) {
                                        runCatching { PdfPageTool.renderThumbnail(file, ref.pageIndex, 260) }.getOrNull()
                                    }
                                }
                                val bmp = thumb
                                if (bmp != null) {
                                    Image(bitmap = bmp.asImageBitmap(), contentDescription = "第 ${idx + 1} 页预览", modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp))
                                } else {
                                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(22.dp)) }
                                }
                                Text(
                                    "第 ${idx + 1} 页" + (if (ref.pageIndex != idx) "（原${ref.pageIndex + 1}）" else ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                )
                                Text(
                                    (pdfSourceNames[ref.sourceKey] ?: "").take(10),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    TextButton(
                                        onClick = {
                                            if (idx > 0) {
                                                val m = pdfPages.toMutableList()
                                                val tmp = m[idx - 1]; m[idx - 1] = m[idx]; m[idx] = tmp
                                                pdfPages = m; dirtyState = markStudioEdited(dirtyState)
                                            }
                                        },
                                        enabled = idx > 0,
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 1.dp, vertical = 0.dp),
                                    ) { Text("前移", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                                    TextButton(
                                        onClick = {
                                            if (idx < pdfPages.lastIndex) {
                                                val m = pdfPages.toMutableList()
                                                val tmp = m[idx + 1]; m[idx + 1] = m[idx]; m[idx] = tmp
                                                pdfPages = m; dirtyState = markStudioEdited(dirtyState)
                                            }
                                        },
                                        enabled = idx < pdfPages.lastIndex,
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 1.dp, vertical = 0.dp),
                                    ) { Text("后移", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                                    TextButton(
                                        onClick = {
                                            val m = pdfPages.toMutableList()
                                            m.removeAt(idx)
                                            pdfPages = m; dirtyState = markStudioEdited(dirtyState)
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 1.dp, vertical = 0.dp),
                                    ) { Text("删除", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                                }
                            }
                        }
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = !previewMode, onClick = { previewMode = false }, label = { Text("编辑 Markdown") })
                    FilterChip(selected = previewMode, onClick = { previewMode = true }, label = { Text("实时预览") })
                    if (templateDocx != null) {
                        Text("含原 Word 模板样式", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { showFindBar = !showFindBar }) { Text(if (showFindBar) "收起查找" else "查找替换") }
                }

                if (showFindBar) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(findQuery, { findQuery = it }, label = { Text("查找") }, singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedTextField(replaceText, { replaceText = it }, label = { Text("替换为") }, singleLine = true, modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                val from = if (content.selectionEnd > content.selectionStart) content.selectionEnd else content.selectionStart + 1
                                val hit = findNextOccurrence(content.text, findQuery, from, ignoreCase = true)
                                if (hit != null) content = content.copy(selection = TextRange(hit.first, hit.second))
                                else toast(context, "未找到「$findQuery」")
                            }) { Text("下一个") }
                            TextButton(onClick = {
                                val selText = content.text.substring(content.selectionStart, content.selectionEnd)
                                if (selText.equals(findQuery, ignoreCase = true) && findQuery.isNotEmpty()) {
                                    val s = content.selectionStart
                                    val e = content.selectionEnd
                                    val nt = content.text.substring(0, s) + replaceText + content.text.substring(e)
                                    pushUndo(content)
                                    content = TextFieldValue(nt, TextRange((s + replaceText.length).coerceIn(0, nt.length)))
                                    dirtyState = markStudioEdited(dirtyState)
                                }
                                val from = if (content.selectionEnd > content.selectionStart) content.selectionEnd else content.selectionStart + 1
                                val hit = findNextOccurrence(content.text, findQuery, from, ignoreCase = true)
                                if (hit != null) content = content.copy(selection = TextRange(hit.first, hit.second))
                            }) { Text("替换") }
                            TextButton(onClick = {
                                val (nt, count) = replaceAllOccurrences(content.text, findQuery, replaceText, ignoreCase = true)
                                if (count > 0) {
                                    pushUndo(content)
                                    content = TextFieldValue(nt, TextRange(content.selectionStart.coerceAtMost(nt.length)))
                                    dirtyState = markStudioEdited(dirtyState)
                                }
                                toast(context, "已替换 $count 处")
                            }) { Text("全部替换") }
                        }
                    }
                }

                if (!previewMode) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(onClick = { undo() }, enabled = undoStack.isNotEmpty(), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("撤销", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { redo() }, enabled = redoStack.isNotEmpty(), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("重做", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(toggleLinePrefix(content.text, content.selectionStart, content.selectionEnd, "# ")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("H1", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(toggleLinePrefix(content.text, content.selectionStart, content.selectionEnd, "## ")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("H2", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(wrapSelection(content.text, content.selectionStart, content.selectionEnd, "**", "**", "加粗文字")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("加粗", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(wrapSelection(content.text, content.selectionStart, content.selectionEnd, "*", "*", "斜体文字")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("斜体", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(wrapSelection(content.text, content.selectionStart, content.selectionEnd, "`", "`", "代码")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("代码", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(toggleLinePrefix(content.text, content.selectionStart, content.selectionEnd, "- ")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("列表", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(toggleLinePrefix(content.text, content.selectionStart, content.selectionEnd, "", ordered = true)) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("编号", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(toggleLinePrefix(content.text, content.selectionStart, content.selectionEnd, "- [ ] ")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("任务", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(toggleLinePrefix(content.text, content.selectionStart, content.selectionEnd, "> ")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("引用", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(wrapSelection(content.text, content.selectionStart, content.selectionEnd, "[", "](https://example.com)", "链接文字")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("链接", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(insertMarkdownBlock(content.text, content.selectionStart, content.selectionEnd, "| 列1 | 列2 |\n| --- | --- |\n| 内容 | 内容 |")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("表格", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(insertMarkdownBlock(content.text, content.selectionStart, content.selectionEnd, "```\ncode\n```")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("代码块", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = { applyTextEdit(insertMarkdownBlock(content.text, content.selectionStart, content.selectionEnd, "---")) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("分割线", style = MaterialTheme.typography.labelSmall) }
                    }

                    OutlinedTextField(
                        value = content,
                        onValueChange = { nv ->
                            val oldText = content.text
                            if (nv.text != oldText) pushUndo(content)
                            content = nv
                            dirtyState = reduceStudioTextChange(dirtyState, oldText, nv.text)
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = MaterialTheme.typography.bodyMedium.fontSize),
                        placeholder = { Text("在这里输入或编辑内容，支持 Markdown 语法；也可直接导出为 PDF / Word / MD。") },
                    )
                    val st = remember(content.text) { markdownStats(content.text) }
                    Text("字数（非空白）${st.nonWhitespaceChars} · 字符 ${st.chars} · 行数 ${st.lines}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(4.dp)) {
                        if (content.text.isBlank()) {
                            Text("暂无内容可预览，切回「编辑 Markdown」输入文字。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            MarkdownText(source = content.text)
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { pdfExportLauncher.launch("${title.ifBlank { "文档" }}.pdf") },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("导出 PDF", maxLines = 1) }
                    OutlinedButton(
                        onClick = { docxExportLauncher.launch("${title.ifBlank { "文档" }}.docx") },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("导出 Word", maxLines = 1) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { mdExportLauncher.launch("${title.ifBlank { "文档" }}.md") },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("导出 MD", maxLines = 1) }
                    OutlinedButton(
                        onClick = {
                            val ext = if (templateDocx != null) ".docx" else ".md"
                            saveWorkspaceName = title.ifBlank { "文档" }.removeSuffix(ext) + ext
                            showSaveWorkspaceDialog = true
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("存到工作区", maxLines = 1) }
                    OutlinedButton(
                        onClick = { showShareDialog = true },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("分享", maxLines = 1) }
                }
            }

            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }

    if (showSaveWorkspaceDialog) {
        AlertDialog(
            onDismissRequest = { showSaveWorkspaceDialog = false },
            title = { Text("保存到 App 工作区") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("文件名以 .md / .txt / .docx 结尾（.docx 保存为 Word 文档）。保存后可在抽屉「工作区文件」中打开、分享或继续编辑。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(saveWorkspaceName, { saveWorkspaceName = it }, singleLine = true, label = { Text("工作区相对路径") }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val rawName = saveWorkspaceName.trim()
                    if (rawName.isBlank()) return@TextButton
                    val finalName = when {
                        rawName.endsWith(".docx", true) || rawName.endsWith(".md", true) || rawName.endsWith(".txt", true) -> rawName
                        else -> "$rawName.md"
                    }
                    val md = content.text
                    val tpl = templateDocx
                    showSaveWorkspaceDialog = false
                    runIo(StudioIoKind.SAVE_WORKSPACE) {
                        withContext(Dispatchers.IO) {
                            val ws = WorkspaceFiles.appWorkspace()
                            if (finalName.endsWith(".docx", true)) {
                                val baos = ByteArrayOutputStream()
                                DocxCodec.markdownToDocx(md, baos, tpl?.let { ByteArrayInputStream(it) })
                                ws.restoreBytes(finalName, baos.toByteArray())
                            } else {
                                ws.restoreBytes(finalName, md.toByteArray(Charsets.UTF_8))
                            }
                        }
                        toast(context, "已保存到工作区：$finalName")
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showSaveWorkspaceDialog = false }) { Text("取消") } },
        )
    }

    if (showShareDialog) {
        AlertDialog(
            onDismissRequest = { showShareDialog = false },
            title = { Text("分享导出格式") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showShareDialog = false; shareDocument("pdf") }, modifier = Modifier.fillMaxWidth()) { Text("分享 PDF 文件") }
                    Button(onClick = { showShareDialog = false; shareDocument("docx") }, modifier = Modifier.fillMaxWidth()) { Text("分享 Word（.docx）文件") }
                    Button(onClick = { showShareDialog = false; shareDocument("md") }, modifier = Modifier.fillMaxWidth()) { Text("分享 Markdown（.md）文件") }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showShareDialog = false }) { Text("取消") } },
        )
    }

    if (showAppendTextDialog) {
        AlertDialog(
            onDismissRequest = { showAppendTextDialog = false },
            title = { Text("在 PDF 末尾插入文本页") },
            text = {
                OutlinedTextField(
                    value = appendText,
                    onValueChange = { appendText = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                    label = { Text("输入 Markdown 文本，渲染为新 PDF 页插入末尾") },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (appendText.isBlank()) return@TextButton
                        val md = appendText
                        appendText = ""
                        showAppendTextDialog = false
                        runIo(StudioIoKind.APPEND_TEXT_PAGE) {
                            var tmp: File? = null
                            try {
                                val f = withContext(Dispatchers.IO) {
                                    val dir = File(context.cacheDir, "pdf-sources").apply { mkdirs() }
                                    val outFile = File(dir, "append-${UUID.randomUUID()}.pdf")
                                    tmp = outFile
                                    outFile.outputStream().use { out -> PdfExporter.exportMarkdownToPdf(md, title, out) }
                                    outFile
                                }
                                val key = f.absolutePath
                                val meta = withContext(Dispatchers.IO) { PdfPageTool.inspectPdf(f, key) }
                                val newRefs = (0 until meta.pageCount).map { PdfPageTool.PdfPageRef(key, it) }
                                pdfSources = pdfSources + (key to f)
                                pdfSourceNames = pdfSourceNames + (key to "文本页")
                                pdfPages = pdfPages + newRefs
                                dirtyState = markStudioEdited(dirtyState)
                                tmp = null
                                toast(context, "已插入 ${meta.pageCount} 页文本页到 PDF 末尾")
                            } catch (c: CancellationException) {
                                tmp?.let { runCatching { it.delete() } }
                                throw c
                            } catch (e: Exception) {
                                tmp?.let { runCatching { it.delete() } }
                                throw e
                            }
                        }
                    },
                ) { Text("插入") }
            },
            dismissButton = { TextButton(onClick = { showAppendTextDialog = false }) { Text("取消") } },
        )
    }
}

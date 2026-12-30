package com.example.dalyoko.harness

import com.example.dalyoko.AppContextHolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Thrown when a workspace path or operation violates the sandbox rules. */
class WorkspaceException(message: String) : IllegalArgumentException(message)

data class WorkspaceEntry(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
)

data class WorkspaceListing(
    val directory: String,
    val entries: List<WorkspaceEntry>,
    val truncated: Boolean,
    /** Number of eligible entries found, or null when the directory scan hit its cap. */
    val totalEntries: Int?,
)

data class WorkspacePreview(
    val relativePath: String,
    val sizeBytes: Long,
    val truncated: Boolean,
    val binary: Boolean,
    val text: String,
)

/**
 * Sandboxed access to one workspace directory (by default `filesDir/workspace`).
 *
 * Every path is a workspace-relative path. Absolute paths, `..` segments, control
 * characters and any symbolic link inside the workspace are rejected; all reads,
 * writes and listings are canonicalised and must stay under [root]. I/O is bounded:
 * reads stop at [MAX_READ_BYTES], writes at [MAX_WRITE_BYTES], imports at
 * [MAX_IMPORT_BYTES], exports at [MAX_EXPORT_BYTES] and listings at
 * [MAX_LIST_ENTRIES] entries (at most [MAX_LIST_SCAN_ENTRIES] scanned).
 */
class WorkspaceFiles(rootDirectory: File) {
    val root: File

    init {
        if (Files.isSymbolicLink(rootDirectory.toPath())) {
            throw WorkspaceException("工作区目录不能是符号链接：${rootDirectory.path}")
        }
        if (!rootDirectory.exists() && !rootDirectory.mkdirs() && !rootDirectory.isDirectory) {
            throw WorkspaceException("无法创建工作区目录：${rootDirectory.path}")
        }
        if (!rootDirectory.isDirectory) {
            throw WorkspaceException("工作区路径不是目录：${rootDirectory.path}")
        }
        root = try {
            rootDirectory.canonicalFile
        } catch (failure: IOException) {
            throw WorkspaceException("无法解析工作区目录：${failure.message ?: rootDirectory.path}")
        }
    }

    /**
     * List one workspace directory. Directories sort first, then names
     * case-insensitively. Symbolic links, special files and internal temp files are
     * never exposed.
     */
    fun list(relativeDirectory: String = ".", maxEntries: Int = MAX_LIST_ENTRIES): WorkspaceListing {
        val directory = resolve(relativeDirectory)
        if (!directory.exists()) throw IOException("目录不存在：$relativeDirectory")
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) {
            throw IOException("不是目录：$relativeDirectory")
        }

        val entries = ArrayList<WorkspaceEntry>()
        var truncated = false
        var scanned = 0
        val capEntries = maxEntries.coerceAtLeast(1)
        val scanCap = maxOf(MAX_LIST_SCAN_ENTRIES, capEntries)
        var total: Int? = null
        try {
            Files.newDirectoryStream(directory.toPath()).use { stream ->
                for (entryPath in stream) {
                    scanned++
                    if (scanned > scanCap) {
                        truncated = true
                        total = null
                        break
                    }
                    if (Files.isSymbolicLink(entryPath)) continue
                    val child = entryPath.toFile()
                    if (child.name.startsWith(INTERNAL_PREFIX)) continue
                    val canonical = try {
                        child.canonicalFile
                    } catch (failure: IOException) {
                        continue
                    }
                    if (!isInsideRoot(canonical)) continue
                    val isDirectory = Files.isDirectory(entryPath, LinkOption.NOFOLLOW_LINKS)
                    val isFile = Files.isRegularFile(entryPath, LinkOption.NOFOLLOW_LINKS)
                    if (!isDirectory && !isFile) continue
                    entries += WorkspaceEntry(
                        name = child.name,
                        relativePath = relativePathOf(canonical),
                        isDirectory = isDirectory,
                        sizeBytes = canonical.length(),
                        lastModified = canonical.lastModified(),
                    )
                }
            }
        } catch (failure: IOException) {
            throw IOException("无法列出目录：$relativeDirectory", failure)
        }
        if (total == null && !truncated) total = entries.size

        val sorted = entries.sortedWith(
            compareByDescending<WorkspaceEntry> { it.isDirectory }
                .thenBy { it.name.lowercase() }
                .thenBy { it.name },
        )
        val limited = if (sorted.size > capEntries) {
            truncated = true
            sorted.take(capEntries)
        } else {
            sorted
        }
        return WorkspaceListing(
            directory = relativePathOf(directory),
            entries = limited,
            truncated = truncated,
            totalEntries = total,
        )
    }

    /**
     * Recursively collect regular files for indexing. Returns at most [maxFiles]
     * entries (default [MAX_RECURSIVE_FILES]), sorted by workspace-relative path.
     * Directories are scanned breadth-first at most [MAX_RECURSIVE_DIRECTORIES] times,
     * symbolic links are never followed and hidden internal temp files are skipped.
     *
     * Store [WorkspaceEntry.relativePath] in an index (it survives reinstall/path
     * changes) and turn it back into a sandboxed absolute [File] with [resolve].
     */
    fun listFilesRecursive(
        startDirectory: String = ".",
        maxFiles: Int = MAX_RECURSIVE_FILES,
    ): List<WorkspaceEntry> {
        if (maxFiles <= 0) return emptyList()
        val start = resolve(startDirectory)
        if (!start.exists()) throw IOException("目录不存在：$startDirectory")
        if (!start.isDirectory || Files.isSymbolicLink(start.toPath())) {
            throw IOException("不是目录：$startDirectory")
        }
        val files = ArrayList<WorkspaceEntry>()
        val queue = ArrayDeque<String>()
        queue.add(relativePathOf(start))
        var scannedDirectories = 0
        while (queue.isNotEmpty() && files.size < maxFiles && scannedDirectories < MAX_RECURSIVE_DIRECTORIES) {
            val directory = queue.removeFirst()
            scannedDirectories++
            for (entry in list(directory, maxEntries = maxOf(MAX_LIST_SCAN_ENTRIES, maxFiles.coerceAtMost(50_000))).entries) {
                if (entry.isDirectory) {
                    queue.add(entry.relativePath)
                } else {
                    files.add(entry)
                    if (files.size >= maxFiles) break
                }
            }
        }
        return files.sortedBy { it.relativePath }
    }

    /**
     * Read a bounded UTF-8 preview of a regular file. Files containing a NUL byte in
     * the read window are reported as binary instead of decoded.
     */
    fun readText(relativePath: String, maxBytes: Int = MAX_READ_BYTES): WorkspacePreview {
        if (maxBytes <= 0) throw WorkspaceException("预览上限必须大于 0")
        val file = resolve(relativePath)
        requireRegularFile(file, relativePath)
        val limit = minOf(maxBytes.toLong(), MAX_READ_BYTES.toLong()).toInt()
        val fileSize = file.length()
        val buffer = ByteArray(limit + 1)
        var total = 0
        try {
            file.inputStream().use { input ->
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read == -1) break
                    total += read
                }
            }
        } catch (failure: IOException) {
            throw IOException("无法读取文件：$relativePath", failure)
        }
        val truncated = total > limit || fileSize > limit
        val bytes = buffer.copyOf(minOf(total, limit))
        val binary = bytes.any { it == 0.toByte() }
        return WorkspacePreview(
            relativePath = relativePathOf(file),
            sizeBytes = fileSize,
            truncated = truncated,
            binary = binary,
            text = if (binary) "" else decodeUtf8PreviewSafe(bytes, truncated),
        )
    }

    /** Write UTF-8 text to a workspace file, replacing an existing regular file. */
    fun writeText(relativePath: String, content: String): WorkspaceEntry {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_WRITE_BYTES) {
            throw WorkspaceException("内容太大，最大 ${MAX_WRITE_BYTES / 1024} KiB")
        }
        return writeBytes(relativePath, bytes)
    }

    /**
     * Copy a bounded SAF/content stream into the workspace. The destination name is
     * sanitised, de-duplicated (`name (1).ext`) and written through a temp file, so a
     * failed or oversized import leaves no partial file behind.
     */
    fun importStream(
        directory: String,
        suggestedName: String?,
        input: InputStream,
        maxBytes: Long = MAX_IMPORT_BYTES,
    ): WorkspaceEntry {
        if (maxBytes <= 0) throw WorkspaceException("导入上限必须大于 0")
        val dir = resolve(directory)
        if (!dir.exists()) throw IOException("目录不存在：$directory")
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) {
            throw IOException("不是目录：$directory")
        }
        val safeName = sanitizeFileName(suggestedName)
        val target = uniqueTarget(dir, safeName)
        val temp = File(dir, "$INTERNAL_PREFIX${UUID.randomUUID()}.tmp")
        var total = 0L
        try {
            Files.newOutputStream(
                temp.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { output ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > maxBytes) {
                        throw WorkspaceException("导入文件太大（上限 $maxBytes 字节）")
                    }
                    output.write(buffer, 0, read)
                }
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (failure: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath())
            }
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(temp.toPath()) }
            throw failure
        }
        return entryFor(target)
    }

    /** Stream a workspace file to an output stream (SAF export), bounded by [maxBytes]. */
    fun copyTo(
        relativePath: String,
        output: OutputStream,
        maxBytes: Long = MAX_EXPORT_BYTES,
    ): Long {
        if (maxBytes <= 0) throw WorkspaceException("导出上限必须大于 0")
        val file = resolve(relativePath)
        requireRegularFile(file, relativePath)
        val size = file.length()
        if (size > maxBytes) {
            throw WorkspaceException("文件太大，无法导出（上限 $maxBytes 字节）：$relativePath")
        }
        var total = 0L
        try {
            file.inputStream().use { input ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > maxBytes) {
                        throw WorkspaceException("文件太大，无法导出（上限 $maxBytes 字节）：$relativePath")
                    }
                    output.write(buffer, 0, read)
                }
            }
            output.flush()
        } catch (failure: WorkspaceException) {
            throw failure
        } catch (failure: IOException) {
            throw IOException("导出失败：$relativePath", failure)
        }
        return total
    }

    /**
     * Resolve a workspace-relative path to a canonical [File] that is guaranteed to be
     * inside [root]. Rejects absolute paths (except the legacy `/workspace/...` form),
     * `..`, drive/colon paths, control characters and any symbolic link component.
     */
    fun resolve(relativePath: String): File {
        val normalized = normalizeRelativePath(relativePath)
        if (normalized == ".") return root
        var current = root
        for (segment in normalized.split('/')) {
            val next = File(current, segment)
            if (Files.isSymbolicLink(next.toPath())) {
                throw WorkspaceException("拒绝符号链接路径：$relativePath")
            }
            if (next.exists()) {
                val canonical = try {
                    next.canonicalFile
                } catch (failure: IOException) {
                    throw WorkspaceException("无法解析路径：$relativePath")
                }
                if (!isInsideRoot(canonical)) {
                    throw WorkspaceException("路径超出了工作区：$relativePath")
                }
                if (canonical != next) {
                    throw WorkspaceException("路径包含链接，已拒绝：$relativePath")
                }
            }
            current = next
        }
        val canonicalTarget = try {
            current.canonicalFile
        } catch (failure: IOException) {
            throw WorkspaceException("无法解析路径：$relativePath")
        }
        if (!isInsideRoot(canonicalTarget)) {
            throw WorkspaceException("路径超出了工作区：$relativePath")
        }
        return canonicalTarget
    }

    /** Workspace-relative path (with `/` separators) for a file under or equal to [root]. */
    fun relativePath(file: File): String {
        val canonical = try {
            file.canonicalFile
        } catch (failure: IOException) {
            throw WorkspaceException("无法解析文件路径：${file.path}")
        }
        return relativePathOf(canonical)
    }

    /** Canonical workspace-relative path (e.g. `./a.txt` -> `a.txt`) after sandbox checks. */
    internal fun canonicalRelativePath(relativePath: String): String = relativePathOf(resolve(relativePath))

    /** Reads raw bytes for pre-write snapshots; returns null when the target does not exist yet. */
    fun readBytesIfExists(relativePath: String, maxBytes: Long = MAX_SNAPSHOT_BYTES): ByteArray? {
        val file = resolve(relativePath)
        if (!file.exists()) return null
        requireRegularFile(file, relativePath)
        if (file.length() > maxBytes) throw WorkspaceException("文件超过快照大小上限：$relativePath")
        return file.readBytes()
    }

    /** Restores raw bytes through the same atomic write path used by writes. */
    fun restoreBytes(relativePath: String, bytes: ByteArray): WorkspaceEntry = writeBytes(relativePath, bytes)

    /** Deletes a single regular file in the workspace; idempotent when already absent. Never recurses. */
    fun deleteFile(relativePath: String) {
        val file = resolve(relativePath)
        if (file == root) throw WorkspaceException("不能删除工作区根目录")
        if (!file.exists()) return
        requireRegularFile(file, relativePath)
        if (!file.delete() && file.exists()) throw IOException("无法删除文件：$relativePath")
    }

    private fun writeBytes(relativePath: String, bytes: ByteArray): WorkspaceEntry {
        val target = resolve(relativePath)
        if (target == root) throw WorkspaceException("不能写入工作区根目录：$relativePath")
        if (target.isDirectory || Files.isDirectory(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("目标是一个目录：$relativePath")
        }
        if (Files.isSymbolicLink(target.toPath())) {
            throw WorkspaceException("拒绝符号链接：$relativePath")
        }
        if (target.exists() && !Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("不是普通文件：$relativePath")
        }
        val parent = target.parentFile ?: throw WorkspaceException("无法写入工作区根目录：$relativePath")
        ensureDirectory(parent, relativePath)
        val temp = File(parent, "$INTERNAL_PREFIX${UUID.randomUUID()}.tmp")
        try {
            temp.writeBytes(bytes)
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (failure: AtomicMoveNotSupportedException) {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(temp.toPath()) }
            throw failure
        }
        return entryFor(target)
    }

    private fun ensureDirectory(directory: File, rawPath: String) {
        if (Files.isSymbolicLink(directory.toPath())) {
            throw WorkspaceException("拒绝符号链接：$rawPath")
        }
        if (!directory.exists()) {
            if (!directory.toPath().normalize().startsWith(root.toPath())) {
                throw WorkspaceException("路径超出了工作区：$rawPath")
            }
            if (!directory.mkdirs() && !directory.isDirectory) {
                throw IOException("无法创建目录：$rawPath")
            }
        }
        if (!directory.isDirectory) throw IOException("不是目录：$rawPath")
        val canonical = try {
            directory.canonicalFile
        } catch (failure: IOException) {
            throw WorkspaceException("无法解析目录：$rawPath")
        }
        if (!isInsideRoot(canonical) || canonical != directory) {
            throw WorkspaceException("路径包含了链接或超出了工作区：$rawPath")
        }
    }

    private fun requireRegularFile(file: File, rawPath: String) {
        if (!file.exists()) throw IOException("文件不存在：$rawPath")
        if (Files.isSymbolicLink(file.toPath())) {
            throw WorkspaceException("拒绝符号链接：$rawPath")
        }
        if (!file.isFile || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("不是文件：$rawPath")
        }
    }

    private fun entryFor(file: File): WorkspaceEntry {
        val canonical = try {
            file.canonicalFile
        } catch (failure: IOException) {
            throw WorkspaceException("无法解析文件路径：${file.path}")
        }
        return WorkspaceEntry(
            name = canonical.name,
            relativePath = relativePathOf(canonical),
            isDirectory = canonical.isDirectory,
            sizeBytes = canonical.length(),
            lastModified = canonical.lastModified(),
        )
    }

    private fun relativePathOf(file: File): String {
        val canonical = try {
            file.canonicalFile
        } catch (failure: IOException) {
            throw WorkspaceException("无法解析文件路径：${file.path}")
        }
        if (canonical == root) return "."
        if (!isInsideRoot(canonical)) {
            throw WorkspaceException("文件不在工作区内：${file.path}")
        }
        return root.toPath().relativize(canonical.toPath()).toString().replace('\\', '/')
    }

    private fun isInsideRoot(file: File): Boolean =
        file.canonicalFile.toPath().startsWith(root.toPath())

    private fun normalizeRelativePath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "/") return "."
        if (trimmed.length > MAX_PATH_CHARS) throw WorkspaceException("路径过长")
        if (trimmed.any { it < ' ' || it == '\u007F' }) {
            throw WorkspaceException("路径包含非法字符")
        }
        val unified = trimmed.replace('\\', '/')
        var body = unified
        var hadLeadingSlash = false
        while (body.startsWith("/")) {
            hadLeadingSlash = true
            body = body.substring(1)
        }
        if (body.isEmpty()) return "."
        if (body.contains(':')) {
            throw WorkspaceException("路径必须是工作区内的相对路径：$rawPath")
        }
        val segments = ArrayList<String>()
        for (segment in body.split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> throw WorkspaceException("路径不能包含 ..：$rawPath")
                else -> segments.add(segment)
            }
        }
        if (hadLeadingSlash && segments.isNotEmpty() && segments.first() != WORKSPACE_DIR_NAME) {
            throw WorkspaceException("路径必须是工作区内的相对路径：$rawPath")
        }
        // Legacy callers wrote paths as "workspace/notes/a.txt"; the workspace root is
        // now filesDir/workspace, so keep accepting that prefix as an alias.
        if (segments.firstOrNull() == WORKSPACE_DIR_NAME) {
            segments.removeAt(0)
        }
        if (segments.isEmpty()) return "."
        val normalized = segments.joinToString("/")
        if (normalized.length > MAX_PATH_CHARS) throw WorkspaceException("路径过长")
        return normalized
    }

    private fun sanitizeFileName(suggestedName: String?): String {
        var name = suggestedName.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
        name = ILLEGAL_FILE_NAME_REGEX.replace(name, "_")
        name = name.trim().trimEnd('.', ' ')
        if (name.length > MAX_FILE_NAME_CHARS) {
            val dot = name.lastIndexOf('.')
            name = if (dot in 1 until name.length - 1) {
                val extension = name.substring(dot).take(16)
                name.substring(0, MAX_FILE_NAME_CHARS - extension.length) + extension
            } else {
                name.take(MAX_FILE_NAME_CHARS)
            }
        }
        if (name.isEmpty() || name == "." || name == "..") name = "imported.bin"
        return name
    }

    private fun uniqueTarget(directory: File, fileName: String): File {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val extension = if (dot > 0) fileName.substring(dot) else ""
        for (index in 0 until 1_000) {
            val candidateName = if (index == 0) fileName else "$base ($index)$extension"
            val candidate = File(directory, candidateName)
            if (!candidate.exists() && !Files.isSymbolicLink(candidate.toPath())) {
                return candidate
            }
        }
        return File(directory, "$base-${UUID.randomUUID().toString().take(8)}$extension")
    }

    companion object {
        const val WORKSPACE_DIR_NAME = "workspace"
        const val DEMO_WORKSPACE_DIR_NAME = "demo-workspace"
        const val MAX_READ_BYTES = 64 * 1024
        const val MAX_WRITE_BYTES = 256 * 1024
        const val MAX_IMPORT_BYTES = 8L * 1024 * 1024
        const val MAX_EXPORT_BYTES = 16L * 1024 * 1024
        const val MAX_LIST_ENTRIES = 200
        const val MAX_LIST_SCAN_ENTRIES = 2_000
        const val MAX_RECURSIVE_FILES = 500
        const val MAX_SNAPSHOT_BYTES = 4L * 1024 * 1024

        private const val MAX_RECURSIVE_DIRECTORIES = 200
        private const val MAX_PATH_CHARS = 1_024
        private const val MAX_FILE_NAME_CHARS = 120
        private const val COPY_BUFFER_BYTES = 16 * 1024
        private const val INTERNAL_PREFIX = ".dalyoko-"
        private val ILLEGAL_FILE_NAME_REGEX = Regex("[\\x00-\\x1F\\x7F<>:\"/\\\\|?*]")

        /**
         * Open the app's default workspace: `filesDir/workspace`. The directory is
         * created on demand and must be a real directory directly under filesDir.
         */
        fun appWorkspace(): WorkspaceFiles {
            val filesDir = try {
                AppContextHolder.require().filesDir
            } catch (failure: IllegalStateException) {
                throw WorkspaceException("应用上下文尚未初始化")
            }
            return openAppWorkspace(filesDir)
        }

        /**
         * Open or create the default app layout `filesDir/workspace` under [filesDir].
         * Rejects a symlinked workspace, a non-directory workspace, and any canonical
         * path that is not a direct child named `workspace` of [filesDir]. Split out
         * from [appWorkspace] so JVM tests can exercise the same checks without Android.
         */
        fun openAppWorkspace(filesDir: File): WorkspaceFiles =
            openNamedWorkspace(filesDir, WORKSPACE_DIR_NAME)

        fun demoWorkspace(): WorkspaceFiles {
            val filesDir = try {
                AppContextHolder.require().filesDir
            } catch (failure: IllegalStateException) {
                throw WorkspaceException("应用上下文尚未初始化")
            }
            return openDemoWorkspace(filesDir)
        }

        fun openDemoWorkspace(filesDir: File): WorkspaceFiles =
            openNamedWorkspace(filesDir, DEMO_WORKSPACE_DIR_NAME)

        private fun openNamedWorkspace(filesDir: File, dirName: String): WorkspaceFiles {
            val canonicalFilesDir = try {
                filesDir.canonicalFile
            } catch (failure: IOException) {
                throw WorkspaceException("无法解析应用私有目录")
            }
            val workspace = File(canonicalFilesDir, dirName)
            if (Files.isSymbolicLink(workspace.toPath())) {
                throw WorkspaceException("工作区目录不能是符号链接")
            }
            if (workspace.exists() && !workspace.isDirectory) {
                throw WorkspaceException("工作区路径不是目录")
            }
            if (!workspace.exists() && !workspace.mkdirs() && !workspace.isDirectory) {
                throw WorkspaceException("无法创建工作区目录")
            }
            val canonical = try {
                workspace.canonicalFile
            } catch (failure: IOException) {
                throw WorkspaceException("无法解析工作区目录")
            }
            if (canonical.parentFile?.toPath() != canonicalFilesDir.toPath() ||
                canonical.name != dirName
            ) {
                throw WorkspaceException("工作区目录不在应用私有目录内")
            }
            return WorkspaceFiles(canonical)
        }
    }
}

/** The app's default workspace directory (`filesDir/workspace`). */
internal fun decodeUtf8PreviewSafe(bytes: ByteArray, truncated: Boolean): String {
    if (!truncated || bytes.isEmpty()) return String(bytes, Charsets.UTF_8)
    val minCut = maxOf(0, bytes.size - 3)
    for (cut in bytes.size downTo minCut) {
        val slice = bytes.copyOfRange(0, cut)
        val decoded = runCatching {
            val dec = java.nio.charset.Charset.forName("UTF-8").newDecoder()
            dec.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            dec.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            dec.decode(java.nio.ByteBuffer.wrap(slice)).toString()
        }.getOrNull()
        if (decoded != null) return decoded
    }
    return String(bytes, Charsets.UTF_8)
}

fun workspaceDirectory(): File = WorkspaceFiles.appWorkspace().root

/** Resolve a path inside the app's default workspace. */
fun resolveWorkspaceFile(relativePath: String): File = WorkspaceFiles.appWorkspace().resolve(relativePath)

class FileListTool(
    private val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) : Tool {
    override val spec = ToolSpec(
        name = "files_list",
        description = "List files and directories inside the app's workspace (filesDir/workspace).",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "path": {
                  "type": "string",
                  "description": "Directory relative to the workspace root. Use '.' for the root; a legacy 'workspace/' prefix is accepted."
                }
              },
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.READ_ONLY,
    )

    override suspend fun execute(argumentsJson: String): String {
        val path = ToolArguments.parseObject(argumentsJson).string("path")?.trim().orEmpty()
        val listing = workspaceProvider().list(path.ifBlank { "." })
        return buildString {
            append("path: ")
            append(listing.directory)
            append('\n')
            if (listing.entries.isEmpty()) {
                append("(empty)\n")
                return@buildString
            }
            listing.entries.forEach { entry ->
                append(if (entry.isDirectory) "DIR  " else "FILE ")
                append(entry.sizeBytes.toString().padStart(10))
                append("  ")
                append(entry.name)
                append('\n')
            }
            val total = listing.totalEntries
            if (total != null && total > listing.entries.size) {
                append("... and ${total - listing.entries.size} more entries\n")
            } else if (listing.truncated) {
                append("... and more entries\n")
            }
        }
    }
}

class FileReadTool(
    private val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) : Tool {
    override val spec = ToolSpec(
        name = "files_read",
        description = "Read a UTF-8 text file inside the app's workspace (filesDir/workspace).",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "path": {"type": "string", "description": "File path relative to the workspace root; a legacy 'workspace/' prefix is accepted"}
              },
              "required": ["path"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.READ_ONLY,
    )

    override suspend fun execute(argumentsJson: String): String {
        val path = ToolArguments.parseObject(argumentsJson).string("path")?.trim().orEmpty()
        if (path.isBlank()) throw IllegalArgumentException("files_read requires a path")
        val preview = workspaceProvider().readText(path)
        if (preview.binary) {
            throw IOException("这是二进制文件，当前 files_read 只返回文本：$path")
        }
        return buildString {
            append("path: ")
            append(preview.relativePath)
            append('\n')
            if (preview.truncated) {
                append("[truncated at ${WorkspaceFiles.MAX_READ_BYTES / 1024} KiB]\n")
            }
            append(preview.text)
        }
    }
}

class FileWriteTool(
    val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) : Tool {
    override val spec = ToolSpec(
        name = "files_write",
        description = "Write a UTF-8 text file inside the app's workspace directory (filesDir/workspace). " +
            "Paths are relative to the workspace root; the legacy 'workspace/' prefix is still accepted.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "path": {
                  "type": "string",
                  "description": "File path relative to the workspace root. Must stay inside the workspace."
                },
                "content": {"type": "string", "description": "Text content to write"}
              },
              "required": ["path", "content"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.WRITE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val arguments = ToolArguments.parseObject(argumentsJson)
        val path = arguments.string("path")?.trim().orEmpty()
        if (path.isBlank()) throw IllegalArgumentException("files_write requires a path")
        val content = arguments.string("content")
            ?: throw IllegalArgumentException("files_write requires content")
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > WorkspaceFiles.MAX_WRITE_BYTES) {
            throw IllegalArgumentException("内容太大，最大 ${WorkspaceFiles.MAX_WRITE_BYTES / 1024} KiB")
        }
        val entry = workspaceProvider().writeText(path, content)
        return "已写入 ${entry.relativePath}（${bytes.size} 字节）"
    }
}

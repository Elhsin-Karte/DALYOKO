package com.example.dalyoko.harness

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Runs a shell command inside the workspace with the app's sandbox privileges.
 *
 * The tool is disabled by default in settings (see [ToolCatalog.defaultDisabledTools]
 * and `SettingsStore`); it only runs after the user explicitly enables it. Execution is
 * bounded by [timeoutMillis], output is capped at [MAX_OUTPUT_CHARS], and cancelling the
 * coroutine forcibly terminates the child process.
 */
class TerminalRunTool(
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
    private val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
    private val shell: List<String> = listOf("/system/bin/sh", "-c"),
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Run a shell command inside the app's workspace. " +
            "The command runs with the app's sandbox privileges, not root or ADB privileges. " +
            "Disabled by default; the user must enable it in Settings first.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "command": {"type": "string", "description": "Shell command to execute"}
              },
              "required": ["command"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.EXECUTE,
    )

    override suspend fun execute(argumentsJson: String): String = withContext(Dispatchers.IO) {
        val command = ToolArguments.parseObject(argumentsJson).string("command")?.trim().orEmpty()
        if (command.isBlank()) throw IllegalArgumentException("terminal_run requires a command")
        if (timeoutMillis <= 0) throw IllegalStateException("terminal timeout must be positive")

        val directory = workspaceProvider().root
        val process = try {
            ProcessBuilder(shell + command)
                .directory(directory)
                .redirectErrorStream(true)
                .apply {
                    // ProcessBuilder.environment() lookups are case-sensitive on
                    // Windows (`Path`), while System.getenv is not; find the real key
                    // so the host PATH is preserved and only Android paths are prepended.
                    val env = environment()
                    val pathKey = env.keys.firstOrNull { it.equals("PATH", ignoreCase = true) }
                    val existingPath = pathKey?.let { env[it] }.orEmpty()
                    val newPath = if (existingPath.isBlank()) {
                        DEFAULT_PATH
                    } else {
                        DEFAULT_PATH + File.pathSeparator + existingPath
                    }
                    if (pathKey != null) env[pathKey] = newPath else env["PATH"] = newPath
                }
                .start()
        } catch (failure: IOException) {
            throw IOException("无法启动 shell：${failure.message}", failure)
        }

        val output = StringBuilder()
        val lock = Any()
        var outputTruncated = false
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { bufferedReader ->
                    val chunk = CharArray(READ_CHUNK_CHARS)
                    while (true) {
                        val read = bufferedReader.read(chunk)
                        if (read < 0) break
                        synchronized(lock) {
                            val remaining = MAX_OUTPUT_CHARS - output.length
                            if (remaining > 0) {
                                output.append(chunk, 0, minOf(read, remaining))
                            }
                            if (read > remaining) outputTruncated = true
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        // Cancelling the calling coroutine kills the process tree even while waitFor() is
        // blocked; the polling loop below also checks cancellation explicitly.
        val completion = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { killProcessTree(process) }
            }
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            var finished = false
            while (true) {
                if (process.waitFor(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                    finished = true
                    break
                }
                if (System.nanoTime() >= deadline) break
                coroutineContext.ensureActive()
            }
            if (!finished) {
                runCatching { killProcessTree(process) }
            } else {
                runCatching { killRemainingChildrenOf(process) }
            }
            reader.join(READER_JOIN_MS)
            if (reader.isAlive) {
                // A child process may still hold the pipe open; closing the read end
                // unblocks the daemon reader so cancellation stays prompt.
                runCatching { process.inputStream.close() }
                reader.join(READER_CLOSE_JOIN_MS)
            }
            coroutineContext.ensureActive()

            val exitCode = if (finished) {
                runCatching { process.exitValue() }.getOrDefault(-1)
            } else {
                -1
            }
            val (text, truncated) = synchronized(lock) { output.toString() to outputTruncated }
            buildString {
                append("exit=")
                append(exitCode)
                append('\n')
                if (!finished) {
                    append("timeout=")
                    append(formatTimeout(timeoutMillis))
                    append('\n')
                }
                if (truncated) {
                    append("[output truncated]\n")
                }
                append(text)
            }
        } finally {
            completion?.dispose()
            runCatching { killProcessTree(process) }
            if (process.isAlive) {
                runCatching { process.destroyForcibly() }
            }
            runCatching { process.inputStream.close() }
            runCatching { process.outputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }

    companion object {
        const val TOOL_NAME = "terminal_run"
        const val DEFAULT_TIMEOUT_MS = 30_000L
        const val MAX_OUTPUT_CHARS = 24_000

        private const val POLL_INTERVAL_MS = 25L
        private const val READER_JOIN_MS = 1_000L
        private const val READER_CLOSE_JOIN_MS = 250L
        private const val READ_CHUNK_CHARS = 4_096
        private const val DEFAULT_PATH = "/system/bin:/system/xbin:/vendor/bin"

        private fun formatTimeout(millis: Long): String =
            if (millis % 1_000L == 0L) "${millis / 1_000L}s" else "${millis}ms"

        internal fun killProcessTree(root: Process) {
            val rootPid = readProcessPid(root)
            if (rootPid == null) {
                runCatching { root.destroyForcibly() }
                return
            }
            repeat(2) {
                val kids = collectDescendantPids(rootPid)
                for (pid in kids.asReversed()) killPidSafely(pid)
                runCatching { root.destroyForcibly() }
                if (it == 0) runCatching { Thread.sleep(40L) }
            }
        }

        internal fun killRemainingChildrenOf(root: Process) {
            val rootPid = readProcessPid(root) ?: return
            val kids = collectDescendantPids(rootPid)
            for (pid in kids.asReversed()) killPidSafely(pid)
        }

        private fun readProcessPid(p: Process): Int? {
            var cls: Class<*>? = p.javaClass
            while (cls != null) {
                val value = runCatching {
                    val field = cls.getDeclaredField("pid")
                    field.isAccessible = true
                    (field.get(p) as Number).toInt()
                }.getOrNull()
                if (value != null) return value
                cls = cls.superclass
            }
            return null
        }

        private fun readPpidMap(): Map<Int, Int> {
            val proc = File("/proc")
            if (!proc.isDirectory) return emptyMap()
            val out = HashMap<Int, Int>()
            val entries = proc.listFiles() ?: return emptyMap()
            for (e in entries) {
                val pid = e.name.toIntOrNull() ?: continue
                runCatching {
                    val txt = File(e, "stat").readText()
                    val closeIdx = txt.lastIndexOf(')')
                    if (closeIdx > 0 && closeIdx + 2 < txt.length) {
                        val parts = txt.substring(closeIdx + 2).split(' ')
                        val ppid = parts.getOrNull(1)?.toIntOrNull()
                        if (ppid != null) out[pid] = ppid
                    }
                }
            }
            return out
        }

        internal fun collectDescendantPids(rootPid: Int): List<Int> {
            val ppidOf = readPpidMap()
            if (ppidOf.isEmpty()) return emptyList()
            val byParent = HashMap<Int, MutableList<Int>>()
            for ((child, parent) in ppidOf) byParent.getOrPut(parent) { ArrayList() }.add(child)
            val result = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            val seen = HashSet<Int>()
            queue.add(rootPid)
            seen.add(rootPid)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                for (kid in byParent[cur].orEmpty()) {
                    if (seen.add(kid)) {
                        result.add(kid)
                        queue.add(kid)
                    }
                }
            }
            return result
        }

        private fun killPidSafely(pid: Int) {
            runCatching { android.os.Process.killProcess(pid) }
            runCatching {
                ProcessBuilder("kill", "-9", pid.toString()).start()
            }
        }
    }
}

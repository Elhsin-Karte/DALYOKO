package com.example.dalyoko.harness

import com.example.dalyoko.data.SettingsStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Workspace sandbox, tool compatibility, terminal defaults and web redirect tests.
 * These are plain JVM tests: file tools take an injected workspace, terminal tests use
 * the local shell, and web tests use MockWebServer.
 */
class WorkspaceTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newWorkspace(name: String = "workspace"): WorkspaceFiles =
        WorkspaceFiles(File(tempFolder.root, name))

    // ---------------------------------------------------------------- file tools

    @Test
    fun writesReadsAndListsInsideWorkspace() = runBlocking {
        val workspace = newWorkspace()
        val write = FileWriteTool { workspace }
        val read = FileReadTool { workspace }
        val list = FileListTool { workspace }

        val written = write.execute(writeArgs("notes/hello.txt", "你好"))
        assertTrue(written.contains("notes/hello.txt"))

        // Legacy "workspace/" prefix maps onto the workspace root and is not nested.
        val legacyWritten = write.execute(writeArgs("workspace/legacy.txt", "legacy"))
        assertTrue(legacyWritten.contains("legacy.txt"))
        assertTrue(File(workspace.root, "legacy.txt").isFile)
        assertFalse(File(workspace.root, "workspace").exists())

        val expected = "path: notes/hello.txt\n你好"
        assertEquals(expected, read.execute(pathArgs("notes/hello.txt")))
        assertEquals(expected, read.execute(pathArgs("workspace/notes/hello.txt")))
        assertEquals(expected, read.execute(pathArgs("/workspace/notes/hello.txt")))

        val rootListing = list.execute(pathArgs("."))
        assertTrue(rootListing.startsWith("path: .\n"))
        assertTrue(rootListing.contains("DIR"))
        assertTrue(rootListing.contains("notes"))
        assertTrue(rootListing.contains("legacy.txt"))

        val notesListing = list.execute(pathArgs("notes"))
        assertTrue(notesListing.contains("path: notes"))
        assertTrue(notesListing.contains("FILE"))
        assertTrue(notesListing.contains("hello.txt"))

        assertTrue(list.execute("{}").startsWith("path: .\n"))

        val missing = runCatching { read.execute(pathArgs("missing.txt")) }.exceptionOrNull()
        assertTrue("expected IOException, got $missing", missing is IOException)
        val missingDirectory = runCatching { list.execute(pathArgs("missing")) }.exceptionOrNull()
        assertTrue("expected IOException, got $missingDirectory", missingDirectory is IOException)
    }

    @Test
    fun rejectsTraversalAbsoluteAndDrivePaths() = runBlocking {
        val workspace = newWorkspace()
        val outside = File(tempFolder.root, "outside.txt").apply { writeText("secret") }
        val read = FileReadTool { workspace }
        val write = FileWriteTool { workspace }
        val list = FileListTool { workspace }

        val rejectedPaths = listOf(
            "../outside.txt",
            "notes/../../outside.txt",
            "workspace/../outside.txt",
            "/etc/passwd",
            "C:\\Windows\\win.ini",
            "..\\outside.txt",
            "./../outside.txt",
        )
        for (path in rejectedPaths) {
            assertRejected { read.execute(pathArgs(path)) }
            assertRejected { write.execute(writeArgs(path, "overwritten")) }
        }
        assertRejected { list.execute(pathArgs("..")) }
        assertRejected { list.execute(pathArgs("../")) }
        assertRejected { list.execute(pathArgs("workspace/..")) }

        assertEquals("secret", outside.readText())
        assertFalse(File(tempFolder.root, "overwritten").exists())
        assertFalse(File(tempFolder.root, "evil.txt").exists())
    }

    @Test
    fun rejectsSymlinkEscapesAndSkipsLinksInListings() = runBlocking {
        val workspace = newWorkspace()
        val outside = tempFolder.newFolder("outside")
        File(outside, "secret.txt").writeText("secret")
        val linkDirectory = File(workspace.root, "escape")
        val linkFile = File(workspace.root, "link.txt")
        val linksCreated = runCatching {
            Files.createSymbolicLink(linkDirectory.toPath(), outside.toPath())
            Files.createSymbolicLink(linkFile.toPath(), File(outside, "secret.txt").toPath())
        }.isSuccess
        assumeTrue("Symbolic links are not available on this platform", linksCreated)
        assertTrue(Files.isSymbolicLink(linkDirectory.toPath()))
        assertTrue(Files.isSymbolicLink(linkFile.toPath()))

        val read = FileReadTool { workspace }
        val write = FileWriteTool { workspace }
        val list = FileListTool { workspace }

        assertRejected { read.execute(pathArgs("escape/secret.txt")) }
        assertRejected { read.execute(pathArgs("link.txt")) }
        assertRejected { write.execute(writeArgs("escape/new.txt", "x")) }
        assertRejected { write.execute(writeArgs("link.txt", "x")) }
        assertRejected { list.execute(pathArgs("escape")) }

        val listed = list.execute(pathArgs("."))
        assertFalse(listed.contains("escape"))
        assertFalse(listed.contains("link.txt"))
        assertEquals("secret", File(outside, "secret.txt").readText())
        assertFalse(File(outside, "new.txt").exists())

        // The workspace root itself must not be a link either.
        val rootLink = File(tempFolder.root, "workspace-link")
        Files.createSymbolicLink(rootLink.toPath(), outside.toPath())
        assertRejected { WorkspaceFiles(rootLink) }
    }

    @Test
    fun appWorkspaceLayoutRejectsLinksAndNonDirectories() = runBlocking {
        val filesDir = tempFolder.newFolder("files-root")
        val workspace = WorkspaceFiles.openAppWorkspace(filesDir)
        assertEquals(File(filesDir, "workspace").canonicalPath, workspace.root.path)
        workspace.writeText("hello.txt", "hi")
        assertEquals("hi", workspace.readText("hello.txt").text)

        val notADirectory = tempFolder.newFolder("files-with-file")
        File(notADirectory, "workspace").writeText("not a directory")
        assertRejected { WorkspaceFiles.openAppWorkspace(notADirectory) }

        val linkedFiles = tempFolder.newFolder("files-with-link")
        val outside = tempFolder.newFolder("outside-target")
        val linkCreated = runCatching {
            Files.createSymbolicLink(File(linkedFiles, "workspace").toPath(), outside.toPath())
        }.isSuccess
        assumeTrue("Symbolic links are not available on this platform", linkCreated)
        assertRejected { WorkspaceFiles.openAppWorkspace(linkedFiles) }
    }

    @Test
    fun readIsBoundedAndBinaryFilesAreNotDecoded() = runBlocking {
        val workspace = newWorkspace()
        val prefix = "path: big.txt\n[truncated at 64 KiB]\n"
        File(workspace.root, "big.txt").writeText("a".repeat(WorkspaceFiles.MAX_READ_BYTES + 100))
        val read = FileReadTool { workspace }

        val output = read.execute(pathArgs("big.txt"))
        assertTrue(output.startsWith(prefix))
        assertEquals(prefix.length + WorkspaceFiles.MAX_READ_BYTES, output.length)

        val small = workspace.readText("big.txt", maxBytes = 16)
        assertTrue(small.truncated)
        assertEquals(16, small.text.length)
        assertEquals(WorkspaceFiles.MAX_READ_BYTES + 100L, small.sizeBytes)

        File(workspace.root, "bin.dat").writeBytes(byteArrayOf(1, 2, 0, 3))
        val binaryError = runCatching { read.execute(pathArgs("bin.dat")) }.exceptionOrNull()
        assertTrue("expected IOException, got $binaryError", binaryError is IOException)
        val binaryPreview = workspace.readText("bin.dat")
        assertTrue(binaryPreview.binary)
        assertFalse(binaryPreview.truncated)
        assertTrue(binaryPreview.text.isEmpty())

        val text = workspace.writeText("small.txt", "ok")
        assertEquals("small.txt", text.relativePath)
        assertEquals("ok", workspace.readText("small.txt").text)
    }

    @Test
    fun writeAndImportLimitsAreEnforced() = runBlocking {
        val workspace = newWorkspace()
        val write = FileWriteTool { workspace }

        val tooLarge = "x".repeat(WorkspaceFiles.MAX_WRITE_BYTES + 1)
        val writeError = runCatching { write.execute(writeArgs("big.txt", tooLarge)) }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $writeError", writeError is IllegalArgumentException)
        assertFalse(File(workspace.root, "big.txt").exists())

        val importError = runCatching {
            workspace.importStream(".", "big.bin", ByteArrayInputStream(ByteArray(11)), maxBytes = 10)
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $importError", importError is IllegalArgumentException)
        assertFalse(File(workspace.root, "big.bin").exists())
        assertTrue(workspace.list(".").entries.none { it.name.startsWith(".dalyoko-") })

        val exact = "x".repeat(WorkspaceFiles.MAX_WRITE_BYTES)
        write.execute(writeArgs("exact.txt", exact))
        assertEquals(WorkspaceFiles.MAX_WRITE_BYTES.toLong(), File(workspace.root, "exact.txt").length())

        val imported = workspace.importStream(
            ".",
            "../../evil.txt",
            ByteArrayInputStream("imported".toByteArray()),
            maxBytes = 1_024,
        )
        assertEquals("evil.txt", imported.name)
        assertEquals("evil.txt", imported.relativePath)
        assertFalse(File(tempFolder.root, "evil.txt").exists())
        assertEquals(8L, imported.sizeBytes)

        val second = workspace.importStream(
            ".",
            "evil.txt",
            ByteArrayInputStream("second".toByteArray()),
            maxBytes = 1_024,
        )
        assertEquals("evil (1).txt", second.name)
        assertEquals("evil (1).txt", second.relativePath)
        assertEquals("imported", File(workspace.root, "evil.txt").readText())
        assertEquals("second", File(workspace.root, "evil (1).txt").readText())

        workspace.writeText("notes/placeholder.txt", "x")
        val subdirectory = workspace.importStream(
            "notes",
            "nested.txt",
            ByteArrayInputStream("n".toByteArray()),
            maxBytes = 1_024,
        )
        assertEquals("notes/nested.txt", subdirectory.relativePath)
    }

    @Test
    fun copyToExportsOnlyWorkspaceFilesWithinLimit() = runBlocking {
        val workspace = newWorkspace()
        workspace.writeText("note.txt", "hello export")

        val output = ByteArrayOutputStream()
        val copied = workspace.copyTo("note.txt", output)
        assertEquals(12L, copied)
        assertEquals("hello export", output.toString())

        val tooSmallLimit = runCatching {
            workspace.copyTo("note.txt", ByteArrayOutputStream(), maxBytes = 4)
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $tooSmallLimit", tooSmallLimit is IllegalArgumentException)

        assertRejected { workspace.copyTo("../outside.txt", ByteArrayOutputStream()) }
    }

    @Test
    fun listSortsDirsFirstAndCapsEntries() {
        val workspace = newWorkspace()
        File(workspace.root, "zzz-dir").mkdirs()
        File(workspace.root, "notes").mkdirs()
        File(workspace.root, "notes").resolve("n.txt").writeText("n")
        File(workspace.root, "A.txt").writeText("a")
        File(workspace.root, "b.txt").writeText("b")

        val listing = workspace.list(".")
        assertEquals(
            listOf("notes", "zzz-dir", "A.txt", "b.txt"),
            listing.entries.map { it.name },
        )
        assertTrue(listing.entries.first().isDirectory)
        assertFalse(listing.entries.last().isDirectory)
        assertFalse(listing.truncated)
        assertEquals(4, listing.totalEntries ?: -1)
        assertEquals("notes/n.txt", workspace.list("notes").entries.single().relativePath)

        val many = newWorkspace("many")
        for (index in 0 until WorkspaceFiles.MAX_LIST_ENTRIES + 5) {
            val name = "f" + index.toString().padStart(3, '0') + ".txt"
            File(many.root, name).writeText("x")
        }
        val capped = many.list(".")
        assertEquals(WorkspaceFiles.MAX_LIST_ENTRIES, capped.entries.size)
        assertTrue(capped.truncated)
        assertEquals(WorkspaceFiles.MAX_LIST_ENTRIES + 5, capped.totalEntries ?: -1)
    }

    @Test
    fun recursiveListingProvidesStablePathsForIndexing() {
        val workspace = newWorkspace()
        workspace.writeText("root.txt", "root")
        workspace.writeText("a/one.txt", "1")
        workspace.writeText("a/b/two.txt", "2")
        workspace.writeText("z/three.txt", "3")

        val files = workspace.listFilesRecursive()
        assertEquals(
            listOf("a/b/two.txt", "a/one.txt", "root.txt", "z/three.txt"),
            files.map { it.relativePath },
        )
        assertTrue(files.none { it.isDirectory })

        val resolved = workspace.resolve(files.first().relativePath)
        assertTrue(resolved.isFile)
        assertTrue(resolved.toPath().startsWith(workspace.root.toPath()))
        assertEquals("a/b/two.txt", workspace.relativePath(resolved))

        assertEquals(
            listOf("root.txt"),
            workspace.listFilesRecursive(maxFiles = 1).map { it.relativePath },
        )
    }

    // ----------------------------------------------------------- terminal defaults

    @Test
    fun terminalIsOffByDefaultAndForLegacyDataUntilExplicitlyEnabled() {
        assertEquals(setOf("terminal_run"), ToolCatalog.defaultDisabledTools)
        assertEquals(setOf("terminal_run"), SettingsStore.DEFAULT_DISABLED_TOOLS)

        // Fresh install and upgraded legacy preference sets never opt in by themselves.
        assertEquals(setOf("terminal_run"), SettingsStore.resolveDisabledTools(null, false))
        assertEquals(setOf("terminal_run"), SettingsStore.resolveDisabledTools(emptySet(), false))
        assertEquals(
            setOf("terminal_run", "web_fetch"),
            SettingsStore.resolveDisabledTools(setOf("web_fetch"), false),
        )
        assertEquals(
            setOf("terminal_run"),
            SettingsStore.resolveDisabledTools(setOf("terminal_run"), false),
        )

        // An explicit enable clears the default; unrelated disabled tools stay disabled.
        assertEquals(emptySet<String>(), SettingsStore.resolveDisabledTools(null, true))
        assertEquals(
            setOf("web_fetch"),
            SettingsStore.resolveDisabledTools(setOf("web_fetch"), true),
        )

        // Enabling terminal removes it from the stored set; other choices are preserved.
        val storedWithWebFetch = setOf("web_fetch")
        val afterEnable = SettingsStore.applyToolEnabled(storedWithWebFetch, "terminal_run", true)
        assertEquals(setOf("web_fetch"), afterEnable)
        assertEquals(setOf("web_fetch"), SettingsStore.resolveDisabledTools(afterEnable, true))

        // Legacy empty set + explicit enable is the real opt-in path.
        val legacyAfterEnable = SettingsStore.applyToolEnabled(emptySet(), "terminal_run", true)
        assertEquals(emptySet<String>(), legacyAfterEnable)
        assertEquals(emptySet<String>(), SettingsStore.resolveDisabledTools(legacyAfterEnable, true))

        // Turning it off again persists the disabled tool.
        val afterDisable = SettingsStore.applyToolEnabled(afterEnable, "terminal_run", false)
        assertEquals(setOf("web_fetch", "terminal_run"), afterDisable)
        assertEquals(
            setOf("web_fetch", "terminal_run"),
            SettingsStore.resolveDisabledTools(afterDisable, false),
        )

        // Toggling unrelated tools never enables a default-disabled tool; the first
        // legacy toggle migrates terminal into the stored set.
        val migrated = SettingsStore.applyToolEnabled(
            SettingsStore.resolveDisabledTools(emptySet(), false),
            "web_fetch",
            false,
        )
        assertEquals(setOf("terminal_run", "web_fetch"), migrated)
        assertEquals(
            setOf("terminal_run", "web_fetch"),
            SettingsStore.resolveDisabledTools(migrated, false),
        )
        assertEquals(
            setOf("web_fetch"),
            SettingsStore.applyToolEnabled(emptySet(), "web_fetch", false),
        )
        assertEquals(
            setOf("terminal_run", "web_fetch"),
            SettingsStore.resolveDisabledTools(setOf("web_fetch"), false),
        )
    }

    @Test
    fun terminalIsExcludedFromEnabledToolsUntilExplicitlyEnabled() {
        val fresh = SettingsStore.resolveDisabledTools(null, false)
        assertTrue(ToolCatalog.enabledTools(fresh).none { it.spec.name == "terminal_run" })
        val freshButOtherToolDisabled = SettingsStore.resolveDisabledTools(setOf("web_fetch"), false)
        assertTrue(
            ToolCatalog.enabledTools(freshButOtherToolDisabled)
                .none { it.spec.name == "terminal_run" },
        )

        val explicitlyEnabled = SettingsStore.resolveDisabledTools(null, true)
        assertTrue(
            ToolCatalog.enabledTools(explicitlyEnabled)
                .any { it.spec.name == "terminal_run" },
        )
    }

    // ----------------------------------------------------------------- terminal

    @Test
    fun terminalRunsCommandAndReportsExitCode() = runBlocking {
        val workspace = newWorkspace()
        val shell = shellArgs()
        assumeTrue("No local shell available for terminal tests", shell != null)
        val tool = TerminalRunTool(
            workspaceProvider = { workspace },
            shell = requireNotNull(shell),
        )

        val output = tool.execute(commandArgs("echo dalyoko-terminal"))
        assertTrue("unexpected output: $output", output.startsWith("exit=0\n"))
        assertTrue("unexpected output: $output", output.contains("dalyoko-terminal"))
        assertFalse(output.contains("timeout="))
    }

    @Test
    fun terminalTimesOutAndKillsLongRunningCommand() = runBlocking {
        val workspace = newWorkspace()
        val shell = shellArgs()
        assumeTrue("No local shell available for terminal tests", shell != null)
        val tool = TerminalRunTool(
            timeoutMillis = 300,
            workspaceProvider = { workspace },
            shell = requireNotNull(shell),
        )

        val started = System.nanoTime()
        val output = tool.execute(commandArgs(slowCommand()))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertTrue("unexpected timeout output: $output", output.startsWith("exit=-1\ntimeout=300ms\n"))
        assertTrue("timeout took ${elapsedMs}ms", elapsedMs < 5_000L)
    }

    @Test
    fun terminalCancellationKillsLongRunningCommand() = runBlocking {
        val workspace = newWorkspace()
        val shell = shellArgs()
        assumeTrue("No local shell available for terminal tests", shell != null)
        val tool = TerminalRunTool(
            timeoutMillis = 4_000,
            workspaceProvider = { workspace },
            shell = requireNotNull(shell),
        )

        val job = launch(Dispatchers.IO) {
            tool.execute(commandArgs(slowCommand()))
        }
        delay(400)
        val started = System.nanoTime()
        job.cancelAndJoin()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertTrue("cancellation took ${elapsedMs}ms", elapsedMs < 3_000L)
    }

    // ------------------------------------------------------------------ web_fetch

    @Test
    fun webFetchFollowsSameOriginRedirect() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/final"),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("final-content"),
            )
            // The mock server runs on 127.0.0.1; only the public-address guard is
            // disabled here so the same-host/same-port redirect policy can be tested.
            val tool = WebFetchTool(permissiveClient(), enforcePublicAddresses = false)

            val output = tool.execute(urlArgs(server.url("/start").toString()))

            assertTrue("unexpected output: $output", output.contains("URL: ${server.url("/final")}"))
            assertTrue("unexpected output: $output", output.contains("final-content"))
            assertTrue("unexpected output: $output", output.contains("Redirects: 1"))
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun webFetchBlocksCrossHostRedirects() = runBlocking {
        val first = MockWebServer()
        val second = MockWebServer()
        first.start()
        second.start()
        try {
            val from = first.url("/start")
            val otherHost = if (from.host.equals("localhost", ignoreCase = true)) {
                "127.0.0.1"
            } else {
                "localhost"
            }
            val target = second.url("/target").newBuilder().host(otherHost).build()
            first.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", target.toString()),
            )
            second.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("must-not-be-fetched"),
            )
            // The mock server runs on 127.0.0.1; only the public-address guard is
            // disabled here so the same-host/same-port redirect policy can be tested.
            val tool = WebFetchTool(permissiveClient(), enforcePublicAddresses = false)

            val error = runCatching { tool.execute(urlArgs(from.toString())) }.exceptionOrNull()

            assertTrue("expected IOException, got $error", error is IOException)
            assertTrue(
                "unexpected message: ${error?.message}",
                error?.message.orEmpty().contains("cross-host"),
            )
            assertEquals(0, second.requestCount)
        } finally {
            first.shutdown()
            second.shutdown()
        }
    }

    @Test
    fun webFetchBlocksSameHostPortChangeRedirect() = runBlocking {
        val first = MockWebServer()
        val second = MockWebServer()
        first.start()
        second.start()
        try {
            val from = first.url("/start")
            val target = second.url("/target")
            assertEquals(from.host, target.host)
            first.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", target.toString()),
            )
            second.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("must-not-be-fetched"),
            )
            // The mock server runs on 127.0.0.1; only the public-address guard is
            // disabled here so the same-host/same-port redirect policy can be tested.
            val tool = WebFetchTool(permissiveClient(), enforcePublicAddresses = false)

            val error = runCatching { tool.execute(urlArgs(from.toString())) }.exceptionOrNull()

            assertTrue("expected IOException, got $error", error is IOException)
            assertTrue(
                "unexpected message: ${error?.message}",
                error?.message.orEmpty().contains("different port"),
            )
            assertEquals(0, second.requestCount)
        } finally {
            first.shutdown()
            second.shutdown()
        }
    }

    @Test
    fun webFetchBlocksLoopbackByDefault() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("local"))
            val tool = WebFetchTool()

            // MockWebServer's URL uses the IP literal 127.0.0.1, which OkHttp does not
            // resolve through Dns; the explicit address check must block it too.
            val literalError = runCatching {
                tool.execute(urlArgs(server.url("/").toString()))
            }.exceptionOrNull()
            assertTrue("expected IOException for IP literal, got $literalError", literalError is IOException)

            val hostnameError = runCatching {
                tool.execute(urlArgs("http://localhost:${server.port}/"))
            }.exceptionOrNull()
            assertTrue("expected IOException for hostname, got $hostnameError", hostnameError is IOException)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------------------------------------------- helpers

    private suspend fun assertRejected(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue(
            "Expected an IllegalArgumentException (workspace rejection), but got $error",
            error is IllegalArgumentException,
        )
    }

    private fun permissiveClient(): OkHttpClient = OkHttpClient.Builder()
        .dns(Dns.SYSTEM)
        .build()

    private fun shellArgs(): List<String>? {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return if (os.contains("win")) {
            val comspec = System.getenv("ComSpec") ?: "C:\\Windows\\System32\\cmd.exe"
            if (File(comspec).isFile) listOf(comspec, "/c") else null
        } else {
            listOf("/bin/sh", "/usr/bin/sh")
                .firstOrNull { File(it).isFile }
                ?.let { listOf(it, "-c") }
        }
    }

    private fun slowCommand(): String {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return if (os.contains("win")) "ping -n 8 127.0.0.1" else "sleep 8"
    }

    private fun pathArgs(path: String): String = """{"path":${jsonString(path)}}"""

    private fun writeArgs(path: String, content: String): String =
        """{"path":${jsonString(path)},"content":${jsonString(content)}}"""

    private fun commandArgs(command: String): String =
        """{"command":${jsonString(command)}}"""

    private fun urlArgs(url: String): String = """{"url":${jsonString(url)}}"""

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (character in value) {
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(character)
            }
        }
        append('"')
    }
}

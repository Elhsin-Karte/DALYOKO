package com.example.dalyoko.harness

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.backup.WorkspaceBackupEngine
import com.example.dalyoko.data.backup.WorkspaceFileEntry
import com.example.dalyoko.data.document.PdfExporter
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgW4SeamGreenTest {

    @Test
    fun workspaceRestoreIntoExistingEmptyDirSucceedsAndNormalNoteReadWorks() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = File(context.filesDir, "agw4_seam_ws_" + UUID.randomUUID()).apply { mkdirs() }
        try {
            val data = "hello-seam-workspace".toByteArray(Charsets.UTF_8)
            val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(java.util.Locale.US, it) }
            val zipFile = File(root, "ws.zip")
            ZipOutputStream(zipFile.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("files/sub/a.txt"))
                zos.write(data)
                zos.closeEntry()
            }
            val target = File(root, "restore-target").apply { mkdirs() }
            val res = WorkspaceBackupEngine.restoreEntriesFromZipToEmptyDir(
                zipFile = zipFile,
                entries = listOf(WorkspaceFileEntry(path = "sub/a.txt", size = data.size.toLong(), sha256 = sha)),
                prefix = "files/",
                targetDir = target,
            )
            assertTrue("空目标目录恢复应成功：${res.reason}", res.ok)
            assertEquals("hello-seam-workspace", File(target, "sub/a.txt").readText())

            val memoDir = File(root, "memos").apply { mkdirs() }
            val note = File(memoDir, "normal.txt").apply { writeText("普通备忘录正文") }
            val bridge = DeviceBridge(context, launcher = { _ -> }, memoDirProvider = { memoDir })
            assertEquals("普通备忘录正文", bridge.readLocalNoteText(note.absolutePath))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deviceBridgeOpenAppAcceptsUppercaseHttpSchemeViaLauncherSeam() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val memoDir = File(context.filesDir, "agw4_seam_m_" + UUID.randomUUID()).apply { mkdirs() }
        val launched = mutableListOf<Intent>()
        val bridge = object : DeviceBridge(
            context = context,
            launcher = { intent -> launched += intent },
            canResolve = { true },
            memoDirProvider = { memoDir },
        ) {
            override suspend fun resolvePackage(query: String): ResolvedAppInfo? =
                ResolvedAppInfo("测试应用", "com.example.testapp", Intent("dummy"))
        }
        try {
            val out = bridge.openApp("测试应用", "HTTPS://example.com/path")
            assertTrue("大写 HTTPS scheme 应走链接直达分支：$out", out.contains("打开链接"))
            assertTrue("launcher seam 应被调用且未外跳真实应用", launched.isNotEmpty())
            assertTrue(launched.first().data.toString().startsWith("HTTPS://", ignoreCase = true))
        } finally {
            memoDir.deleteRecursively()
        }
    }

    @Test
    fun normalMarkdownWithTableAndMathExportsPdfWithoutErrors() {
        val md = "# 标题\n\n正文\n\n| A | B | C |\n| --- | --- | --- |\n| 1 | 2 | 3 |\n\n公式 \$x^2\$ 结束\n"
        val out = ByteArrayOutputStream()
        PdfExporter.exportMarkdownToPdf(md, "测试", out)
        val bytes = out.toByteArray()
        assertTrue(bytes.size > 800)
        assertEquals("%PDF-", String(bytes, 0, 5, Charsets.US_ASCII))
    }
}

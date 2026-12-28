package com.example.dalyoko.harness

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.AttemptResult
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.FileOperationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.ui.chat.AttachmentThumbnailCache
import com.example.dalyoko.ui.chat.ImageLoadState
import com.example.dalyoko.data.document.PdfPageTool
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Memory bound & performance regression tests for App runtime RAM optimizations and safe user-confirmed maintenance. */
@RunWith(AndroidJUnit4::class)
class V82MemoryAndPerfOptimizationInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun reportPerf(json: String) {
        val b = Bundle()
        b.putString("perf", json)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, b)
    }

    private fun makePngFile(file: File, w: Int, h: Int, color: Int) {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(color)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    private fun makePdf(file: File, pages: Int, label: String) {
        val doc = PdfDocument()
        repeat(pages) { i ->
            val page = doc.startPage(PdfDocument.PageInfo.Builder(400, 560, i + 1).create())
            page.canvas.drawColor(Color.WHITE)
            page.canvas.drawText("$label page ${i + 1}", 24f, 80f, Paint().apply { textSize = 18f })
            doc.finishPage(page)
        }
        FileOutputStream(file).use { doc.writeTo(it) }
        doc.close()
    }

    @Test
    fun attachmentThumbnailDownsampledTo512AndBoundedLruCache(): Unit = runBlocking {
        val dir = File(context.cacheDir, "thumb-mem-${UUID.randomUUID()}").apply { mkdirs() }
        AttachmentThumbnailCache.clearCache()
        try {
            val f = File(dir, "big-photo.png")
            makePngFile(f, 2400, 1800, 0xFF336699.toInt())
            val s1 = AttachmentThumbnailCache.loadThumbnail(f.absolutePath, 512)
            assertTrue(s1 is ImageLoadState.Loaded)
            val b1 = (s1 as ImageLoadState.Loaded).bitmap
            assertTrue("缩略图最长边必须 <= 512px（原来 1024px 单张可达 4MB）", maxOf(b1.width, b1.height) <= 512)
            assertTrue("单张缩略图内存预算必须 <= 1 MiB", b1.width * b1.height * 4 <= 1024 * 1024)
            assertTrue(AttachmentThumbnailCache.cacheSizeBytes() <= AttachmentThumbnailCache.maxCacheBytes())

            val hitsBefore = AttachmentThumbnailCache.hitsCount()
            val s2 = AttachmentThumbnailCache.loadThumbnail(f.absolutePath, 512) as ImageLoadState.Loaded
            assertEquals("第二次加载必须命中缓存", hitsBefore + 1, AttachmentThumbnailCache.hitsCount())
            assertSame("命中缓存必须返回同一 ImageBitmap 实例而不重新解码", b1, s2.bitmap)

            // Flood cache with 30 distinct thumbnails -> byte-weighted LRU must never exceed 8 MiB cap.
            for (i in 1..30) {
                val fi = File(dir, "p$i.png")
                makePngFile(fi, 900, 900, (0xFF000000.toInt() or (i * 997 and 0xFFFFFF)))
                AttachmentThumbnailCache.loadThumbnail(fi.absolutePath, 512)
                assertTrue("任意时刻缓存像素字节都不得超过 8 MiB 上限", AttachmentThumbnailCache.cacheSizeBytes() <= AttachmentThumbnailCache.maxCacheBytes())
            }
        } finally {
            AttachmentThumbnailCache.clearCache()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pdfThumbnailCacheReusesBitmapsAndInvalidatesOnFileChange(): Unit = runBlocking {
        val dir = File(context.cacheDir, "pdf-thumb-${UUID.randomUUID()}").apply { mkdirs() }
        val f = File(dir, "sample.pdf")
        PdfPageTool.clearThumbnailCache()
        try {
            makePdf(f, 3, "v1")
            val t0 = System.currentTimeMillis()
            val b1 = PdfPageTool.renderThumbnail(f, 0, 260)
            val firstRenderMs = System.currentTimeMillis() - t0
            val b2 = PdfPageTool.renderThumbnail(f, 0, 260)
            assertTrue("缓存命中应直接复用已编码页面字节而不重渲 PDF，像素必须完全一致", b1.sameAs(b2))
            val tHit = System.currentTimeMillis()
            repeat(50) { PdfPageTool.renderThumbnail(f, 0, 260) }
            val fiftyHitsMs = System.currentTimeMillis() - tHit
            assertTrue("50 次缓存命中耗时 ($fiftyHitsMs ms) 应远小于一次真实渲染 ($firstRenderMs ms) 的 20 倍", fiftyHitsMs < (firstRenderMs * 20 + 50))
            assertTrue(PdfPageTool.thumbnailCacheBytes() <= 6 * 1024 * 1024)

            // Callers own returned Bitmap and may recycle() it (historical contract, e.g. DocumentEngineInstrumentedTest):
            // recycling caller's bitmap must NEVER poison the cache or break LruCache sizeOf accounting.
            b2.recycle()
            val afterRecycle = PdfPageTool.renderThumbnail(f, 0, 260)
            assertTrue("调用方回收自己的 Bitmap 后，后续缓存命中仍须返回未回收的有效副本", !afterRecycle.isRecycled && b1.sameAs(afterRecycle))
            PdfPageTool.clearThumbnailCache()
            assertTrue(PdfPageTool.thumbnailCacheBytes() == 0)

            // Reorder scenario: render other pages then page 0 again -> cached, still valid.
            PdfPageTool.renderThumbnail(f, 1, 260)
            PdfPageTool.renderThumbnail(f, 2, 260)
            val b3 = PdfPageTool.renderThumbnail(f, 0, 260)
            assertTrue(!b3.isRecycled && b1.sameAs(b3))

            // Overwrite PDF file -> cache key (size/mtime) changes, new render produced and bound respected.
            Thread.sleep(20)
            makePdf(f, 3, "v2-updated-content-longer")
            val bNew = PdfPageTool.renderThumbnail(f, 0, 260)
            assertTrue("文件变更后返回的仍应是全新未回收位图", !bNew.isRecycled && bNew.width == 260)
            assertNotSame("文件变更后旧缓存不得误用", b1, bNew)
            assertTrue(PdfPageTool.thumbnailCacheBytes() <= 6 * 1024 * 1024)
            reportPerf("""{"metric":"pdfThumbCache","firstRenderMs":$firstRenderMs,"fiftyCacheHitsMs":$fiftyHitsMs}""")
        } finally {
            PdfPageTool.clearThumbnailCache()
            dir.deleteRecursively()
        }
    }

    @Test
    fun filesGrepGlobPrecompiledMatchesExactSetAndBenchmarks(): Unit = runBlocking {
        val ws = WorkspaceFiles(File(context.cacheDir, "grep-glob-${UUID.randomUUID()}").apply { mkdirs() })
        try {
            val expectedRel = mutableSetOf<String>()
            for (i in 0 until 500) {
                val sub = "src/pkg${i % 10}"
                val ext = if (i % 2 == 0) "kt" else "md"
                val rel = "$sub/file$i.$ext"
                val hit = if (ext == "kt" && i % 4 == 0) "CatalystKeywordZQX here" else "普通正文内容"
                ws.restoreBytes(rel, ("$hit\n第二行\n").toByteArray())
                if (ext == "kt" && i % 4 == 0) expectedRel += rel
            }
            val grep = FileGrepTool { ws }
            val times = ArrayList<Long>()
            val gotPaths = mutableSetOf<String>()
            var offset = 0
            var skippedSum = 0
            var guard = 0
            while (true) {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val out = grep.execute("""{"query":"CatalystKeywordZQX","path":"src","glob":"**/*.kt","limit":100,"offset":$offset}""")
                times.add(android.os.SystemClock.elapsedRealtime() - t0)
                val obj = kotlinx.serialization.json.Json.parseToJsonElement(out).jsonObject
                for (m in obj["matches"]!!.jsonArray) gotPaths += m.jsonObject["path"]!!.jsonPrimitive.content
                skippedSum += obj["skippedFiles"]!!.jsonPrimitive.content.toInt()
                val next = obj["nextOffset"]
                if (next == null || next is kotlinx.serialization.json.JsonNull) break
                offset = next.jsonPrimitive.content.toInt()
                guard++
                assertTrue("分页必须前进且有限", guard < 20)
            }
            assertEquals("glob 预编译后全部分页命中文件集合必须与预期 100% 一致", expectedRel, gotPaths)
            assertEquals(0, skippedSum)
            val avg = times.average()
            reportPerf("""{"metric":"filesGrep500FilesGlobAvgMs","avgMs":$avg,"hits":${gotPaths.size}}""")
            assertTrue("500 文件 glob 检索平均耗时 $avg ms 应在合理范围", avg < 3000.0)
        } finally {
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun confirmedMaintenanceProtectsActiveBudgetAndDoesNotTouchFileBytes(): Unit = runBlocking {
        coroutineScope {
            val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            val container = AppContainer(context, db)
            val wsDir = File(context.cacheDir, "maint-ws-${UUID.randomUUID()}").apply { mkdirs() }
            val ws = WorkspaceFiles(wsDir)
            val entered = CompletableDeferred<String>()
            val release = CompletableDeferred<Unit>()
            try {
                container.recovered.await()
                // Seed original conversation & run for file_operations FK.
                db.conversationDao().insert(ConversationEntity("mc", "自检维护会话", "m-c", "deepseek-flash", 1L, 1L))
                db.messageDao().insert(MessageEntity("m-c", "mc", null, MessageRoles.USER, "初始", model = "deepseek-flash", createdAt = 1L))
                db.agentRunDao().insert(
                    com.example.dalyoko.data.local.AgentRunEntity(
                        id = "run-maint", conversationId = "mc", userMessageId = "m-c",
                        status = "COMPLETED", modelId = "deepseek-flash", startedAt = 1L, finishedAt = 2L,
                    ),
                )
                // Seed pool + stale RESERVED budget ledger entry via ContentValues (FK to pool satisfied).
                db.budgetDao().insertPoolIgnore(com.example.dalyoko.data.local.BudgetPoolEntity("pool-maint", 10_000_000L, 40, 1L, 1L))
                val cv = ContentValues().apply {
                    put("attemptId", "stale-budget-hold-1")
                    put("poolKey", "pool-maint")
                    put("settlementState", "RESERVED")
                }
                db.openHelper.readableDatabase.query("PRAGMA table_info(usage_ledger_entries)").use { c ->
                    val ni = c.getColumnIndexOrThrow("name")
                    val ti = c.getColumnIndexOrThrow("type")
                    val nn = c.getColumnIndexOrThrow("notnull")
                    while (c.moveToNext()) {
                        val col = c.getString(ni)
                        if (cv.containsKey(col) || c.getInt(nn) == 0) continue
                        val t = (c.getString(ti) ?: "").uppercase()
                        when {
                            "INT" in t -> cv.put(col, 1L)
                            "REAL" in t -> cv.put(col, 1.0)
                            "BLOB" in t -> cv.put(col, byteArrayOf(1))
                            else -> cv.put(col, "s")
                        }
                    }
                }
                assertTrue(db.openHelper.writableDatabase.insert("usage_ledger_entries", SQLiteDatabase.CONFLICT_REPLACE, cv) != -1L)

                // Also start a REAL in-flight request via container.budgetGate (protected by activePermits).
                val gate = container.budgetGate
                val activeJob = async {
                    runCatching {
                        gate.withAttempt(
                            baseUrl = "https://api.deepseek.com/", host = "api.deepseek.com", providerType = "DEEPSEEK",
                            model = "deepseek-flash", messages = listOf(AgentMessage(AgentRole.USER, "预算测试")), tools = emptyList(),
                            defaultMaxTokens = 128,
                        ) { p ->
                            entered.complete(p.attemptId)
                            release.await()
                            AttemptResult("ok", """{"prompt_tokens":5,"completion_tokens":2}""")
                        }
                    }
                }
                val activeAttemptId = withTimeout(5_000) { entered.await() }

                // Seed unsettled file_operation row whose actual file already has expected bytes (crash between write & commit).
                val finalBytes = "用户工作区真实内容不能变".toByteArray()
                ws.restoreBytes("note.txt", finalBytes)
                val postHash = sha(finalBytes)
                db.fileOperationDao().insertIgnore(
                    FileOperationEntity(
                        id = "op-prep-1", runId = "run-maint", conversationId = "mc",
                        workspaceKey = ws.root.canonicalPath, relativePath = "note.txt", toolName = "files_write",
                        existedBefore = true, preHash = sha("旧".toByteArray()), expectedPostHash = postHash,
                        actualPostHash = null, commitState = "PREPARED", createdAt = 1L, updatedAt = 1L, snapshotId = null,
                    ),
                )

                val (movedBudget, reconciledOps) = performConfirmedMaintenance(container.database, gate)
                assertTrue("应至少把 1 条非在飞死预留转 PENDING_REVIEW", movedBudget >= 1)
                assertTrue("应至少对账 1 条文件写操作", reconciledOps >= 1)

                assertEquals("非在飞死预留必须转 PENDING_REVIEW（保留预算占用，不清零）",
                    com.example.dalyoko.data.budget.SettlementStates.PENDING_REVIEW,
                    db.budgetDao().getEntry("stale-budget-hold-1")!!.settlementState)
                assertEquals("在 activePermits 中的真实在飞预留绝不能被回收触碰",
                    com.example.dalyoko.data.budget.SettlementStates.RESERVED,
                    db.budgetDao().getEntry(activeAttemptId)!!.settlementState)
                assertEquals("文件操作已写完成应按哈希对账为 COMMITTED", "COMMITTED", db.fileOperationDao().get("op-prep-1")!!.commitState)
                assertTrue("对账绝不能改写用户工作区文件内容", finalBytes.contentEquals(ws.readBytesIfExists("note.txt")!!))

                release.complete(Unit)
                activeJob.await()
            } finally {
                container.appScope.cancel()
                db.close()
                wsDir.deleteRecursively()
            }
        }
    }
}

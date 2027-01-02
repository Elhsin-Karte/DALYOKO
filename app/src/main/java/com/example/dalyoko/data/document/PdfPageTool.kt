package com.example.dalyoko.data.document

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

object PdfPageTool {
    const val MAX_PDF_PAGES = 500

    data class PdfPageRef(val sourceKey: String, val pageIndex: Int)

    data class PdfSourceMeta(
        val key: String,
        val file: File,
        val pageCount: Int,
        val pageWidths: List<Int>,
        val pageHeights: List<Int>,
    )

    fun inspectPdf(file: File, key: String = file.absolutePath): PdfSourceMeta {
        if (!file.isFile || file.length() == 0L) throw IllegalArgumentException("PDF 文件不存在或为空")
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        var renderer: PdfRenderer? = null
        try {
            renderer = PdfRenderer(pfd)
            val count = renderer.pageCount
            if (count <= 0) throw IllegalArgumentException("PDF 没有可读取的页面")
            if (count > MAX_PDF_PAGES) throw IllegalArgumentException("PDF 页数过多（$count 页，上限 $MAX_PDF_PAGES 页）")
            val widths = ArrayList<Int>(count)
            val heights = ArrayList<Int>(count)
            for (i in 0 until count) {
                val page = renderer.openPage(i)
                try {
                    widths += page.width
                    heights += page.height
                } finally {
                    page.close()
                }
            }
            return PdfSourceMeta(key, file, count, widths, heights)
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("无法读取 PDF（文件可能已加密或已损坏）：${e.message ?: "未知错误"}")
        } finally {
            runCatching { renderer?.close() }
            runCatching { pfd.close() }
        }
    }

    private const val THUMB_CACHE_MAX_BYTES = 6 * 1024 * 1024
    // Cache immutable PNG bytes, NEVER caller-owned Bitmaps: renderThumbnail's contract returns a fresh caller-owned
    // Bitmap that callers may recycle() (e.g. DocumentEngineInstrumentedTest). Sharing a cached mutable Bitmap instance
    // corrupts both LruCache.sizeOf accounting (byteCount drops after recycle) and other callers' renders.
    private val thumbnailCache = object : android.util.LruCache<String, ByteArray>(THUMB_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    fun thumbnailCacheBytes(): Int = thumbnailCache.size()
    fun clearThumbnailCache() = thumbnailCache.evictAll()

    fun renderThumbnail(file: File, pageIndex: Int, targetWidthPx: Int = 320): Bitmap {
        val key = "${file.canonicalPath}|${file.length()}|${file.lastModified()}|$pageIndex|$targetWidthPx"
        thumbnailCache.get(key)?.let { pngBytes ->
            BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)?.let { decoded ->
                return decoded
            }
        }
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        var renderer: PdfRenderer? = null
        var page: PdfRenderer.Page? = null
        try {
            renderer = PdfRenderer(pfd)
            page = renderer.openPage(pageIndex)
            val scale = targetWidthPx.toFloat() / page.width.toFloat()
            val w = targetWidthPx
            val h = (page.height * scale).roundToInt().coerceIn(1, 4000)
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).drawColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val png = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 90, png)) {
                thumbnailCache.put(key, png.toByteArray())
            }
            return bitmap
        } finally {
            runCatching { page?.close() }
            runCatching { renderer?.close() }
            runCatching { pfd.close() }
        }
    }

    fun computeExportScale(wPt: Int, hPt: Int): Float {
        val maxPixels = 12_000_000.0
        val w = wPt.coerceAtLeast(1).toDouble()
        val h = hPt.coerceAtLeast(1).toDouble()
        return min(2f, sqrt(maxPixels / (w * h)).toFloat()).coerceAtLeast(0.01f)
    }

    fun exportPagesInOrder(pages: List<PdfPageRef>, sourceFiles: Map<String, File>, output: OutputStream) {
        if (pages.isEmpty()) throw IllegalArgumentException("PDF 页列表为空，至少保留一页才能导出")
        val pdf = PdfDocument()
        var openKey: String? = null
        var openRenderer: PdfRenderer? = null
        var openPfd: ParcelFileDescriptor? = null
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        fun closeOpen() {
            runCatching { openRenderer?.close() }
            runCatching { openPfd?.close() }
            openRenderer = null
            openPfd = null
            openKey = null
        }

        try {
            pages.forEachIndexed { idx, ref ->
                if (ref.sourceKey != openKey) {
                    closeOpen()
                    val srcFile = sourceFiles[ref.sourceKey]
                        ?: throw IllegalArgumentException("找不到来源 PDF 文件：${ref.sourceKey}")
                    val pfd = ParcelFileDescriptor.open(srcFile, ParcelFileDescriptor.MODE_READ_ONLY)
                    try {
                        val r = PdfRenderer(pfd)
                        openPfd = pfd
                        openRenderer = r
                        openKey = ref.sourceKey
                    } catch (e: Exception) {
                        runCatching { pfd.close() }
                        throw IllegalArgumentException("无法打开来源 PDF：${e.message ?: "文件已损坏或加密"}")
                    }
                }
                val renderer = openRenderer ?: throw IllegalStateException("PDF 渲染器未初始化")
                if (ref.pageIndex !in 0 until renderer.pageCount) throw IllegalArgumentException("页码越界：${ref.pageIndex + 1}")
                val srcPage = renderer.openPage(ref.pageIndex)
                try {
                    val wPt = srcPage.width
                    val hPt = srcPage.height
                    val scale = computeExportScale(wPt, hPt)
                    val bmpW = (wPt * scale).roundToInt().coerceAtLeast(1)
                    val bmpH = (hPt * scale).roundToInt().coerceAtLeast(1)
                    val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                    try {
                        Canvas(bitmap).drawColor(Color.WHITE)
                        srcPage.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        val info = PdfDocument.PageInfo.Builder(wPt, hPt, idx + 1).create()
                        val pdfPage = pdf.startPage(info)
                        try {
                            pdfPage.canvas.drawBitmap(bitmap, null, Rect(0, 0, wPt, hPt), paint)
                        } finally {
                            pdf.finishPage(pdfPage)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                } finally {
                    srcPage.close()
                }
            }
            pdf.writeTo(output)
            output.flush()
        } finally {
            closeOpen()
            pdf.close()
        }
    }
}

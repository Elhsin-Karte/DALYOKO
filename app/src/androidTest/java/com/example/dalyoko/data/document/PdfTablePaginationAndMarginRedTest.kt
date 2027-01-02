package com.example.dalyoko.data.document

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfTablePaginationAndMarginRedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private data class PageStats(
        val pageW: Int,
        val pageH: Int,
        val headerFillPixels: Int,
        val quoteFillMaxXPoints: Float,
        val bottomBandNonWhitePixels: Int,
        val totalNonWhitePixels: Int,
    )

    private fun exportAndInspect(md: String): Pair<Int, List<PageStats>> {
        val out = ByteArrayOutputStream()
        PdfExporter.exportMarkdownToPdf(md, "C11测试", out)
        val bytes = out.toByteArray()
        assertTrue("PDF header must be valid", String(bytes, 0, 5, Charsets.US_ASCII) == "%PDF-")
        val f = File(context.cacheDir, "c11-pdf-${UUID.randomUUID()}.pdf").apply { writeBytes(bytes) }
        val stats = ArrayList<PageStats>()
        try {
            ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val count = renderer.pageCount
                    for (i in 0 until count) {
                        renderer.openPage(i).use { page ->
                            val bmp = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                            try {
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                var headerPx = 0
                                var quoteMaxX = -1
                                var bandNonWhite = 0
                                var nonWhite = 0
                                val headerColor = 0xFFF2F4F7.toInt()
                                val quoteColor = 0xFFF6F7F9.toInt()
                                for (y in 0 until bmp.height) {
                                    val yPoints = y * 842f / bmp.height
                                    val inBand = yPoints >= 789.5f && yPoints <= 803.5f
                                    for (x in 0 until bmp.width) {
                                        val px = bmp.getPixel(x, y)
                                        if (px != Color.WHITE) {
                                            nonWhite++
                                            if (inBand) {
                                                val xPoints = x * 595f / bmp.width
                                                if (xPoints >= 47.5f && xPoints <= 546.5f) bandNonWhite++
                                            }
                                        }
                                        if (px == headerColor) headerPx++
                                        if (px == quoteColor) {
                                            val xPoints = x * 595f / bmp.width
                                            if (xPoints > quoteMaxX) quoteMaxX = xPoints.toInt()
                                        }
                                    }
                                }
                                stats += PageStats(bmp.width, bmp.height, headerPx, quoteMaxX.toFloat(), bandNonWhite, nonWhite)
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }
                    return count to stats
                }
            }
        } finally {
            f.delete()
        }
    }

    @Test
    fun c11MultiPageTableRepeatsHeaderOnEveryTablePage() {
        val sb = StringBuilder("| 列甲 | 列乙 | 列丙 |\n| --- | --- | --- |\n")
        for (i in 1..80) {
            sb.append("| 第").append(i).append("行甲内容 | 第").append(i).append("行乙内容 | 第").append(i).append("行丙内容 |\n")
        }
        val (pageCount, pages) = exportAndInspect(sb.toString())
        val headerPages = pages.count { it.headerFillPixels > 50 }
        assertTrue("multi-row table must span at least 3 pages, got $pageCount", pageCount >= 3)
        assertTrue(
            "table header fill (#F2F4F7) must repeat on every table page (pages with header=$headerPages, total pages=$pageCount)",
            headerPages >= pageCount - 1 && headerPages >= 3,
        )
    }

    @Test
    fun c11OversizedTableRowNeverDrawsIntoBottomMarginBand() {
        val longCell = "化".repeat(600)
        val md = "| A1 | A2 | A3 | A4 | A5 | A6 | A7 | A8 |\n" +
            "| --- | --- | --- | --- | --- | --- | --- | --- |\n" +
            "| $longCell | 短 | 短 | 短 | 短 | 短 | 短 | 短 |\n"
        val (pageCount, pages) = exportAndInspect(md)
        assertTrue("pages must render content", pages.all { it.totalNonWhitePixels > 100 })
        for ((idx, p) in pages.withIndex()) {
            assertEquals(
                "page ${idx + 1} must have zero content/borders in bottom margin band y=[789.5,803.5] (bottom margin ends at 786)",
                0,
                p.bottomBandNonWhitePixels,
            )
        }
        assertTrue("tall cell must flow onto multiple pages rather than clipping off-page", pageCount >= 2)
    }

    @Test
    fun c11QuoteBackgroundAndLayoutStayInsideRightMargin() {
        val md = "> " + "引用文字内容用来测试右边距边界是否对齐。".repeat(12)
        val (pageCount, pages) = exportAndInspect(md)
        assertTrue(pageCount >= 1)
        val maxQuoteX = pages.maxOf { it.quoteFillMaxXPoints }
        assertTrue("quote background (#F6F7F9) must be drawn on the page", maxQuoteX > 0f)
        assertTrue(
            "quote background must not protrude past right margin x=547 (got maxX=$maxQuoteX)",
            maxQuoteX <= 548.5f,
        )
    }

    @Test
    fun c11SinglePageShortTablePositiveControl() {
        val md = "# 小标题\n\n| 名称 | 数值 |\n| --- | --- |\n| 甲 | 1 |\n| 乙 | 2 |\n"
        val (pageCount, pages) = exportAndInspect(md)
        assertEquals(1, pageCount)
        assertTrue(pages.single().headerFillPixels > 50)
        assertEquals(0, pages.single().bottomBandNonWhitePixels)
    }
}

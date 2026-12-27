package com.example.dalyoko.data.document

import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentEngineInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun docxCodecRoundTripsOnAndroidXmlParser() {
        val md = "# 工作汇报\n\n重点 **加粗** 与 *斜体*。\n\n- 事项甲\n- 事项乙\n\n| 名称 | 值 |\n| --- | --- |\n| A | 10 |\n\n[参考](https://example.com)"
        val out = ByteArrayOutputStream()
        DocxCodec.markdownToDocx(md, out)
        val readBack = DocxCodec.readToMarkdown(ByteArrayInputStream(out.toByteArray()))
        assertTrue("expected heading in $readBack", readBack.contains("# 工作汇报"))
        assertTrue("expected bold in $readBack", readBack.contains("**加粗**"))
        assertTrue("expected link in $readBack", readBack.contains("[参考](https://example.com)"))
    }

    @Test
    fun markdownExportsMultiPagePdfWithChineseTableAndCodeReadableByPdfRenderer() {
        val md = buildString {
            appendLine("# 中文长文档排版测试")
            appendLine()
            repeat(90) { i ->
                appendLine("第 $i 段：DALЁKO 纯 Kotlin PDF 导出支持 **加粗**、`code` 与普通中文段落自动分页，公式 \$E=mc^2\$ 以文本显示。")
                appendLine()
            }
            appendLine("| 列一 | 列二 |")
            appendLine("| --- | --- |")
            appendLine("| 甲 | 1 |")
        }
        val out = ByteArrayOutputStream()
        PdfExporter.exportMarkdownToPdf(md, "测试标题", out)
        val bytes = out.toByteArray()
        assertTrue(bytes.size > 3000)
        assertEquals("%PDF-", String(bytes.copyOfRange(0, 5), Charsets.US_ASCII))

        val f = File(context.cacheDir, "test-pdf-${UUID.randomUUID()}.pdf").apply { writeBytes(bytes) }
        try {
            val meta = PdfPageTool.inspectPdf(f)
            assertTrue("expected multi-page PDF, got ${meta.pageCount}", meta.pageCount >= 3)
            assertEquals(595, meta.pageWidths[0])
            assertEquals(842, meta.pageHeights[0])

            val thumb = PdfPageTool.renderThumbnail(f, 0, 300)
            assertEquals(300, thumb.width)
            assertTrue(thumb.height > 400)
            thumb.recycle()
        } finally {
            f.delete()
        }
    }

    @Test
    fun pdfPageDeleteReorderAndMergeExportsExpectedPagesInOrder() {
        val f1 = File(context.cacheDir, "src1-${UUID.randomUUID()}.pdf")
        val f2 = File(context.cacheDir, "src2-${UUID.randomUUID()}.pdf")
        val out = File(context.cacheDir, "merged-${UUID.randomUUID()}.pdf")
        try {
            PdfExporter.exportMarkdownToPdf(
                "# 第一文件第一页\n\n正文\n\n" + (1..40).joinToString("\n\n") { "填充段落 $it 用来跨页验证页面数量与重排顺序" },
                "src1",
                f1.outputStream(),
            )
            PdfExporter.exportMarkdownToPdf("# 第二文件标题页\n\n简短一页", "src2", f2.outputStream())
            val meta1 = PdfPageTool.inspectPdf(f1, "s1")
            val meta2 = PdfPageTool.inspectPdf(f2, "s2")
            assertTrue(meta1.pageCount >= 2)
            assertEquals(1, meta2.pageCount)

            val selected = listOf(
                PdfPageTool.PdfPageRef("s2", 0),
                PdfPageTool.PdfPageRef("s1", meta1.pageCount - 1),
                PdfPageTool.PdfPageRef("s1", 0),
            )
            val bytes = ByteArrayOutputStream()
            PdfPageTool.exportPagesInOrder(selected, mapOf("s1" to f1, "s2" to f2), bytes)
            out.writeBytes(bytes.toByteArray())

            val mergedMeta = PdfPageTool.inspectPdf(out)
            assertEquals(3, mergedMeta.pageCount)
            assertEquals(595, mergedMeta.pageWidths[0])
            assertEquals(842, mergedMeta.pageHeights[2])

            val pfd = ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY)
            PdfRenderer(pfd).use { r ->
                val page = r.openPage(0)
                try {
                    val bmp = android.graphics.Bitmap.createBitmap(page.width, page.height, android.graphics.Bitmap.Config.ARGB_8888)
                    android.graphics.Canvas(bmp).drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    var nonWhite = 0
                    for (y in 0 until bmp.height step 8) {
                        for (x in 0 until bmp.width step 8) {
                            if (bmp.getPixel(x, y) != Color.WHITE) nonWhite++
                        }
                    }
                    assertTrue("expected non-white rendered content on exported page", nonWhite > 20)
                    bmp.recycle()
                } finally {
                    page.close()
                }
            }
            assertTrue(out.length() > 1000)
        } finally {
            f1.delete()
            f2.delete()
            out.delete()
        }
    }
}

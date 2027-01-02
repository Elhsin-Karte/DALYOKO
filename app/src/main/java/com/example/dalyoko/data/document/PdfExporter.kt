package com.example.dalyoko.data.document

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import com.example.dalyoko.ui.markdown.MarkdownBlock
import com.example.dalyoko.ui.markdown.MarkdownCodeBlock
import com.example.dalyoko.ui.markdown.MarkdownDivider
import com.example.dalyoko.ui.markdown.MarkdownHeading
import com.example.dalyoko.ui.markdown.MarkdownInline
import com.example.dalyoko.ui.markdown.MarkdownInlineCode
import com.example.dalyoko.ui.markdown.MarkdownInlineMath
import com.example.dalyoko.ui.markdown.MarkdownLink
import com.example.dalyoko.ui.markdown.MarkdownList
import com.example.dalyoko.ui.markdown.MarkdownMathBlock
import com.example.dalyoko.ui.markdown.MarkdownParagraph
import com.example.dalyoko.ui.markdown.MarkdownPlainText
import com.example.dalyoko.ui.markdown.MarkdownQuote
import com.example.dalyoko.ui.markdown.MarkdownTable
import com.example.dalyoko.ui.markdown.parseMarkdown
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.min

object PdfExporter {
    private const val PAGE_W = 595
    private const val PAGE_H = 842
    private const val M_LEFT = 48f
    private const val M_RIGHT = 48f
    private const val M_TOP = 56f
    private const val M_BOTTOM = 56f
    private const val CONTENT_W = (PAGE_W - M_LEFT - M_RIGHT).toInt()

    private sealed class FlowItem(
        open val spaceBefore: Float,
        open val spaceAfter: Float,
        open val keepWithNext: Boolean = false,
    ) {
        data class TextFlow(
            val layout: StaticLayout,
            val leftPad: Float = 0f,
            val bgColor: Int? = null,
            override val spaceBefore: Float,
            override val spaceAfter: Float,
            override val keepWithNext: Boolean = false,
        ) : FlowItem(spaceBefore, spaceAfter, keepWithNext)

        data class RuleFlow(
            override val spaceBefore: Float = 8f,
            override val spaceAfter: Float = 8f,
        ) : FlowItem(spaceBefore, spaceAfter)

        data class TableRowFlow(
            val cells: List<StaticLayout>,
            val colWidths: IntArray,
            val isHeader: Boolean,
            override val spaceBefore: Float = 0f,
            override val spaceAfter: Float = 0f,
        ) : FlowItem(spaceBefore, spaceAfter, keepWithNext = isHeader)
    }

    private data class Placed(
        val flow: FlowItem,
        val startLine: Int,
        val endLine: Int,
        val topY: Float,
        val height: Float,
        val drawRule: Boolean = false,
        val sliceOffsetY: Float = 0f,
    )

    fun exportMarkdownToPdf(markdown: String, title: String, output: OutputStream) {
        val flows = buildFlows(markdown)
        val pages = paginate(flows)
        val pdf = PdfDocument()
        try {
            pages.forEachIndexed { pageIdx, placedList ->
                val info = PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, pageIdx + 1).create()
                val page = pdf.startPage(info)
                try {
                    drawPage(page.canvas, placedList, title, pageIdx + 1, pages.size)
                } finally {
                    pdf.finishPage(page)
                }
            }
            pdf.writeTo(output)
            output.flush()
        } finally {
            pdf.close()
        }
    }

    private fun buildFlows(markdown: String): List<FlowItem> {
        val blocks = parseMarkdown(markdown)
        val flows = mutableListOf<FlowItem>()
        blocks.forEach { block ->
            when (block) {
                is MarkdownHeading -> {
                    val size = when (block.level) { 1 -> 21f; 2 -> 17.5f; 3 -> 14.5f; else -> 12.5f }
                    val paint = baseTextPaint(size, bold = true).apply { color = Color.parseColor("#1F3A5F") }
                    val sp = toSpanned(block.content, baseColor = Color.parseColor("#1F3A5F"))
                    val layout = staticLayout(sp, paint, CONTENT_W, lineSpacingMult = 1.15f)
                    flows += FlowItem.TextFlow(layout, spaceBefore = if (block.level == 1) 14f else 12f, spaceAfter = 6f, keepWithNext = true)
                }
                is MarkdownParagraph -> {
                    flows += FlowItem.TextFlow(makeTextLayout(block.content, 11.5f), spaceBefore = 2f, spaceAfter = 7f)
                }
                is MarkdownQuote -> {
                    val layout = makeTextLayout(block.content, 11f, italic = true, color = Color.parseColor("#444444"), width = CONTENT_W - 14)
                    flows += FlowItem.TextFlow(layout, leftPad = 14f, bgColor = Color.parseColor("#F6F7F9"), spaceBefore = 3f, spaceAfter = 8f)
                }
                is MarkdownList -> {
                    block.items.forEachIndexed { i, item ->
                        val checked = block.checkedStates.getOrNull(i)
                        val bullet = when {
                            checked == true -> "☑ "
                            checked == false -> "☐ "
                            block.ordered -> "${i + 1}. "
                            else -> "• "
                        }
                        val sp = SpannableString(bullet).apply {
                            setSpan(ForegroundColorSpan(Color.parseColor("#333333")), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        val combined = android.text.SpannableStringBuilder(sp).apply { append(toSpanned(item)) }
                        val paint = baseTextPaint(11.5f)
                        val layout = staticLayout(combined, paint, CONTENT_W - 14, 1.25f, 3f)
                        flows += FlowItem.TextFlow(layout, leftPad = 14f, spaceBefore = 1f, spaceAfter = 3.5f)
                    }
                    flows += FlowItem.TextFlow(makeTextLayout(listOf(MarkdownPlainText("")), 4f), spaceBefore = 0f, spaceAfter = 2f)
                }
                is MarkdownTable -> {
                    val cols = (block.headers.size.takeIf { it > 0 } ?: block.rows.firstOrNull()?.size ?: 1).coerceAtLeast(1)
                    val colW = CONTENT_W / cols
                    val widths = IntArray(cols) { colW }
                    val rows = listOf(
                        block.headers.ifEmpty { List(cols) { listOf<MarkdownInline>(MarkdownPlainText("")) } },
                    ) + block.rows
                    rows.forEachIndexed { rIdx, row ->
                        val isHeader = rIdx == 0 && block.headers.isNotEmpty()
                        val cellLayouts = (0 until cols).map { c ->
                            val inlines = row.getOrElse(c) { emptyList() }
                            val paint = baseTextPaint(10f, bold = isHeader)
                            val sp = toSpanned(inlines, forceBold = isHeader)
                            staticLayout(sp, paint, (colW - 12).coerceAtLeast(1), 1.2f, 2f)
                        }
                        flows += FlowItem.TableRowFlow(cellLayouts, widths, isHeader, spaceBefore = if (rIdx == 0) 4f else 0f)
                    }
                    flows += FlowItem.TextFlow(makeTextLayout(listOf(MarkdownPlainText("")), 4f), spaceBefore = 0f, spaceAfter = 4f)
                }
                is MarkdownCodeBlock -> {
                    val paint = baseTextPaint(10f).apply { typeface = Typeface.MONOSPACE }
                    val sp = SpannableString(block.code.ifEmpty { " " })
                    val layout = staticLayout(sp, paint, CONTENT_W - 20, 1.2f, 2f)
                    flows += FlowItem.TextFlow(layout, leftPad = 10f, bgColor = Color.parseColor("#F4F5F7"), spaceBefore = 4f, spaceAfter = 8f)
                }
                is MarkdownMathBlock -> {
                    val paint = baseTextPaint(10.5f).apply { typeface = Typeface.MONOSPACE }
                    val layout = staticLayout(SpannableString(block.latex), paint, CONTENT_W - 20, 1.2f, 2f)
                    flows += FlowItem.TextFlow(layout, leftPad = 10f, bgColor = Color.parseColor("#F8F8F8"), spaceBefore = 3f, spaceAfter = 7f)
                }
                MarkdownDivider -> flows += FlowItem.RuleFlow()
            }
        }
        if (flows.isEmpty()) {
            flows += FlowItem.TextFlow(makeTextLayout(listOf(MarkdownPlainText("（空文档）")), 11.5f), spaceBefore = 0f, spaceAfter = 0f)
        }
        return flows
    }

    private fun makeTextLayout(inlines: List<MarkdownInline>, size: Float, italic: Boolean = false, color: Int = Color.parseColor("#1F1F1F"), width: Int = CONTENT_W): StaticLayout {
        val paint = baseTextPaint(size).apply {
            if (italic) typeface = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
            this.color = color
        }
        val sp = toSpanned(inlines, baseColor = color)
        return staticLayout(sp, paint, width, 1.28f, 3f)
    }

    private fun baseTextPaint(sizePt: Float, bold: Boolean = false) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        this.textSize = sizePt
        this.color = Color.parseColor("#1F1F1F")
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun staticLayout(text: CharSequence, paint: TextPaint, width: Int, lineSpacingMult: Float = 1.25f, extra: Float = 3f): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(extra, lineSpacingMult)
            .setIncludePad(false)
            .build()

    private fun toSpanned(inlines: List<MarkdownInline>, baseColor: Int? = null, forceBold: Boolean = false): SpannableString {
        val builder = android.text.SpannableStringBuilder()
        inlines.forEach { inline ->
            when (inline) {
                is MarkdownPlainText -> {
                    val start = builder.length
                    builder.append(inline.text)
                    val end = builder.length
                    if (inline.bold || forceBold) {
                        val tf = if (inline.italic) Typeface.BOLD_ITALIC else Typeface.BOLD
                        builder.setSpan(StyleSpan(tf), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else if (inline.italic) {
                        builder.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    if (inline.strikethrough) builder.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                is MarkdownInlineCode -> {
                    val start = builder.length
                    builder.append(inline.text)
                    val end = builder.length
                    builder.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(BackgroundColorSpan(Color.parseColor("#EFEFEF")), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                is MarkdownInlineMath -> {
                    val start = builder.length
                    builder.append("\$${inline.latex}\$")
                    val end = builder.length
                    builder.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                is MarkdownLink -> {
                    val label = if (inline.text == inline.url || inline.url.isBlank()) inline.text else "${inline.text} (${inline.url})"
                    val start = builder.length
                    builder.append(label)
                    val end = builder.length
                    builder.setSpan(ForegroundColorSpan(Color.parseColor("#1A56DB")), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        if (baseColor != null) {
            val s = SpannableString(builder)
            s.setSpan(ForegroundColorSpan(baseColor), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return s
        }
        return SpannableString(builder)
    }

    private fun paginate(flows: List<FlowItem>): List<List<Placed>> {
        val pages = mutableListOf<List<Placed>>()
        var current = mutableListOf<Placed>()
        var y = M_TOP

        fun flushPage() {
            if (current.isNotEmpty()) {
                pages += current
                current = mutableListOf()
                y = M_TOP
            }
        }

        fun paginateTableRows(group: List<FlowItem.TableRowFlow>) {
            val bodyBottom = PAGE_H - M_BOTTOM
            val header = group.firstOrNull()?.takeIf { it.isHeader }
            var headerSeen = false
            var headerOnPage = false

            fun contentH(row: FlowItem.TableRowFlow): Float = row.cells.maxOf { it.height.toFloat() }.coerceAtLeast(1f)

            fun placeBand(row: FlowItem.TableRowFlow, bandTop: Float, bandH: Float, sb: Float, sa: Float) {
                val rowBoxH = bandH + 12f
                val topY = y + sb
                current += Placed(row, 0, 0, topY, rowBoxH, sliceOffsetY = bandTop)
                y = topY + rowBoxH + sa
            }

            var rIdx = 0
            while (rIdx < group.size) {
                val row = group[rIdx]
                if (row.isHeader && !headerSeen) {
                    val hContent = contentH(row)
                    val need = row.spaceBefore + hContent + 12f + row.spaceAfter
                    val nextMin = group.getOrNull(rIdx + 1)?.let { minOf(contentH(it) + 12f + it.spaceBefore + it.spaceAfter, 36f) } ?: 0f
                    if (y + need + nextMin > bodyBottom && current.isNotEmpty()) {
                        flushPage()
                        headerOnPage = false
                    }
                    placeBand(row, 0f, hContent, row.spaceBefore, row.spaceAfter)
                    headerSeen = true
                    headerOnPage = true
                    rIdx++
                    continue
                }
                var offset = 0f
                val totalContent = contentH(row)
                var firstPart = true
                while (offset < totalContent) {
                    val sb = if (firstPart) row.spaceBefore else 0f
                    val sa = row.spaceAfter
                    if (headerSeen && header != null && !headerOnPage) {
                        val hContent = contentH(header)
                        val hNeed = header.spaceBefore + hContent + 12f + header.spaceAfter
                        val minSlice = minOf(24f, totalContent - offset)
                        if (y + hNeed + minSlice > bodyBottom && current.isNotEmpty()) {
                            flushPage()
                        }
                        if (y + hNeed + minSlice <= bodyBottom) {
                            placeBand(header, 0f, hContent, header.spaceBefore, header.spaceAfter)
                        }
                        headerOnPage = true
                    }
                    val avail = bodyBottom - (y + sb)
                    val remainingH = totalContent - offset
                    val fullNeed = sb + remainingH + 12f + sa
                    if (y + fullNeed <= bodyBottom) {
                        placeBand(row, offset, remainingH, sb, sa)
                        offset = totalContent
                    } else {
                        val minBand = minOf(24f, remainingH)
                        val maxBandHere = avail - 12f
                        if (maxBandHere < minBand && current.isNotEmpty()) {
                            flushPage()
                            headerOnPage = false
                            continue
                        }
                        val bandH = if (maxBandHere >= minBand) maxBandHere.coerceAtMost(remainingH) else (maxBandHere.coerceAtLeast(minBand)).coerceAtMost(remainingH)
                        placeBand(row, offset, bandH, sb, sa)
                        offset += bandH
                    }
                    firstPart = false
                    if (offset < totalContent) {
                        flushPage()
                        headerOnPage = false
                    }
                }
                rIdx++
            }
        }

        var flowIndex = 0
        while (flowIndex < flows.size) {
            val flow = flows[flowIndex]
            val index = flowIndex
            if (flow is FlowItem.TableRowFlow) {
                var end = flowIndex
                while (end < flows.size && flows[end] is FlowItem.TableRowFlow) end++
                paginateTableRows(flows.subList(flowIndex, end).filterIsInstance<FlowItem.TableRowFlow>())
                flowIndex = end
                continue
            }
            when (flow) {
                is FlowItem.RuleFlow -> {
                    val need = flow.spaceBefore + 2f + flow.spaceAfter
                    if (y + need > PAGE_H - M_BOTTOM) flushPage()
                    current += Placed(flow, 0, 0, y + flow.spaceBefore, 2f, drawRule = true)
                    y += need
                }
                is FlowItem.TableRowFlow -> Unit
                is FlowItem.TextFlow -> {
                    val effLayout = flow.layout
                    val lineCount = effLayout.lineCount
                    var startLine = 0
                    var firstChunk = true
                    val spaceBefore = flow.spaceBefore
                    val spaceAfter = flow.spaceAfter

                    while (startLine < lineCount) {
                        val sb = if (firstChunk) spaceBefore else 0f
                        val avail = (PAGE_H - M_BOTTOM) - (y + sb)
                        var endLine = startLine
                        while (endLine < lineCount) {
                            val nextBottom = effLayout.getLineTop(endLine + 1).toFloat()
                            val candidateH = nextBottom - effLayout.getLineTop(startLine)
                            if (candidateH > avail - spaceAfter * 0.5f && endLine > startLine) break
                            if (candidateH > avail && endLine == startLine) break
                            endLine++
                        }
                        if (endLine <= startLine) {
                            if (current.isNotEmpty()) {
                                flushPage()
                                continue
                            }
                            endLine = minOf(startLine + 1, lineCount)
                        }

                        val bottomPx = if (endLine < lineCount) effLayout.getLineTop(endLine).toFloat() else effLayout.height.toFloat()
                        val chunkH = bottomPx - effLayout.getLineTop(startLine).toFloat()
                        val after = if (endLine >= lineCount) spaceAfter else 2f
                        if (flow.keepWithNext && index + 1 < flows.size) {
                            val nextH = estimateNextMinHeight(flows[index + 1])
                            if (y + sb + chunkH + after + nextH > PAGE_H - M_BOTTOM && current.isNotEmpty()) {
                                flushPage()
                                continue
                            }
                        }
                        val topOnPage = y + sb
                        current += Placed(flow, startLine, endLine, topOnPage, chunkH)
                        y = topOnPage + chunkH + after
                        startLine = endLine
                        firstChunk = false
                    }
                }
            }
            flowIndex++
        }
        flushPage()
        if (pages.isEmpty()) pages += listOf(Placed(makeBlankFlow(), 0, 1, M_TOP, 20f))
        return pages
    }

    private fun makeBlankFlow(): FlowItem.TextFlow =
        FlowItem.TextFlow(makeTextLayout(listOf(MarkdownPlainText("")), 11f), spaceBefore = 0f, spaceAfter = 0f)

    private fun estimateNextMinHeight(flow: FlowItem): Float = when (flow) {
        is FlowItem.TextFlow -> min(flow.layout.height.toFloat(), 48f) + flow.spaceBefore + flow.spaceAfter
        is FlowItem.TableRowFlow -> flow.cells.maxOf { it.height.toFloat() } + 12f
        is FlowItem.RuleFlow -> 20f
    }

    private fun drawPage(canvas: Canvas, items: List<Placed>, title: String, pageNum: Int, totalPages: Int) {
        canvas.drawColor(Color.WHITE)
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 9f
            color = Color.parseColor("#777777")
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("第 $pageNum / $totalPages 页", PAGE_W / 2f, PAGE_H - 26f, footerPaint)
        if (title.isNotBlank()) {
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 8.5f; color = Color.parseColor("#999999"); textAlign = Paint.Align.RIGHT }
            canvas.drawText(title.take(60), PAGE_W - M_RIGHT, 28f, tp)
        }

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.8f
            color = Color.parseColor("#BFBFBF")
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        items.forEach { p ->
            when (val f = p.flow) {
                is FlowItem.RuleFlow -> {
                    fillPaint.color = Color.parseColor("#BBBBBB")
                    canvas.drawRect(M_LEFT, p.topY, PAGE_W - M_RIGHT, p.topY + 1f, fillPaint)
                }
                is FlowItem.TableRowFlow -> {
                    val colCount = f.colWidths.size
                    var x = M_LEFT
                    if (f.isHeader) {
                        fillPaint.color = Color.parseColor("#F2F4F7")
                        canvas.drawRect(M_LEFT, p.topY, PAGE_W - M_RIGHT, p.topY + p.height, fillPaint)
                    }
                    for (c in 0 until colCount) {
                        val w = f.colWidths[c].toFloat()
                        canvas.drawRect(x, p.topY, x + w, p.topY + p.height, borderPaint)
                        val layout = f.cells[c]
                        canvas.save()
                        canvas.clipRect(x + 1f, if (p.sliceOffsetY > 0f) p.topY + 5f else p.topY + 1f, x + w - 1f, p.topY + p.height - 1f)
                        canvas.translate(x + 6f, p.topY + 6f - p.sliceOffsetY)
                        layout.draw(canvas)
                        canvas.restore()
                        x += w
                    }
                    canvas.drawLine(M_LEFT, p.topY, PAGE_W - M_RIGHT, p.topY, borderPaint)
                    canvas.drawLine(M_LEFT, p.topY + p.height, PAGE_W - M_RIGHT, p.topY + p.height, borderPaint)
                }
                is FlowItem.TextFlow -> {
                    val layout = f.layout
                    val localTop = layout.getLineTop(p.startLine).toFloat()
                    val localBottom = if (p.endLine < layout.lineCount) layout.getLineTop(p.endLine).toFloat() else layout.height.toFloat()
                    val drawW = layout.width.toFloat()
                    canvas.save()
                    canvas.translate(M_LEFT + f.leftPad, p.topY - localTop)
                    canvas.clipRect(0f, localTop, drawW + 2f, localBottom)
                    if (f.bgColor != null) {
                        fillPaint.color = f.bgColor
                        canvas.drawRect(-4f, localTop - 2f, drawW, localBottom + 2f, fillPaint)
                    }
                    layout.draw(canvas)
                    canvas.restore()
                }
            }
        }
    }
}

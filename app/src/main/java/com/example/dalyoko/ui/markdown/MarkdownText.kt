package com.example.dalyoko.ui.markdown

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun MarkdownText(
    source: String,
    modifier: Modifier = Modifier,
    onCopyCode: (String) -> Unit = {},
) {
    val blocks = remember(source) { MarkdownAstCache.getOrPut(source) { parseMarkdown(source) } }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownParagraph -> MarkdownInlineText(
                    content = block.content,
                    style = MaterialTheme.typography.bodyLarge,
                )
                is MarkdownHeading -> MarkdownInlineText(
                    content = block.content,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = when (block.level) {
                            1 -> 26.sp
                            2 -> 23.sp
                            3 -> 20.sp
                            else -> 18.sp
                        },
                        fontWeight = FontWeight.Bold,
                    ),
                )
                is MarkdownQuote -> MarkdownQuoteBlock(block.content)
                is MarkdownList -> MarkdownList(block)
                is MarkdownTable -> MarkdownTableBlock(block)
                MarkdownDivider -> HorizontalDivider(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                is MarkdownCodeBlock -> MarkdownCodeBlock(block, onCopyCode)
                is MarkdownMathBlock -> LatexFormula(
                    latex = block.latex,
                    displayMode = true,
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = MaterialTheme.typography.bodyLarge.fontSize,
                )
            }
        }
    }
}

@Composable
private fun MarkdownQuoteBlock(content: List<MarkdownInline>) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Box(
            Modifier.width(3.dp).height(44.dp).clip(CircleShape)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
        MarkdownInlineText(
            content = content,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
    }
}

@Composable
private fun MarkdownList(block: MarkdownList) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        block.items.forEachIndexed { index, item ->
            val checked = block.checkedStates.getOrNull(index)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = if (checked != null) Alignment.Top else Alignment.CenterVertically,
            ) {
                if (checked != null) {
                    Icon(
                        imageVector = if (checked) {
                            Icons.Default.CheckBox
                        } else {
                            Icons.Default.CheckBoxOutlineBlank
                        },
                        contentDescription = if (checked) "已完成任务" else "未完成任务",
                        tint = if (checked) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(top = 2.dp).size(20.dp),
                    )
                    MarkdownInlineText(
                        content = item,
                        style = MaterialTheme.typography.bodyLarge,
                        lineThrough = checked,
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                } else {
                    Text(
                        text = if (block.ordered) "${index + 1}." else "•",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.width(28.dp),
                        textAlign = TextAlign.End,
                    )
                    MarkdownInlineText(
                        content = item,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownTableBlock(block: MarkdownTable) {
    val columnCount = block.headers.size
    if (columnCount == 0) return

    // Estimate a comfortable, stable width per column while keeping a >=72.dp floor.
    val columnWidths = remember(block) {
        List(columnCount) { column ->
            val cells = listOf(block.headers[column]) +
                block.rows.mapNotNull { it.getOrNull(column) }
            val desiredTextWidth = cells.maxOf { cellInlineWidth(it) }
            (desiredTextWidth + 32).coerceIn(96, 280).dp
        }
    }
    val totalWidth = columnWidths.fold(0.dp) { sum, width -> sum + width }
    val outline = MaterialTheme.colorScheme.outlineVariant

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, outline),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Column(modifier = Modifier.width(totalWidth)) {
                Row(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant)) {
                    block.headers.forEachIndexed { column, header ->
                        Box(
                            modifier = Modifier.width(columnWidths[column])
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            MarkdownInlineText(
                                content = header,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontWeight = FontWeight.Bold,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = block.tableTextAlign(column),
                            )
                        }
                    }
                }
                HorizontalDivider(color = outline.copy(alpha = 0.8f))
                block.rows.forEachIndexed { rowIndex, row ->
                    if (rowIndex > 0) {
                        HorizontalDivider(color = outline.copy(alpha = 0.6f))
                    }
                    Row(modifier = Modifier.fillMaxWidth()) {
                        for (column in 0 until columnCount) {
                            val cell = row.getOrNull(column).orEmpty()
                            Box(
                                modifier = Modifier.width(columnWidths[column])
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                MarkdownInlineText(
                                    content = cell,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = block.tableTextAlign(column),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun MarkdownTable.tableTextAlign(column: Int): TextAlign =
    when (alignments.getOrNull(column) ?: MarkdownTableAlignment.NONE) {
        MarkdownTableAlignment.LEFT -> TextAlign.Left
        MarkdownTableAlignment.CENTER -> TextAlign.Center
        MarkdownTableAlignment.RIGHT -> TextAlign.Right
        MarkdownTableAlignment.NONE -> TextAlign.Unspecified
    }

private fun cellInlineWidth(content: List<MarkdownInline>): Int = content.sumOf { inline ->
    when (inline) {
        is MarkdownPlainText -> inline.text.sumOf { if (it.code > 255) 14 else 8 }
        is MarkdownInlineCode -> inline.text.length * 8
        is MarkdownInlineMath -> (inline.latex.length.coerceIn(2, 24) * 9)
        is MarkdownLink -> inline.text.length * 8
    }
}

@Composable
private fun MarkdownCodeBlock(block: MarkdownCodeBlock, onCopy: (String) -> Unit) {
    val codeColors = if (MaterialTheme.colorScheme.surfaceVariant.luminance() < 0.5f) {
        CodeHighlightPalettes.Dark
    } else {
        CodeHighlightPalettes.Light
    }
    val highlightedCode = remember(block.code, block.language, codeColors) {
        buildAnnotatedString {
            append(block.code)
            for (span in highlightCode(block.code, block.language)) {
                val color = when (span.type) {
                    CodeTokenType.KEYWORD -> codeColors.keyword
                    CodeTokenType.STRING -> codeColors.string
                    CodeTokenType.COMMENT -> codeColors.comment
                    CodeTokenType.NUMBER -> codeColors.number
                    CodeTokenType.ANNOTATION -> codeColors.annotation
                }
                addStyle(SpanStyle(color = Color(color)), span.start, span.end)
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(14.dp),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = block.language.ifBlank { "代码" },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { onCopy(block.code) }) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = "复制代码")
                }
            }
            SelectionContainer {
                Text(
                    text = highlightedCode,
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun MarkdownInlineText(
    content: List<MarkdownInline>,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    textAlign: TextAlign = TextAlign.Unspecified,
    lineThrough: Boolean = false,
) {
    val inlineCodeBackground = MaterialTheme.colorScheme.surfaceVariant
    val inlineCodeColor = MaterialTheme.colorScheme.onSurfaceVariant
    val linkColor = MaterialTheme.colorScheme.primary
    val fontSize = style.fontSize.takeIf { it != androidx.compose.ui.unit.TextUnit.Unspecified } ?: 16.sp
    val density = LocalDensity.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    var mathSizes by remember(content) { mutableStateOf(emptyMap<String, MathContentSize>()) }
    val text = remember(
        content,
        inlineCodeBackground,
        inlineCodeColor,
        linkColor,
        lineThrough,
        context,
        uriHandler,
    ) {
        buildAnnotatedString {
            content.forEachIndexed { index, inline ->
                when (inline) {
                    is MarkdownPlainText -> withStyle(
                        SpanStyle(
                            fontWeight = if (inline.bold) FontWeight.Bold else null,
                            fontStyle = if (inline.italic) FontStyle.Italic else null,
                            textDecoration = if (inline.strikethrough || lineThrough) {
                                TextDecoration.LineThrough
                            } else {
                                null
                            },
                        ),
                    ) { append(inline.text) }
                    is MarkdownInlineCode -> withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = inlineCodeBackground,
                            color = inlineCodeColor,
                        ),
                    ) { append(inline.text) }
                    is MarkdownLink -> withLink(
                        LinkAnnotation.Url(
                            url = inline.url,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline,
                                ),
                            ),
                            linkInteractionListener = {
                                if (isSafeMarkdownUrl(inline.url)) {
                                    runCatching { uriHandler.openUri(inline.url) }
                                } else {
                                    com.example.dalyoko.ui.files.WorkspaceFileActions.openWorkspaceLink(context, inline.url)
                                }
                            },
                        ),
                    ) { append(inline.text) }
                    is MarkdownInlineMath -> appendInlineContent("math-$index", inline.latex)
                }
            }
        }
    }
    val textCenterDp = remember(fontSize, density, style.fontWeight) {
        val paint = Paint().apply {
            textSize = with(density) { fontSize.toPx() }
            typeface = if ((style.fontWeight ?: FontWeight.Normal) >= FontWeight.SemiBold) {
                Typeface.DEFAULT_BOLD
            } else {
                Typeface.DEFAULT
            }
        }
        with(density) { ((paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f).toDp().value }
    }
    val mathEngines = content.mapIndexedNotNull { index, inline ->
        (inline as? MarkdownInlineMath)?.let { math ->
            val id = "math-$index"
            id to key("engine", id, math.latex) { rememberMathWebView() }
        }
    }.toMap()
    val inlineContent = remember(content, fontSize, color, density, textCenterDp, mathSizes, mathEngines) {
        content.mapIndexedNotNull { index, inline ->
            (inline as? MarkdownInlineMath)?.let { math ->
                val id = "math-$index"
                val measured = mathSizes[id]
                val width = measured?.let { with(density) { it.widthDp.dp.toSp() } }
                    ?: (math.latex.length * fontSize.value * 0.58f).coerceIn(24f, 280f).sp
                val verticalOffset = measured?.let { size ->
                    size.heightDp / 2f - size.baselineDp - textCenterDp
                } ?: 0f
                // Reserve the baseline shift in the line box, including space below fractions.
                val extra = kotlin.math.abs(verticalOffset)
                val height = measured?.let { with(density) { (it.heightDp + 2 * extra).dp.toSp() } }
                    ?: (fontSize.value * 2.6f).sp
                id to InlineTextContent(
                    Placeholder(
                        width = width,
                        height = height,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                    ),
                ) {
                    key(id) {
                        LatexFormula(
                            latex = math.latex,
                            displayMode = false,
                            modifier = Modifier.fillMaxSize().padding(
                                top = (extra + verticalOffset).dp,
                                bottom = (extra - verticalOffset).dp,
                            ),
                            color = color,
                            fontSize = fontSize,
                            engine = mathEngines[id],
                            onSize = { size ->
                                if (mathSizes[id] != size) mathSizes = mathSizes + (id to size)
                            },
                        )
                    }
                }
            }
        }.toMap()
    }

    SelectionContainer(modifier = modifier) {
        Text(
            text = text,
            style = style,
            color = color,
            textAlign = textAlign,
            inlineContent = inlineContent,
        )
    }
}

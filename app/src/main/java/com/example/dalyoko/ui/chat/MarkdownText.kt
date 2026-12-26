package com.example.dalyoko.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
) {
    val blocks = remember(text) { parseMarkdownBlocks(text) }
    val codeColor = MaterialTheme.colorScheme.primary
    val codeBackground = MaterialTheme.colorScheme.surfaceVariant
    val linkColor = MaterialTheme.colorScheme.primary

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> MaterialTheme.typography.headlineSmall
                        2 -> MaterialTheme.typography.titleLarge
                        3 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    }
                    Text(
                        text = inlineMarkdown(block.text, codeColor, codeBackground, linkColor),
                        style = style,
                    )
                }

                is MarkdownBlock.Paragraph -> {
                    Text(
                        text = inlineMarkdown(block.text, codeColor, codeBackground, linkColor),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }

                is MarkdownBlock.Bullet -> {
                    Row(
                        modifier = Modifier.padding(start = (block.level * 16).dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("•", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = inlineMarkdown(block.text, codeColor, codeBackground, linkColor),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is MarkdownBlock.Numbered -> {
                    Row(
                        modifier = Modifier.padding(start = (block.level * 16).dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("${block.number}.", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = inlineMarkdown(block.text, codeColor, codeBackground, linkColor),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is MarkdownBlock.Quote -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .padding(end = 8.dp),
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.fillMaxHeight().width(3.dp),
                                content = {},
                            )
                        }
                        Text(
                            text = inlineMarkdown(block.text, codeColor, codeBackground, linkColor),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                is MarkdownBlock.Code -> {
                    Surface(
                        color = codeBackground,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (block.language.isNotBlank()) {
                                Text(
                                    text = block.language,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = block.code,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }

                MarkdownBlock.Divider -> HorizontalDivider()
            }
        }
    }
}

private fun inlineMarkdown(
    text: String,
    codeColor: Color,
    codeBackground: Color,
    linkColor: Color,
): AnnotatedString = buildAnnotatedString {
    appendInline(text, codeColor, codeBackground, linkColor)
}

private fun AnnotatedString.Builder.appendInline(
    text: String,
    codeColor: Color,
    codeBackground: Color,
    linkColor: Color,
) {
    var index = 0
    while (index < text.length) {
        when {
            text.startsWith("**", index) -> {
                val end = text.indexOf("**", index + 2)
                if (end > index + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        appendInline(
                            text.substring(index + 2, end),
                            codeColor,
                            codeBackground,
                            linkColor,
                        )
                    }
                    index = end + 2
                } else {
                    append(text[index])
                    index++
                }
            }

            text.startsWith("__", index) -> {
                val end = text.indexOf("__", index + 2)
                if (end > index + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        appendInline(
                            text.substring(index + 2, end),
                            codeColor,
                            codeBackground,
                            linkColor,
                        )
                    }
                    index = end + 2
                } else {
                    append(text[index])
                    index++
                }
            }

            text[index] == '`' -> {
                val end = text.indexOf('`', index + 1)
                if (end > index + 1) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            color = codeColor,
                            background = codeBackground,
                        ),
                    ) {
                        append(text.substring(index + 1, end))
                    }
                    index = end + 1
                } else {
                    append(text[index])
                    index++
                }
            }

            text[index] == '[' -> {
                val closeBracket = text.indexOf(']', index + 1)
                val hasLinkTarget = closeBracket > index &&
                    closeBracket + 1 < text.length &&
                    text[closeBracket + 1] == '('
                val closeParen = if (hasLinkTarget) {
                    text.indexOf(')', closeBracket + 2)
                } else {
                    -1
                }
                if (hasLinkTarget && closeParen > closeBracket + 1) {
                    val label = text.substring(index + 1, closeBracket)
                    val url = text.substring(closeBracket + 2, closeParen).trim()
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        withLink(
                            LinkAnnotation.Url(
                                url = url,
                                styles = TextLinkStyles(
                                    style = SpanStyle(
                                        color = linkColor,
                                        textDecoration = TextDecoration.Underline,
                                    ),
                                ),
                            ),
                        ) {
                            appendInline(label, codeColor, codeBackground, linkColor)
                        }
                        index = closeParen + 1
                    } else {
                        append(text[index])
                        index++
                    }
                } else {
                    append(text[index])
                    index++
                }
            }

            text[index] == '*' && (index + 1 >= text.length || text[index + 1] != '*') -> {
                val end = text.indexOf('*', index + 1)
                if (end > index + 1) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        appendInline(
                            text.substring(index + 1, end),
                            codeColor,
                            codeBackground,
                            linkColor,
                        )
                    }
                    index = end + 1
                } else {
                    append(text[index])
                    index++
                }
            }

            else -> {
                append(text[index])
                index++
            }
        }
    }
}

private sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class Bullet(val level: Int, val text: String) : MarkdownBlock
    data class Numbered(val level: Int, val number: String, val text: String) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class Code(val language: String, val code: String) : MarkdownBlock
    data object Divider : MarkdownBlock
}

private fun parseMarkdownBlocks(markdown: String): List<MarkdownBlock> {
    val lines = markdown.replace("\r\n", "\n").split('\n')
    val blocks = mutableListOf<MarkdownBlock>()
    val paragraph = mutableListOf<String>()

    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            blocks += MarkdownBlock.Paragraph(paragraph.joinToString(" ") { it.trim() })
            paragraph.clear()
        }
    }

    var index = 0
    while (index < lines.size) {
        val rawLine = lines[index]
        val line = rawLine.trim()

        if (line.startsWith("```")) {
            flushParagraph()
            val language = line.removePrefix("```").trim()
            index++
            val code = StringBuilder()
            while (index < lines.size && !lines[index].trim().startsWith("```")) {
                code.append(lines[index])
                if (index < lines.size - 1) code.append('\n')
                index++
            }
            if (index < lines.size) index++
            blocks += MarkdownBlock.Code(language, code.toString().trimEnd())
            continue
        }

        if (line.isEmpty()) {
            flushParagraph()
            index++
            continue
        }

        val headingMatch = Regex("^(#{1,6})\\s+(.*)$").matchEntire(line)
        if (headingMatch != null) {
            flushParagraph()
            blocks += MarkdownBlock.Heading(
                level = headingMatch.groupValues[1].length,
                text = headingMatch.groupValues[2],
            )
            index++
            continue
        }

        if (Regex("^([-*_])\\1{2,}$").matches(line)) {
            flushParagraph()
            blocks += MarkdownBlock.Divider
            index++
            continue
        }

        val bulletMatch = Regex("^(\\s*)[-*+]\\s+(.*)$").matchEntire(rawLine)
        if (bulletMatch != null) {
            flushParagraph()
            blocks += MarkdownBlock.Bullet(
                level = bulletMatch.groupValues[1].length / 2,
                text = bulletMatch.groupValues[2],
            )
            index++
            continue
        }

        val numberedMatch = Regex("^(\\s*)(\\d+)\\.\\s+(.*)$").matchEntire(rawLine)
        if (numberedMatch != null) {
            flushParagraph()
            blocks += MarkdownBlock.Numbered(
                level = numberedMatch.groupValues[1].length / 2,
                number = numberedMatch.groupValues[2],
                text = numberedMatch.groupValues[3],
            )
            index++
            continue
        }

        val quoteMatch = Regex("^\\s*>\\s?(.*)$").matchEntire(rawLine)
        if (quoteMatch != null) {
            flushParagraph()
            blocks += MarkdownBlock.Quote(quoteMatch.groupValues[1])
            index++
            continue
        }

        paragraph += rawLine
        index++
    }
    flushParagraph()
    return blocks
}

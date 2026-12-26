package com.example.dalyoko.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.dalyoko.data.local.DiffKind
import com.example.dalyoko.data.local.DiffLine

@Composable
fun DiffLinesCard(
    title: String,
    lines: List<DiffLine>,
    added: Int,
    deleted: Int,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 240.dp,
) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val addBg = if (dark) Color(0x334CAF50) else Color(0x264CAF50)
    val delBg = if (dark) Color(0x33EF5350) else Color(0x26EF5350)
    val addFg = if (dark) Color(0xFFA5D6A7) else Color(0xFF1B5E20)
    val delFg = if (dark) Color(0xFFEF9A9A) else Color(0xFFB71C1C)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                )
                Spacer(Modifier.width(8.dp))
                Text("+$added", color = addFg, fontWeight = FontWeight.Bold, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(6.dp))
                Text("−$deleted", color = delFg, fontWeight = FontWeight.Bold, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            }
            Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState())) {
                for (line in lines) {
                    val (bg, fg, prefix) = when (line.kind) {
                        DiffKind.RIGHT_ONLY -> Triple(addBg, addFg, "+ ")
                        DiffKind.LEFT_ONLY -> Triple(delBg, delFg, "- ")
                        else -> Triple(Color.Transparent, colors.onSurfaceVariant, "  ")
                    }
                    Text(
                        text = prefix + line.text.ifEmpty { " " },
                        modifier = Modifier.fillMaxWidth().background(bg).padding(horizontal = 10.dp, vertical = 2.dp),
                        color = fg,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

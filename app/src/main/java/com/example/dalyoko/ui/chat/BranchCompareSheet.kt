package com.example.dalyoko.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.dalyoko.data.local.BranchSummary
import com.example.dalyoko.data.local.DiffKind
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.compareBranches
import com.example.dalyoko.data.local.listLeafSummaries

private const val MAX_VISIBLE_DIFF_LINES = 300

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BranchCompareSheet(
    allMessages: List<MessageEntity>,
    currentLeafId: String?,
    onSelectBranch: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val leafSummaries = remember(allMessages, currentLeafId) {
        listLeafSummaries(allMessages, currentLeafId)
    }
    val defaultLeft = leafSummaries.firstOrNull { it.leafId == currentLeafId || it.isCurrent }?.leafId
        ?: leafSummaries.firstOrNull()?.leafId
    val defaultRight = leafSummaries.firstOrNull { it.leafId != defaultLeft }?.leafId
        ?: defaultLeft

    var leftLeafId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(defaultLeft) }
    var rightLeafId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(defaultRight) }
    val leafIdsKey = leafSummaries.map { it.leafId }
    androidx.compose.runtime.LaunchedEffect(leafIdsKey) {
        if (leftLeafId == null || !leafIdsKey.contains(leftLeafId)) leftLeafId = defaultLeft
        if (rightLeafId == null || !leafIdsKey.contains(rightLeafId)) rightLeafId = if (leafIdsKey.contains(defaultRight)) defaultRight else leftLeafId
    }
    var leftMenuOpen by remember { mutableStateOf(false) }
    var rightMenuOpen by remember { mutableStateOf(false) }

    val leftSummary = leafSummaries.firstOrNull { it.leafId == leftLeafId }
        ?: leafSummaries.firstOrNull()
    val rightSummary = leafSummaries.firstOrNull { it.leafId == rightLeafId }
        ?: leafSummaries.firstOrNull()

    val comparison = remember(allMessages, leftSummary?.leafId, rightSummary?.leafId) {
        val l = leftSummary?.leafId
        val r = rightSummary?.leafId
        if (l != null && r != null) {
            runCatching { compareBranches(allMessages, l, r) }.getOrNull()
        } else {
            null
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
        ) {
            Text("分支对比", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "${leafSummaries.size} 个叶分支末端 · 对比共同前缀之后的差异",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 12.dp),
            )

            if (leafSummaries.isEmpty() || leftSummary == null || rightSummary == null || comparison == null) {
                Text(
                    "当前还没有可对比的分支消息，先进行几轮对话吧。",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
                return@Column
            }

            if (leafSummaries.size == 1) {
                Text(
                    "当前只有一条分支末端，去编辑或重试一条消息即可产生新分支",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BranchSelector(
                    title = "左侧（基准）",
                    summary = leftSummary,
                    summaries = leafSummaries,
                    expanded = leftMenuOpen,
                    onExpandedChange = { leftMenuOpen = it },
                    onSelect = { leftLeafId = it; leftMenuOpen = false },
                    modifier = Modifier.weight(1f),
                )
                BranchSelector(
                    title = "右侧（对比）",
                    summary = rightSummary,
                    summaries = leafSummaries,
                    expanded = rightMenuOpen,
                    onExpandedChange = { rightMenuOpen = it },
                    onSelect = { rightLeafId = it; rightMenuOpen = false },
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(Modifier.height(10.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    SummaryRow("指标", "左分支", "右分支", header = true)
                    SummaryRow("消息数", "${leftSummary.messageCount}", "${rightSummary.messageCount}")
                    SummaryRow("用户轮次", "${leftSummary.userTurns}", "${rightSummary.userTurns}")
                    SummaryRow("字符数", "${leftSummary.totalChars}", "${rightSummary.totalChars}")
                    SummaryRow("Prompt Token", "${leftSummary.promptTokens}", "${rightSummary.promptTokens}")
                    SummaryRow("Completion Token", "${leftSummary.completionTokens}", "${rightSummary.completionTokens}")
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (comparison.commonMessageCount > 0) {
                            "共同前缀 ${comparison.commonMessageCount} 条消息，之后开始分叉"
                        } else {
                            "两条分支没有公共前缀"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "分叉后：仅左分支 ${comparison.leftOnlyMessages.size} 条 · 仅右分支 ${comparison.rightOnlyMessages.size} 条",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "− 仅左分支",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    "+ 仅右分支",
                    style = MaterialTheme.typography.labelSmall,
                    color = com.example.dalyoko.ui.statusSuccessColor(),
                )
                Text(
                    "  共同行",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(4.dp))

            val visibleLines = comparison.diffLines.take(MAX_VISIBLE_DIFF_LINES)
            val leftOnlyBg = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
            val rightOnlyBg = Color(0x264CAF50)
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                itemsIndexed(visibleLines, key = { index, _ -> index }) { _, line ->
                    val bg = when (line.kind) {
                        DiffKind.LEFT_ONLY -> leftOnlyBg
                        DiffKind.RIGHT_ONLY -> rightOnlyBg
                        DiffKind.SAME -> Color.Transparent
                    }
                    val prefix = when (line.kind) {
                        DiffKind.LEFT_ONLY -> "− "
                        DiffKind.RIGHT_ONLY -> "+ "
                        DiffKind.SAME -> "  "
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(bg)
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    ) {
                        SelectionContainer {
                            Text(
                                text = prefix + line.text,
                                style = MaterialTheme.typography.bodySmall,
                                softWrap = true,
                            )
                        }
                    }
                }
                if (comparison.diffLines.size > MAX_VISIBLE_DIFF_LINES) {
                    item(key = "diff_truncated_hint") {
                        Text(
                            "仅显示前 300 行差异，完整差异可导出 Markdown 查看",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        onSelectBranch(leftSummary.leafId)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("切换到左分支", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = {
                        onSelectBranch(rightSummary.leafId)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("切换到右分支", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun SummaryRow(left: String, middle: String, right: String, header: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            left,
            modifier = Modifier.weight(1.3f),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            middle,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
        )
        Text(
            right,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun BranchSelector(
    title: String,
    summary: BranchSummary,
    summaries: List<BranchSummary>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            OutlinedButton(
                onClick = { onExpandedChange(true) },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            ) {
                Text(
                    summary.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
                summaries.forEach { item ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(item.label, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "${item.messageCount} 条 · P:${item.promptTokens} / C:${item.completionTokens}" +
                                        if (item.isCurrent) " · 当前" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        onClick = { onSelect(item.leafId) },
                    )
                }
            }
        }
        Text(
            "${summary.messageCount} 条 · Token ${summary.promptTokens + summary.completionTokens}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

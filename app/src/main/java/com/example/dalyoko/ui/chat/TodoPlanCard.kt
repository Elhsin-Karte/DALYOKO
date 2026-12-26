package com.example.dalyoko.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Adjust
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.dalyoko.harness.TodoItem
import com.example.dalyoko.harness.TodoStatus

@Composable
fun TodoPlanCard(items: List<TodoItem>, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    val done = items.count { it.status == TodoStatus.COMPLETED }
    val allDone = done == items.size
    var expanded by remember(items.size, allDone) { mutableStateOf(!allDone) }
    val active = items.firstOrNull { it.status == TodoStatus.IN_PROGRESS }
    val colors = MaterialTheme.colorScheme

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = if (allDone) colors.surfaceContainerLow else colors.tertiaryContainer.copy(alpha = 0.35f),
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    if (allDone) Icons.Outlined.TaskAlt else Icons.Outlined.Adjust,
                    contentDescription = null,
                    tint = if (allDone) colors.primary else colors.tertiary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    "任务计划 · $done/${items.size}",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    when {
                        allDone -> "全部完成"
                        active != null -> active.activeForm.ifBlank { active.content }
                        else -> "待继续执行"
                    },
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "收起任务计划" else "展开任务计划",
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            LinearProgressIndicator(
                progress = { done.toFloat() / items.size },
                modifier = Modifier.fillMaxWidth().padding(top = 1.dp),
            )
            if (expanded) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 190.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items.forEach { item ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            when (item.status) {
                                TodoStatus.COMPLETED -> Icon(
                                    Icons.Outlined.CheckCircle, null,
                                    tint = colors.primary, modifier = Modifier.size(17.dp),
                                )
                                TodoStatus.IN_PROGRESS -> Icon(
                                    Icons.Outlined.Adjust, null,
                                    tint = colors.tertiary, modifier = Modifier.size(17.dp),
                                )
                                TodoStatus.PENDING -> Icon(
                                    Icons.Outlined.RadioButtonUnchecked, null,
                                    tint = colors.outline, modifier = Modifier.size(17.dp),
                                )
                            }
                            Text(
                                item.content,
                                style = MaterialTheme.typography.bodySmall,
                                color = when (item.status) {
                                    TodoStatus.COMPLETED -> colors.onSurfaceVariant
                                    TodoStatus.IN_PROGRESS -> colors.onSurface
                                    TodoStatus.PENDING -> colors.onSurfaceVariant
                                },
                                fontWeight = if (item.status == TodoStatus.IN_PROGRESS) FontWeight.SemiBold else FontWeight.Normal,
                                textDecoration = if (item.status == TodoStatus.COMPLETED) TextDecoration.LineThrough else TextDecoration.None,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

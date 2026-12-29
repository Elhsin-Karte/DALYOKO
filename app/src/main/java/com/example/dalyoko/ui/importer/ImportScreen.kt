package com.example.dalyoko.ui.importer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.importer.ImportDuplicatePolicy
import com.example.dalyoko.data.importer.ImportPreview
import com.example.dalyoko.data.importer.ImportSessionPreview
import com.example.dalyoko.data.importer.ImportSummary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val ZIP_MIME_TYPES = arrayOf(
    "application/zip",
    "application/x-zip-compressed",
    "application/x-zip",
    "application/octet-stream",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
) {
    val viewModel: ImportViewModel = viewModel(factory = ImportViewModel.factory(container))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            viewModel.onFilePicked(uri, displayName(context, uri))
        }
    }
    val launchPicker: () -> Unit = { picker.launch(ZIP_MIME_TYPES) }
    val importing = state.phase == ImportUiPhase.IMPORTING

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("导入对话", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !importing) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (state.preview != null && !importing) {
                        IconButton(onClick = launchPicker) {
                            Icon(
                                Icons.Outlined.FileOpen,
                                contentDescription = "选择其他导出包",
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (state.preview != null &&
                (state.phase == ImportUiPhase.READY || state.phase == ImportUiPhase.IMPORTING)
            ) {
                ImportActionBar(
                    state = state,
                    importing = importing,
                    onImport = viewModel::startImport,
                )
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when (state.phase) {
                ImportUiPhase.IDLE -> ImportIdle(
                    onPick = launchPicker,
                    onBack = onBack,
                )

                ImportUiPhase.LOADING -> ImportLoading(fileName = state.fileName)

                ImportUiPhase.ERROR -> ImportLoadError(
                    message = state.errorMessage ?: "无法读取导出包",
                    onRetry = launchPicker,
                    onBack = onBack,
                )

                ImportUiPhase.READY,
                ImportUiPhase.IMPORTING,
                -> ImportReadyContent(
                    state = state,
                    importing = importing,
                    onToggle = viewModel::toggleSelection,
                    onSelectAll = viewModel::selectAll,
                    onClearSelection = viewModel::clearSelection,
                    onQueryChange = viewModel::setQuery,
                    onPolicyChange = viewModel::setDuplicatePolicy,
                    onOpenConversation = onOpenConversation,
                    onSessionActionChange = viewModel::setSessionAction,
                )
            }
        }
    }
}

@Composable
private fun ImportIdle(
    onPick: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.FileOpen,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(38.dp),
            )
        }
        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = "导入 DeepSeek 导出包",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "选择一个从 DeepSeek 导出的 .zip 文件。导入前可以先查看索引，只勾选需要的会话。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(
            onClick = onPick,
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
        ) {
            Icon(Icons.Outlined.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("选择导出包")
        }
        Spacer(modifier = Modifier.height(28.dp))
        SectionCard {
            ImportHintRow(
                icon = Icons.Outlined.Search,
                title = "先预览索引",
                detail = "看到每个会话的标题、消息数、分支数和附件数。",
            )
            Spacer(modifier = Modifier.height(12.dp))
            ImportHintRow(
                icon = Icons.Outlined.ContentCopy,
                title = "重复会话可跳过、复制或补齐附件",
                detail = "已存在的会话可以保留原对话、另存独立副本，或只补上缺失的附件。",
            )
            Spacer(modifier = Modifier.height(12.dp))
            ImportHintRow(
                icon = Icons.Outlined.CheckCircle,
                title = "完整保留分支和附件",
                detail = "长对话的所有分支节点、当前叶节点和图片文件都会按原样导入。",
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onBack) {
            Text("返回对话列表")
        }
    }
}

@Composable
private fun ImportHintRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String,
) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ImportLoading(fileName: String?) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(44.dp))
        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = "正在读取导出包…",
            style = MaterialTheme.typography.titleMedium,
        )
        fileName?.takeIf { it.isNotBlank() }?.let { name ->
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = name,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "正在解析会话索引、分支和附件信息。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ImportLoadError(
    message: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.errorContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(34.dp),
            )
        }
        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = "无法读取这个导出包",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(onClick = onRetry) {
            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("重新选择导出包")
        }
        Spacer(modifier = Modifier.height(4.dp))
        TextButton(onClick = onBack) {
            Text("返回")
        }
    }
}

@Composable
private fun ImportReadyContent(
    state: ImportUiState,
    importing: Boolean,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onQueryChange: (String) -> Unit,
    onPolicyChange: (ImportDuplicatePolicy) -> Unit,
    onOpenConversation: (String) -> Unit,
    onSessionActionChange: (String, com.example.dalyoko.data.importer.ImportSessionAction?) -> Unit = { _, _ -> },
) {
    val preview = state.preview ?: return
    val validSessions = remember(preview) { preview.sessions.filter { it.error == null } }
    val validIds = remember(validSessions) { validSessions.map { it.sourceId }.toSet() }
    val selectedValidCount = remember(state.selectedSourceIds, validIds) {
        state.selectedSourceIds.count { it in validIds }
    }
    val filteredSessions = remember(preview, state.query) {
        filterImportSessions(preview.sessions, state.query)
    }
    val duplicateCount = remember(preview) { preview.sessions.count { it.duplicate } }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "package") {
            PackageSummaryCard(
                fileName = state.fileName,
                preview = preview,
                validCount = validSessions.size,
                duplicateCount = duplicateCount,
            )
        }

        state.errorMessage?.let { message ->
            item(key = "import-error") {
                InlineErrorCard(message = message)
            }
        }

        state.result?.let { summary ->
            item(key = "result") {
                ImportResultCard(
                    summary = summary,
                    onOpenConversation = onOpenConversation,
                )
            }
        }

        item(key = "search") {
            SearchAndSelectionCard(
                query = state.query,
                selectedCount = selectedValidCount,
                validCount = validSessions.size,
                importing = importing,
                onQueryChange = onQueryChange,
                onSelectAll = onSelectAll,
                onClearSelection = onClearSelection,
            )
        }

        item(key = "duplicate-policy") {
            DuplicatePolicyCard(
                policy = state.duplicatePolicy,
                duplicateCount = duplicateCount,
                importing = importing,
                onPolicyChange = onPolicyChange,
            )
        }

        if (filteredSessions.isEmpty()) {
            item(key = "empty") {
                EmptySearchCard(
                    query = state.query,
                    onClearQuery = { onQueryChange("") },
                )
            }
        } else {
            itemsIndexed(
                items = filteredSessions,
                key = { index, session -> "${session.sourceId}#$index" },
            ) { _, session ->
                SessionCard(
                    session = session,
                    selected = session.sourceId in state.selectedSourceIds,
                    importing = importing,
                    onToggle = { onToggle(session.sourceId) },
                    action = state.sessionActions[session.sourceId],
                    onActionChange = { act -> onSessionActionChange(session.sourceId, act) },
                )
            }
        }
    }
}

@Composable
private fun PackageSummaryCard(
    fileName: String?,
    preview: ImportPreview,
    validCount: Int,
    duplicateCount: Int,
) {
    SectionCard {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.FileOpen,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = fileName?.takeIf { it.isNotBlank() } ?: "导出包",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "DeepSeek 导出格式 v${preview.exportFormatVersion} · 索引预览",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusBadge(
                text = "${preview.sessions.size} 个会话",
                background = MaterialTheme.colorScheme.secondaryContainer,
                content = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            StatusBadge(
                text = "${preview.totalMessageCount} 条消息",
                background = MaterialTheme.colorScheme.secondaryContainer,
                content = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (preview.totalAttachmentCount > 0) {
                StatusBadge(
                    text = "${preview.totalAttachmentCount} 处附件",
                    background = MaterialTheme.colorScheme.secondaryContainer,
                    content = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = when {
                validCount == 0 -> "索引中没有可导入的会话。"
                duplicateCount > 0 -> "其中 $duplicateCount 个会话已存在于本机，可用下方的重复会话策略处理。"
                else -> "索引里共有 $validCount 个可导入会话，勾选后开始导入。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun InlineErrorCard(message: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun ImportResultCard(
    summary: ImportSummary,
    onOpenConversation: (String) -> Unit,
) {
    val hasImported = summary.imported.isNotEmpty()
    val hasRepair = summary.repairedConversations > 0 || summary.repairedAttachments > 0
    val hasFailures = summary.failures.isNotEmpty()
    val headline = when {
        hasImported && hasFailures -> "导入部分完成"
        hasImported -> "导入完成"
        hasRepair && hasFailures -> {
            if (summary.repairedAttachments > 0) "附件已部分补齐" else "附件修复未完成"
        }
        hasRepair && summary.repairedAttachments > 0 -> "附件已补齐"
        hasRepair -> "附件检查完成"
        hasFailures -> "导入未完成"
        summary.skipped > 0 -> "没有导入新会话"
        else -> "没有需要处理的会话"
    }
    val highlighted = !hasFailures && (hasImported || hasRepair)
    val accent = when {
        highlighted -> MaterialTheme.colorScheme.primaryContainer
        hasFailures -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val onAccent = when {
        highlighted -> MaterialTheme.colorScheme.onPrimaryContainer
        hasFailures -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSecondaryContainer
    }
    val icon = when {
        highlighted -> Icons.Outlined.CheckCircle
        hasFailures -> Icons.Outlined.ErrorOutline
        else -> Icons.Outlined.Info
    }

    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = onAccent,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = headline,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = summaryDetail(summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (summary.failures.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            summary.failures.take(5).forEach { failure ->
                Row(
                    modifier = Modifier.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${failure.title}：${failure.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (summary.failures.size > 5) {
                Text(
                    text = "另有 ${summary.failures.size - 5} 个会话失败",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        if (hasImported) {
            Spacer(modifier = Modifier.height(10.dp))
            summary.imported.forEach { imported ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = imported.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = buildString {
                                append("${imported.messageCount} 条消息")
                                if (imported.copied) append(" · 副本")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { onOpenConversation(imported.conversationId) }) {
                        Text("打开")
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchAndSelectionCard(
    query: String,
    selectedCount: Int,
    validCount: Int,
    importing: Boolean,
    onQueryChange: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
) {
    SectionCard {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth(),
            enabled = !importing,
            singleLine = true,
            placeholder = { Text("搜索标题或会话 ID") },
            leadingIcon = {
                Icon(Icons.Outlined.Search, contentDescription = null, modifier = Modifier.size(20.dp))
            },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }, enabled = !importing) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = "清除搜索",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            },
            shape = RoundedCornerShape(12.dp),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "已选 $selectedCount / $validCount 个会话",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onSelectAll,
                enabled = !importing && selectedCount < validCount,
            ) {
                Text("全选")
            }
            TextButton(
                onClick = onClearSelection,
                enabled = !importing && selectedCount > 0,
            ) {
                Text("清空")
            }
        }
    }
}

@Composable
private fun DuplicatePolicyCard(
    policy: ImportDuplicatePolicy,
    duplicateCount: Int,
    importing: Boolean,
    onPolicyChange: (ImportDuplicatePolicy) -> Unit,
) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Outlined.ContentCopy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "重复会话处理",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (duplicateCount > 0) {
                StatusBadge(
                    text = "$duplicateCount 个已存在",
                    background = MaterialTheme.colorScheme.primaryContainer,
                    content = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = if (duplicateCount > 0) {
                "以下选项只影响本机已存在（同 ID 或同源副本）的会话；其余会话始终作为新对话导入。"
            } else {
                "本包暂时没有与本机重复的会话；导入后再次导入同一文件时，这个选项会生效。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(6.dp))
        PolicyOption(
            selected = policy == ImportDuplicatePolicy.SKIP,
            enabled = !importing,
            icon = Icons.Outlined.SkipNext,
            title = "跳过重复",
            detail = "保留本机原有对话，重复的会话不再导入。",
            onClick = { onPolicyChange(ImportDuplicatePolicy.SKIP) },
        )
        PolicyOption(
            selected = policy == ImportDuplicatePolicy.COPY,
            enabled = !importing,
            icon = Icons.Outlined.ContentCopy,
            title = "复制为新对话",
            detail = "用新 ID 另存一份副本，消息、分支和附件都独立保存，原对话不受影响。",
            onClick = { onPolicyChange(ImportDuplicatePolicy.COPY) },
        )
        PolicyOption(
            selected = policy == ImportDuplicatePolicy.REPAIR,
            enabled = !importing,
            icon = Icons.Outlined.Refresh,
            title = "只补缺失附件",
            detail = "保留已有对话、消息和分支，检查原对话以及由它复制出的全部副本，只为本机缺失的附件补上文件和记录；没有重复会话时按普通导入处理。",
            onClick = { onPolicyChange(ImportDuplicatePolicy.REPAIR) },
        )
    }
}

@Composable
private fun PolicyOption(
    selected: Boolean,
    enabled: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled,
        )
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EmptySearchCard(
    query: String,
    onClearQuery: () -> Unit,
) {
    SectionCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = if (query.isBlank()) "没有可显示的会话" else "没有匹配“${query.trim()}”的会话",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            if (query.isNotBlank()) {
                TextButton(onClick = onClearQuery) {
                    Text("清除搜索")
                }
            }
        }
    }
}

@Composable
private fun SessionCard(
    session: ImportSessionPreview,
    selected: Boolean,
    importing: Boolean,
    onToggle: () -> Unit,
    action: com.example.dalyoko.data.importer.ImportSessionAction? = null,
    onActionChange: (com.example.dalyoko.data.importer.ImportSessionAction?) -> Unit = {},
) {
    val isError = session.error != null
    val selectable = !isError && !importing
    val borderColor = when {
        isError -> MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
    }
    val background = when {
        selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        else -> MaterialTheme.colorScheme.surface
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = selectable, onClick = onToggle),
        shape = RoundedCornerShape(16.dp),
        color = background,
        tonalElevation = 1.dp,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(start = 6.dp, top = 10.dp, end = 14.dp, bottom = 10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Checkbox(
                checked = selected && !isError,
                onCheckedChange = null,
                enabled = selectable,
                modifier = Modifier.padding(top = 2.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = session.title.ifBlank { "未命名会话" },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (session.duplicate && !isError) {
                        Spacer(modifier = Modifier.width(8.dp))
                        StatusBadge(
                            text = "已存在",
                            background = MaterialTheme.colorScheme.primaryContainer,
                            content = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }

                if (isError) {
                    Row(verticalAlignment = Alignment.Top) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(14.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = session.error.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                } else {
                    Text(
                        text = sessionMetaText(session),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (session.issueCount > 0 || session.issues.isNotEmpty()) {
                        val issueLines = session.issues
                        Text(
                            text = "结构检查提示（${session.issueCount.coerceAtLeast(issueLines.size)} 项）：" + issueLines.take(3).joinToString("；"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                        if (!importing) {
                            Text("该会话处理方式：", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                androidx.compose.material3.FilterChip(
                                    selected = action == com.example.dalyoko.data.importer.ImportSessionAction.IMPORT_COPY,
                                    onClick = { onActionChange(if (action == com.example.dalyoko.data.importer.ImportSessionAction.IMPORT_COPY) null else com.example.dalyoko.data.importer.ImportSessionAction.IMPORT_COPY) },
                                    label = { Text("副本导入", style = MaterialTheme.typography.labelSmall) },
                                )
                                androidx.compose.material3.FilterChip(
                                    selected = action == com.example.dalyoko.data.importer.ImportSessionAction.REPAIR_TO_ROOT,
                                    onClick = { onActionChange(if (action == com.example.dalyoko.data.importer.ImportSessionAction.REPAIR_TO_ROOT) null else com.example.dalyoko.data.importer.ImportSessionAction.REPAIR_TO_ROOT) },
                                    label = { Text("断链修复", style = MaterialTheme.typography.labelSmall) },
                                )
                                androidx.compose.material3.FilterChip(
                                    selected = action == com.example.dalyoko.data.importer.ImportSessionAction.SKIP,
                                    onClick = { onActionChange(if (action == com.example.dalyoko.data.importer.ImportSessionAction.SKIP) null else com.example.dalyoko.data.importer.ImportSessionAction.SKIP) },
                                    label = { Text("跳过", style = MaterialTheme.typography.labelSmall) },
                                )
                            }
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "ID ${session.sourceId}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    session.updatedAt?.let { timestamp ->
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = formatImportTime(timestamp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ImportActionBar(
    state: ImportUiState,
    importing: Boolean,
    onImport: () -> Unit,
) {
    val preview = state.preview ?: return
    val selectedSessions = remember(preview, state.selectedSourceIds) {
        preview.sessions.filter { it.sourceId in state.selectedSourceIds && it.error == null }
    }
    val selectedCount = selectedSessions.size
    val selectedDuplicates = selectedSessions.count { it.duplicate }
    val selectedNew = selectedCount - selectedDuplicates
    val isRepair = state.duplicatePolicy == ImportDuplicatePolicy.REPAIR
    val effectiveCount = when {
        state.duplicatePolicy == ImportDuplicatePolicy.SKIP -> selectedNew
        else -> selectedCount
    }
    val hint = when {
        selectedCount == 0 -> "勾选要导入的会话，或使用“全选”。"
        selectedDuplicates == 0 -> "所选会话都将作为新对话导入。"
        isRepair -> if (selectedNew == 0) {
            "所选会话都已存在，将只补齐缺失的附件。"
        } else {
            "其中 $selectedDuplicates 个已存在，将只补齐缺失的附件；其余 $selectedNew 个作为新对话导入。"
        }
        state.duplicatePolicy == ImportDuplicatePolicy.COPY -> {
            "其中 $selectedDuplicates 个已存在，将复制为独立副本。"
        }
        selectedNew == 0 -> "所选会话都已存在；改成“复制为新对话”或“只补缺失附件”后可以继续。"
        else -> "其中 $selectedDuplicates 个已存在，将被跳过。"
    }
    val actionLabel = when {
        effectiveCount <= 0 -> "导入"
        isRepair -> "处理 $effectiveCount 个"
        else -> "导入 $effectiveCount 个"
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (importing) {
                val progress = state.progress
                val total = progress?.total?.takeIf { it > 0 } ?: selectedCount
                val current = (progress?.current ?: 0).coerceIn(0, total)
                val fraction = if (total > 0) current.toFloat() / total.toFloat() else 0f
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "正在导入",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    Text(
                        text = "$current / $total",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                )
                Text(
                    text = progress?.sessionTitle?.takeIf { it.isNotBlank() }
                        ?.let { "正在处理：$it" }
                        ?: "正在准备导入…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "已选 $selectedCount 个会话",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = onImport,
                        enabled = effectiveCount > 0 && state.phase == ImportUiPhase.READY,
                    ) {
                        Text(text = actionLabel)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(
    text: String,
    background: Color,
    content: Color,
) {
    Surface(
        color = background,
        contentColor = content,
        shape = RoundedCornerShape(50),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun SectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            content = content,
        )
    }
}

private fun sessionMetaText(session: ImportSessionPreview): String = buildString {
    append("${session.messageCount} 条消息")
    append(" · ${session.leafCount} 个分支")
    if (session.attachmentCount > 0) {
        append(" · ${session.attachmentCount} 处附件")
        if (session.imageCount > 0) {
            append("（${session.imageCount} 张图片）")
        }
    }
}

private fun summaryDetail(summary: ImportSummary): String {
    val parts = mutableListOf<String>()
    if (summary.imported.isNotEmpty()) {
        parts += "新增 ${summary.imported.size} 个对话、${summary.messages} 条消息"
    }
    if (summary.attachments > 0) {
        parts += "保存 ${summary.attachments} 个附件"
    }
    if (summary.repairedConversations > 0) {
        parts += "检查 ${summary.repairedConversations} 个已有对话"
    }
    if (summary.repairedAttachments > 0) {
        parts += "补齐 ${summary.repairedAttachments} 个附件"
    }
    if (summary.repairedConversations > 0 &&
        summary.repairedAttachments == 0 &&
        summary.failures.isEmpty()
    ) {
        parts += "附件均完整"
    }
    if (summary.copied > 0) {
        parts += "其中 ${summary.copied} 个为副本"
    }
    if (summary.skipped > 0) {
        parts += "跳过 ${summary.skipped} 个"
    }
    if (summary.failed > 0) {
        parts += "失败 ${summary.failed} 个"
    }
    return if (parts.isEmpty()) "没有需要处理的会话" else parts.joinToString("，")
}

private fun formatImportTime(timestamp: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timestamp))

private fun displayName(context: Context, uri: Uri): String? {
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
    val queried = runCatching {
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else {
                null
            }
        }
    }.getOrNull()
    return queried?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
}

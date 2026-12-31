package com.example.dalyoko.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

@Composable
fun WorkDrawer(container: AppContainer, newChat: () -> Unit, openChat: (String) -> Unit, open: (String) -> Unit) {
    val chats by remember(container) { container.repository.observeConversationSummaries() }.collectAsStateWithLifecycle(emptyList())
    val requests by container.taskCoordinator.pendingApprovals.collectAsStateWithLifecycle()
    val demoMode by container.settingsStore.demoModeEnabled.collectAsStateWithLifecycle(initialValue = false)
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxHeight().padding(horizontal = 12.dp)) {
        Text("DALЁKO", Modifier.padding(16.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        @Composable fun link(label: String, icon: ImageVector, action: () -> Unit) {
            NavigationDrawerItem(label = { Text(label) }, selected = false, onClick = action, icon = { Icon(icon, null) })
        }
        link("新对话", Icons.Outlined.AddComment, newChat)
        NavigationDrawerItem(
            label = { Text("离线演示模式（免密钥）") },
            selected = demoMode,
            onClick = {
                scope.launch {
                    val next = !demoMode
                    container.settingsStore.setDemoMode(next)
                    if (next) container.demoArchiveSeeder.seed()
                }
            },
            icon = { Icon(Icons.Outlined.Science, null) },
            badge = { Text(if (demoMode) "已开启" else "开启") },
        )
        link("历史与搜索", Icons.Outlined.Search) { open("history") }
        link(if (requests.isEmpty()) "任务记录" else "任务记录 · ${requests.size} 条待确认", Icons.Outlined.Checklist) { open("tasks") }
        link("持久任务中心", Icons.Outlined.Checklist) { open("persistent-tasks") }
        link("工作区文件", Icons.Outlined.Folder) { open("files") }
        link("扩展中心", Icons.Outlined.Extension) { open("extensions") }
        link("文档工坊（Word / PDF / MD）", Icons.Outlined.Description) { open("studio") }
        link("分支试做（A/B 对比）", Icons.Outlined.CallSplit) { open("trials") }
        link("跨应用与提醒（备忘录/闹钟）", Icons.Outlined.PhoneAndroid) { open("device") }
        link("导入对话", Icons.Outlined.FileOpen) { open("import") }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("最近对话", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f)) {
            items(chats.take(25), key = { it.id }) { row ->
                Text(row.title, Modifier.fillMaxWidth().clickable { openChat(row.id) }.padding(16.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        link("设置", Icons.Outlined.Settings) { open("settings") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(container: AppContainer, onBack: () -> Unit, openChat: (String) -> Unit) {
    val sessions by remember(container) { container.repository.observeConversationSummaries() }.collectAsStateWithLifecycle(emptyList())
    var input by rememberSaveable { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(input) { delay(220); query = input.trim() }
    val results by remember(query) {
        if (query.isEmpty()) flowOf(emptyList()) else container.database.messageDao().search(query)
    }.collectAsStateWithLifecycle(emptyList())
    val titles = remember(sessions) { sessions.associate { it.id to it.title } }
    val matches = remember(sessions, query) { sessions.filter { it.title.contains(query, true) } }
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    Scaffold(snackbarHost = { SnackbarHost(snack) }, topBar = {
        TopAppBar(title = { Text("历史与搜索") }, navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth().padding(16.dp), singleLine = true,
                placeholder = { Text("搜索标题、正文或思考过程") }, leadingIcon = { Icon(Icons.Outlined.Search, null) })
            LazyColumn(Modifier.weight(1f)) {
                if (matches.isEmpty() && results.isEmpty()) item { Text(if (query.isEmpty()) "暂时没有历史对话" else "没有匹配的记录", Modifier.padding(20.dp)) }
                items(matches, key = { "c:${it.id}" }) { c ->
                    Entry(c.title, c.lastMessage.orEmpty(), c.modelId) { openChat(c.id) }
                }
                if (results.isNotEmpty()) item { Text("匹配的消息 · ${results.size}（最多 200 条）", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.primary) }
                items(results, key = { "m:${it.id}" }) { msg ->
                    val text = if (msg.content.contains(query, true)) msg.content else msg.reasoningContent.orEmpty()
                    val from = (text.indexOf(query, ignoreCase = true) - 24).coerceAtLeast(0)
                    Entry(titles[msg.conversationId].orEmpty(), text.drop(from), msg.sourceMessageId?.let { "节点 #$it" } ?: "定位到消息") {
                        scope.launch {
                            if (container.taskCoordinator.busy(msg.conversationId)) snack.showSnackbar("对话正在运行，请稍后切换分支")
                            else {
                                val path = container.repository.getPathTo(msg.conversationId, msg.id)
                                val target = path.lastOrNull { it.role != MessageRoles.TOOL && it.toolCallsJson == null }
                                if (target != null) {
                                    container.repository.updateCurrentLeaf(msg.conversationId, target.id)
                                    openChat(msg.conversationId)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Entry(title: String, preview: String, tag: String, open: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = open).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (preview.isNotBlank()) Text(preview.take(180).replace('\n', ' '), maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(tag, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
    }
}

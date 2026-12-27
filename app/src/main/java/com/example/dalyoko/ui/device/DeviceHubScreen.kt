package com.example.dalyoko.ui.device

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.dalyoko.AppContainer
import com.example.dalyoko.harness.DeviceActionPlanner
import com.example.dalyoko.harness.DeviceBridge
import com.example.dalyoko.harness.LocalMemoInfo
import com.example.dalyoko.harness.SampleTexts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceHubScreen(
    container: AppContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    bridgeFactory: () -> DeviceBridge = { DeviceBridge(container.context) },
) {
    val bridge = remember { bridgeFactory() }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var statusError by remember { mutableStateOf(false) }

    fun runOp(action: suspend () -> String) {
        if (busy) return
        busy = true
        statusError = false
        scope.launch {
            try {
                val msg = withContext(Dispatchers.IO) { action() }
                statusText = msg
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                statusError = true
                statusText = e.message?.take(400) ?: "操作未完成"
            } finally {
                busy = false
            }
        }
    }

    // 1. Open app
    var appInput by remember { mutableStateOf("bilibili") }
    var appSearch by remember { mutableStateOf("") }
    var installedApps by remember { mutableStateOf(emptyList<Pair<String, String>>()) }

    // 2. Reminder
    var remindMsg by remember { mutableStateOf("去医院看医生") }
    var hourText by remember { mutableStateOf("14") }
    var minuteText by remember { mutableStateOf("00") }
    var dayMode by remember { mutableIntStateOf(-1) } // -1 auto, 0 today, 1 tomorrow
    var remindMethod by remember { mutableStateOf("alarm") }

    // 3. Notes
    var noteTitle by remember { mutableStateOf(SampleTexts.TENG_WANG_GE_XU_TITLE) }
    var noteContent by remember { mutableStateOf("") }
    var recentNotes by remember { mutableStateOf(emptyList<LocalMemoInfo>()) }
    var previewNote by remember { mutableStateOf<Pair<String, String>?>(null) }

    // 4. Message helper
    var msgApp by remember { mutableStateOf("微信") }
    var msgRecipient by remember { mutableStateOf("Allen") }
    var msgText by remember { mutableStateOf("明天下午三点老地方见，方便吗？") }

    // 5. Dial & SMS draft
    var phoneInput by remember { mutableStateOf("13800138000") }
    var smsDraftInput by remember { mutableStateOf("我 15:00 出发去医院复诊，大概 15:30 到，别担心。") }

    suspend fun refreshNotes() {
        recentNotes = bridge.listLocalNotes(5)
    }

    LaunchedEffect(Unit) {
        installedApps = runCatching { bridge.listInstalledApps() }.getOrDefault(emptyList())
        refreshNotes()
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("跨应用与提醒") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(
                "免模型直用：不耗 token、不需 Key，直接调用系统能力。想让模型对话代劳时切到「执行」档直接说需求（每个设备动作都弹确认卡）。",
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (statusText.isNotEmpty() || busy) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    color = if (statusError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (statusText.isNotEmpty()) {
                            Text(
                                statusText,
                                Modifier.testTag("device-hub-status").heightIn(max = 120.dp).verticalScroll(rememberScrollState()),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().weight(1f).testTag("device-hub-list"),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {

            // Section 1: Open apps
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("1. 打开应用（B 站 / 微信 / X 等）", fontWeight = FontWeight.SemiBold)
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf("哔哩哔哩", "微信", "X", "QQ", "知乎", "微博", "高德地图").forEach { label ->
                                FilterChip(
                                    selected = false,
                                    onClick = { runOp { bridge.openApp(label) } },
                                    label = { Text(label) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = appInput,
                            onValueChange = { appInput = it },
                            label = { Text("应用名称或包名（如 bilibili / 微信 / X）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { runOp { bridge.openApp(appInput) } }, enabled = !busy) { Text("打开输入的应用") }
                            OutlinedButton(
                                onClick = { runOp { bridge.openApp("X", "messages") } },
                                enabled = !busy,
                            ) { Text("打开 X 私信页") }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        Text("本机已安装应用（点行直接打开）", style = MaterialTheme.typography.labelLarge)
                        OutlinedTextField(
                            value = appSearch,
                            onValueChange = { appSearch = it },
                            label = { Text("搜索本机已安装应用") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val matched = installedApps.filter {
                            appSearch.isBlank() || it.first.contains(appSearch, true) || it.second.contains(appSearch, true)
                        }
                        val shown = matched.take(if (appSearch.isBlank()) 5 else 20)
                        if (matched.size > shown.size) {
                            Text(
                                "还有 ${matched.size - shown.size} 个匹配应用，输入上方关键词可精确筛选（共 ${installedApps.size} 个已安装应用）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (shown.isEmpty()) {
                            Text("未找到匹配应用（可输入名称直接点上方「打开输入的应用」）", style = MaterialTheme.typography.labelSmall)
                        }
                        shown.forEach { (label, pkg) ->
                            Row(
                                Modifier.fillMaxWidth().testTag("installed-row-$pkg").clickable(enabled = !busy) {
                                    runOp { bridge.openApp(pkg) }
                                }.padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(pkg, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                Text("打开", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }

            // Section 2: Reminder
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("2. 定时提醒（如 14:00 提醒看医生）", fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = remindMsg,
                            onValueChange = { remindMsg = it },
                            label = { Text("提醒内容") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = hourText,
                                onValueChange = { hourText = it.filter { c -> c.isDigit() }.take(2) },
                                label = { Text("小时(0-23)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = minuteText,
                                onValueChange = { minuteText = it.filter { c -> c.isDigit() }.take(2) },
                                label = { Text("分钟(0-59)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("14:00" to ("14" to "00"), "08:00" to ("08" to "00"), "20:00" to ("20" to "00")).forEach { (label, pair) ->
                                AssistChip(onClick = { hourText = pair.first; minuteText = pair.second }, label = { Text(label) })
                            }
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(-1 to "自动顺延", 0 to "今天", 1 to "明天").forEach { (k, label) ->
                                FilterChip(selected = dayMode == k, onClick = { dayMode = k }, label = { Text(label) })
                            }
                            FilterChip(
                                selected = remindMethod == "alarm",
                                onClick = { remindMethod = "alarm" },
                                label = { Text("系统闹钟") },
                            )
                            FilterChip(
                                selected = remindMethod == "calendar",
                                onClick = { remindMethod = "calendar" },
                                label = { Text("日历日程") },
                            )
                        }
                        Button(
                            onClick = {
                                runOp {
                                    val json = buildJsonObject {
                                        put("hour", hourText.toIntOrNull() ?: -1)
                                        put("minute", minuteText.toIntOrNull() ?: -1)
                                        put("message", remindMsg)
                                        if (dayMode >= 0) put("dayOffset", dayMode)
                                        put("method", remindMethod)
                                    }.toString()
                                    bridge.setReminder(DeviceActionPlanner.parseReminder(json))
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("设置提醒") }
                        Text(
                            "系统闹钟到点响铃、无需 DALYOKO 常驻后台；部分国产 ROM 的时钟会弹出一次确认页，确认即保存。日历日程交给系统日历保存。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Section 3: Notes
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("3. 存进备忘录 / 笔记", fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = noteTitle,
                            onValueChange = { noteTitle = it },
                            label = { Text("笔记标题") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = noteContent,
                            onValueChange = { noteContent = it },
                            label = { Text("笔记正文（已填 ${noteContent.length} 字）") },
                            minLines = 3,
                            maxLines = 7,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    noteTitle = SampleTexts.TENG_WANG_GE_XU_TITLE
                                    noteContent = SampleTexts.TENG_WANG_GE_XU
                                },
                            ) { Text("填入《滕王阁序》全文") }
                            SampleTexts.NOTE_TEMPLATES.forEach { (label, t, body) ->
                                OutlinedButton(onClick = { noteTitle = t; noteContent = body }) { Text(label) }
                            }
                        }
                        Button(
                            onClick = {
                                val t = noteTitle
                                val c = noteContent
                                runOp {
                                    val out = bridge.saveNote(DeviceActionPlanner.parseSaveNote(noteJson(t, c)), openExternal = true)
                                    refreshNotes()
                                    out.message
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("存入备忘录（选择应用）") }
                        OutlinedButton(
                            onClick = {
                                val t = noteTitle
                                val c = noteContent
                                runOp {
                                    val out = bridge.saveNote(DeviceActionPlanner.parseSaveNote(noteJson(t, c)), openExternal = false)
                                    refreshNotes()
                                    out.message
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("仅本地留存并复制") }
                        Text(
                            "说明：各品牌备忘录没有统一公开接口。我们会先把全文存一份到 DALYOKO 本地备份（不丢字），并复制正文到剪贴板，再调起分享面板直达你选的备忘录；最后保存由备忘录 App 完成。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (recentNotes.isNotEmpty()) {
                            HorizontalDivider(Modifier.padding(vertical = 4.dp))
                            Text("最近本地留存笔记", style = MaterialTheme.typography.labelLarge)
                            recentNotes.forEach { info ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(info.fileName, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${info.sizeBytes} B · ${SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(info.modifiedAt))}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                val text = runCatching { bridge.readLocalNoteText(info.absolutePath) }.getOrNull()
                                                if (text != null) previewNote = info.fileName to text
                                            }
                                        },
                                        modifier = Modifier.testTag("memo-view-${info.fileName}"),
                                    ) { Text("查看") }
                                }
                            }
                        }
                    }
                }
            }

            // Section 4: Message helper
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("4. 发消息辅助（微信给 Allen 发消息）", fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = msgApp,
                            onValueChange = { msgApp = it },
                            label = { Text("消息目标应用（如 微信、QQ）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = msgRecipient,
                            onValueChange = { msgRecipient = it },
                            label = { Text("联系人备注（如 Allen，仅作提示）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = msgText,
                            onValueChange = { msgText = it },
                            label = { Text("消息内容") },
                            minLines = 2,
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val a = msgApp; val t = msgText; val r = msgRecipient
                                    runOp {
                                        bridge.composeMessage(DeviceActionPlanner.parseComposeMessage(msgJson(a, t, r, "share")))
                                    }
                                },
                                enabled = !busy,
                            ) { Text("带文案去选联系人") }
                            OutlinedButton(
                                onClick = {
                                    val a = msgApp; val t = msgText; val r = msgRecipient
                                    runOp {
                                        bridge.composeMessage(DeviceActionPlanner.parseComposeMessage(msgJson(a, t, r, "copy_open")))
                                    }
                                },
                                enabled = !busy,
                            ) { Text("复制文案并打开首页") }
                        }
                        Text(
                            "为什么不能全自动代发微信：微信官方不开放给第三方「自动选中好友并发消息」的接口；强行代点需要高危无障碍权限且易误发。我们采用最稳的两步：文案已填好/已复制，你只需点「Allen → 发送」，绝不会发错人。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Section 5: Dial & SMS ghostwriting
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("5. 简单拨号与消息代写（只代填，不代按发送）", fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = phoneInput,
                            onValueChange = { phoneInput = it },
                            label = { Text("电话号码（仅填号/代填收件人，绝不自动拨号）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = { runOp { bridge.openDial(phoneInput) } },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("拨号填号（不自动拨打）") }
                        OutlinedTextField(
                            value = smsDraftInput,
                            onValueChange = { smsDraftInput = it },
                            label = { Text("短信代写内容") },
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(
                            onClick = {
                                val n = phoneInput; val t = smsDraftInput
                                runOp {
                                    bridge.composeSms(DeviceActionPlanner.parseSmsDraft(smsJson(n, t)))
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("短信代写并填入短信 App") }
                        Text(
                            "说明：拨号使用系统 ACTION_DIAL 打开拨号器并填好号码；短信使用 ACTION_SENDTO 把收件人和正文填进短信 App。最后「拨打」或「发送」始终由你亲手点。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            }
        }
    }

    previewNote?.let { (name, body) ->
        AlertDialog(
            onDismissRequest = { previewNote = null },
            title = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(body, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { previewNote = null }) { Text("关闭预览") } },
        )
    }
}

private fun noteJson(title: String, content: String): String = buildJsonObject {
    put("title", title)
    put("content", content)
}.toString()

private fun msgJson(app: String, text: String, recipient: String, mode: String): String = buildJsonObject {
    put("app", app)
    put("text", text)
    put("recipient", recipient)
    put("mode", mode)
}.toString()

private fun smsJson(number: String, text: String): String = buildJsonObject {
    put("number", number)
    put("text", text)
}.toString()

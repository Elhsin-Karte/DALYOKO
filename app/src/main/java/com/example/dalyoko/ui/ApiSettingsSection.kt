package com.example.dalyoko.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.BUILT_IN_DEEPSEEK_PROFILE
import com.example.dalyoko.data.AnthropicApiException
import com.example.dalyoko.data.DeepSeekApiException
import com.example.dalyoko.data.ProviderBaseUrlValidator
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.redactSecrets
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ModelRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApiSettingsSection(
    container: AppContainer,
    model: String,
    onModelChange: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val profiles by container.settingsStore.providerProfiles.collectAsStateWithLifecycle(
        initialValue = listOf(BUILT_IN_DEEPSEEK_PROFILE),
    )
    val activeProfile by container.activeProfile.collectAsStateWithLifecycle()
    val profile = profiles.firstOrNull { it.id == activeProfile.id } ?: BUILT_IN_DEEPSEEK_PROFILE
    val isBuiltIn = profile.type == ProviderType.DEEPSEEK

    var keyInput by remember(profile.id) { mutableStateOf("") }
    var hasSavedKey by remember(profile.id) { mutableStateOf(container.apiKeyStore.hasKey(profile.id)) }
    var baseUrlInput by remember(profile.id) { mutableStateOf(profile.baseUrl) }
    var baseUrlError by remember(profile.id) { mutableStateOf<String?>(null) }
    var models by remember(profile.id) { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember(profile.id) { mutableStateOf(false) }
    var status by remember(profile.id) { mutableStateOf<String?>(null) }
    var chatOutput by remember(profile.id) { mutableStateOf<String?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember(profile.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("API 设置（模型服务商）", style = MaterialTheme.typography.titleMedium)

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            profiles.forEach { item ->
                FilterChip(
                    selected = item.id == profile.id,
                    onClick = {
                        if (item.id != profile.id) {
                            scope.launch {
                                container.settingsStore.selectActiveProvider(item.id, item.defaultModel)
                            }
                        }
                    },
                    label = { Text(item.label) },
                )
            }
            OutlinedButton(onClick = { showAddDialog = true }, enabled = !busy) {
                Text("添加服务商")
            }
        }

        Text(
            when (profile.type) {
                ProviderType.DEEPSEEK -> "内置 DeepSeek 官方接口"
                ProviderType.OPENAI_COMPAT -> "OpenAI 兼容接口（/chat/completions）"
                ProviderType.ANTHROPIC -> "Anthropic Claude Messages API（/v1/messages）"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!isBuiltIn) {
            OutlinedTextField(
                value = baseUrlInput,
                onValueChange = { baseUrlInput = it; baseUrlError = null },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Base URL（仅允许 HTTPS）") },
                singleLine = true,
                enabled = !busy,
                isError = baseUrlError != null,
            )
            baseUrlError?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        try {
                            val normalized = ProviderBaseUrlValidator.normalize(baseUrlInput)
                            val trimmedModel = model.trim().ifBlank { profile.defaultModel }
                            container.saveProfile(profile.copy(baseUrl = normalized, defaultModel = trimmedModel))
                            baseUrlInput = normalized
                            baseUrlError = null
                            status = "服务商参数已保存"
                        } catch (error: Exception) {
                            baseUrlError = error.message ?: "Base URL 无效"
                        }
                    }
                },
                enabled = !busy,
            ) { Text("保存 Base URL") }
        }

        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("${profile.label} API key") },
            placeholder = { Text(if (hasSavedKey) "已保存，输入新 key 可替换" else "sk-...") },
            supportingText = { Text("各服务商 Key 独立加密保存，不会互相混用") },
            singleLine = true,
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )

        Text(
            if (hasSavedKey) "当前服务商 API key 已加密保存" else "当前服务商尚未保存 API key",
            style = MaterialTheme.typography.bodySmall,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        status = null
                        chatOutput = null
                        try {
                            val effectiveProfile = if (!isBuiltIn) {
                                val normalized = ProviderBaseUrlValidator.normalize(baseUrlInput)
                                profile.copy(baseUrl = normalized).also { container.saveProfile(it) }
                            } else profile
                            baseUrlInput = effectiveProfile.baseUrl
                            val enteredKey = keyInput.trim()
                            val keyToUse = enteredKey.ifBlank {
                                withContext(Dispatchers.IO) { container.apiKeyStore.load(profile.id) }.orEmpty()
                            }
                            if (keyToUse.isBlank()) {
                                status = "请输入 API key"
                                return@launch
                            }

                            if (enteredKey.isNotBlank()) {
                                withContext(Dispatchers.IO) { container.apiKeyStore.save(enteredKey, profile.id) }
                                hasSavedKey = true
                                keyInput = ""
                            }

                            val availableModels = withTimeout(30_000L) {
                                container.listModelsFor(effectiveProfile, keyToUse)
                            }
                            models = availableModels
                            if (availableModels.isNotEmpty() && model !in availableModels) {
                                onModelChange(availableModels.first())
                            }
                            status = if (availableModels.isEmpty()) {
                                "连接成功，但没有返回模型列表"
                            } else {
                                "连接成功，可用模型：${availableModels.joinToString("、")}"
                            }
                        } catch (error: Exception) {
                            status = "连接失败：${describe(error)}"
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && (keyInput.isNotBlank() || hasSavedKey),
            ) {
                Text(
                    when {
                        keyInput.isNotBlank() -> "保存并测试连接"
                        hasSavedKey -> "重新测试连接"
                        else -> "测试连接"
                    },
                )
            }

            if (hasSavedKey) {
                TextButton(
                    onClick = {
                        if (busy) return@TextButton
                        busy = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { container.apiKeyStore.clear(profile.id) }
                                hasSavedKey = false
                                keyInput = ""
                                models = emptyList()
                                chatOutput = null
                                status = "已删除当前服务商保存的 API key"
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                status = "删除 key 失败：${e.message ?: "存储写入异常"}"
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                ) {
                    Text("删除 key")
                }
            }
        }

        OutlinedTextField(
            value = model,
            onValueChange = onModelChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("模型") },
            singleLine = true,
            enabled = !busy,
        )

        if (models.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                models.take(24).forEach { available ->
                    FilterChip(
                        selected = available == model,
                        onClick = { onModelChange(available) },
                        label = { Text(available, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
        }

        Button(
            onClick = {
                scope.launch {
                    busy = true
                    status = null
                    chatOutput = null
                    try {
                        val key = withContext(Dispatchers.IO) { container.apiKeyStore.load(profile.id) }
                        if (key.isNullOrBlank()) {
                            hasSavedKey = false
                            status = "当前服务商没有保存的 API key"
                            return@launch
                        }
                        val reply = withTimeout(30_000L) {
                            val meta = com.example.dalyoko.data.budget.AttemptMeta(
                                poolKey = "settings-test", kind = com.example.dalyoko.data.budget.AttemptKinds.SETTINGS_TEST,
                                providerProfileId = profile.id, providerLabel = profile.label, providerType = profile.type.name,
                                logicalRequestId = java.util.UUID.randomUUID().toString(),
                            )
                            kotlinx.coroutines.withContext(com.example.dalyoko.data.budget.AttemptContextElement(meta)) {
                                container.buildModelProvider(profile, key, model.trim(), "off").complete(
                                    ModelRequest(
                                        messages = listOf(AgentMessage(AgentRole.USER, "你好，请只回复 OK。")),
                                        tools = emptyList(),
                                    ),
                                )
                            }
                        }
                        chatOutput = when {
                            reply.content.isNotBlank() -> "测试对话成功：${reply.content.take(1000)}"
                            reply.reasoningContent.isNotBlank() ->
                                "测试对话成功，但正文为空。reasoning_content：${reply.reasoningContent.take(500)}"
                            else -> "测试对话成功，但返回内容为空"
                        }
                    } catch (error: Exception) {
                        status = "测试对话失败：${describe(error)}"
                    } finally {
                        busy = false
                    }
                }
            },
            enabled = !busy && hasSavedKey && model.isNotBlank(),
        ) {
            Text("发一条测试消息")
        }

        if (!isBuiltIn) {
            OutlinedButton(onClick = { showDeleteConfirm = true }, enabled = !busy) {
                Text("删除服务商（连同已存 Key）", color = MaterialTheme.colorScheme.error)
            }
        }

        if (busy) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp))
                Text("正在请求 ${profile.label}…", style = MaterialTheme.typography.bodySmall)
            }
        }

        status?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
        chatOutput?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
    }

    if (showAddDialog) {
        AddProviderDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { type, label, baseUrl, defaultModel ->
                val normalized = ProviderBaseUrlValidator.normalize(baseUrl)
                val newProfile = ProviderProfile(
                    id = UUID.randomUUID().toString(),
                    type = type,
                    label = label.trim(),
                    baseUrl = normalized,
                    defaultModel = defaultModel.trim(),
                )
                scope.launch {
                    try {
                        container.saveProfile(newProfile)
                        container.settingsStore.selectActiveProvider(newProfile.id, newProfile.defaultModel)
                        showAddDialog = false
                    } catch (error: Exception) {
                        android.widget.Toast.makeText(
                            container.context,
                            "保存失败：${describe(error)}",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            },
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除服务商") },
            text = { Text("确定删除「${profile.label}」及其已保存的 API key 吗？该操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    scope.launch {
                        runCatching { container.deleteProfile(profile.id) }
                            .onFailure {
                                android.widget.Toast.makeText(
                                    container.context,
                                    it.message ?: "删除失败",
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun AddProviderDialog(
    onDismiss: () -> Unit,
    onConfirm: (ProviderType, String, String, String) -> Unit,
) {
    var type by remember { mutableStateOf(ProviderType.OPENAI_COMPAT) }
    var label by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("https://") }
    var defaultModel by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加模型服务商") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = type == ProviderType.OPENAI_COMPAT,
                        onClick = {
                            type = ProviderType.OPENAI_COMPAT
                            if (label.isBlank() || label == "Claude") label = "OpenAI 兼容"
                        },
                        label = { Text("OpenAI 兼容") },
                    )
                    FilterChip(
                        selected = type == ProviderType.ANTHROPIC,
                        onClick = {
                            type = ProviderType.ANTHROPIC
                            if (label.isBlank() || label == "OpenAI 兼容") label = "Claude"
                            if (baseUrl == "https://") baseUrl = "https://api.anthropic.com/"
                            if (defaultModel.isBlank()) defaultModel = "claude-sonnet-4-20250514"
                        },
                        label = { Text("Anthropic Claude") },
                    )
                }
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("显示名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL（必须 HTTPS）") },
                    placeholder = { Text("https://api.example.com/v1") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = defaultModel,
                    onValueChange = { defaultModel = it },
                    label = { Text("默认模型") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val err = validateNewProvider(label, baseUrl, defaultModel)
                if (err != null) {
                    error = err
                } else {
                    onConfirm(type, label, baseUrl, defaultModel)
                }
            }) { Text("添加并启用") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

internal fun validateNewProvider(label: String, baseUrl: String, defaultModel: String): String? = when {
    label.isBlank() -> "请填写服务商显示名称"
    defaultModel.isBlank() -> "请填写默认模型"
    else -> try {
        ProviderBaseUrlValidator.normalize(baseUrl)
        null
    } catch (e: IllegalArgumentException) {
        e.message ?: "Base URL 无效"
    }
}

private fun describe(error: Throwable): String {
    val raw = when (error) {
        is DeepSeekApiException -> "HTTP ${error.statusCode}：${error.message}"
        is AnthropicApiException -> "HTTP ${error.statusCode}：${error.message}"
        else -> error.message ?: error.javaClass.simpleName
    }
    return redactSecrets(raw)
}

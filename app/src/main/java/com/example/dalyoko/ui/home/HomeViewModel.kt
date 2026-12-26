package com.example.dalyoko.ui.home

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.ConversationSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HomeViewModel(private val container: AppContainer) : ViewModel() {
    val conversations: StateFlow<List<ConversationSummary>> =
        container.repository.observeConversationSummaries()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _importing = MutableStateFlow(false)
    val importing: StateFlow<Boolean> = _importing.asStateFlow()

    private val _importMessage = MutableStateFlow<String?>(null)
    val importMessage: StateFlow<String?> = _importMessage.asStateFlow()

    fun importExport(uri: Uri) {
        if (_importing.value) return
        _importing.value = true
        _importMessage.value = null
        viewModelScope.launch {
            try {
                val summary = container.deepSeekImporter.importFromUri(uri)
                var message = "导入完成：${summary.conversations} 个对话、${summary.messages} 条消息"
                if (summary.attachments > 0) {
                    message += "、${summary.attachments} 个附件"
                }
                if (summary.skipped > 0) {
                    message += "；跳过 ${summary.skipped} 个已存在或空的对话"
                }
                _importMessage.value = message
            } catch (failure: Exception) {
                _importMessage.value = "导入失败：${failure.message ?: failure.javaClass.simpleName}"
            } finally {
                _importing.value = false
            }
        }
    }

    fun clearImportMessage() {
        _importMessage.value = null
    }

    fun createConversation(onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val model = container.settingsStore.defaultModel.first()
            val id = container.repository.createConversation(model)
            onCreated(id)
        }
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            container.repository.deleteConversation(conversationId)
        }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    HomeViewModel(container) as T
            }
    }
}

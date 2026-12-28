package com.example.dalyoko.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.SettingsStore
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(private val container: AppContainer) : ViewModel() {
    val defaultModel: StateFlow<String> = container.settingsStore.defaultModel
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            SettingsStore.DEFAULT_MODEL_ID,
        )

    val disabledTools: StateFlow<Set<String>> = container.settingsStore.disabledTools
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.example.dalyoko.harness.ToolCatalog.defaultDisabledTools)

    fun setDefaultModel(modelId: String) {
        viewModelScope.launch {
            try {
                container.settingsStore.setDefaultModel(modelId)
            } catch (e: Exception) {
                android.widget.Toast.makeText(container.context, e.message ?: "默认模型保存失败", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun setToolEnabled(toolName: String, enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setToolEnabled(toolName, enabled)
        }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    SettingsViewModel(container) as T
            }
    }
}

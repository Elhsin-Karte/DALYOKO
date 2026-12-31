package com.example.dalyoko.ui.extensions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.dalyoko.AppContainer
import com.example.dalyoko.extension.ExtensionItem
import com.example.dalyoko.extension.ExtensionRepository
import com.example.dalyoko.extension.ExtensionScope
import com.example.dalyoko.extension.ExtensionStateSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ExtensionCenterViewModel(
    private val repo: ExtensionRepository,
    scopeFlow: Flow<ExtensionScope>,
) : ViewModel() {
    val query = MutableStateFlow("")
    val selectedTab = MutableStateFlow(0)
    val notice = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)

    val currentScope: StateFlow<ExtensionScope> = scopeFlow
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, ExtensionScope.of(false, "default"))

    val states: StateFlow<Map<String, ExtensionStateSnapshot>> =
        repo.observeStates(scopeFlow)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val catalogItems: List<ExtensionItem> get() = repo.items
    val catalogError: String? get() = repo.catalogError

    private fun runAction(block: suspend (ExtensionScope) -> String?) {
        if (busy.value) return
        busy.value = true
        viewModelScope.launch {
            try {
                val scope = currentScope.value
                val err = block(scope)
                notice.value = err ?: "操作已保存到本机（0 网络请求，未触发任何模型调用）"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                notice.value = "操作失败：${e.message?.take(200) ?: "未知错误"}（原有状态未改动）"
            } finally {
                busy.value = false
            }
        }
    }

    fun add(id: String) = runAction { scope -> repo.add(id, scope) }
    fun enable(id: String) = runAction { scope -> repo.enable(id, scope) }
    fun disable(id: String) = runAction { scope -> repo.disable(id, scope) }
    fun remove(id: String) = runAction { scope -> repo.remove(id, scope) }
    fun acknowledgeReview(id: String) = runAction { scope -> repo.acknowledgeReview(id, scope) }
    fun reviewAndEnable(id: String) = runAction { scope -> repo.reviewAndEnable(id, scope) }
    fun clearNotice() { notice.value = null }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val scopeFlow = container.settingsStore.demoModeEnabled.map { demo ->
                    val ws = runCatching { container.resolveWorkspaceFor(demo).root.canonicalPath }.getOrDefault("default")
                    ExtensionScope.of(demo, ws)
                }.distinctUntilChanged()
                return ExtensionCenterViewModel(container.extensionRepository, scopeFlow) as T
            }
        }
    }
}

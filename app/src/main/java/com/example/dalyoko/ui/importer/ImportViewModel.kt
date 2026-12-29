package com.example.dalyoko.ui.importer

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.importer.DeepSeekExportImporter
import com.example.dalyoko.data.importer.ImportDuplicatePolicy
import com.example.dalyoko.data.importer.ImportPreview
import com.example.dalyoko.data.importer.ImportProgress
import com.example.dalyoko.data.importer.ImportSessionPreview
import com.example.dalyoko.data.importer.ImportSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ImportUiPhase {
    IDLE,
    LOADING,
    READY,
    IMPORTING,
    ERROR,
}

data class ImportUiState(
    val phase: ImportUiPhase = ImportUiPhase.IDLE,
    val pickedUri: Uri? = null,
    val fileName: String? = null,
    val preview: ImportPreview? = null,
    val selectedSourceIds: Set<String> = emptySet(),
    val query: String = "",
    val duplicatePolicy: ImportDuplicatePolicy = ImportDuplicatePolicy.SKIP,
    val sessionActions: Map<String, com.example.dalyoko.data.importer.ImportSessionAction> = emptyMap(),
    val progress: ImportProgress? = null,
    val result: ImportSummary? = null,
    val errorMessage: String? = null,
)

class ImportViewModel(private val container: AppContainer) : ViewModel() {
    private val importer: DeepSeekExportImporter = container.deepSeekImporter

    private val _state = MutableStateFlow(ImportUiState())
    val state: StateFlow<ImportUiState> = _state.asStateFlow()

    fun onFilePicked(uri: Uri, displayName: String?) {
        if (_state.value.phase == ImportUiPhase.IMPORTING) return
        _state.update {
            it.copy(
                phase = ImportUiPhase.LOADING,
                pickedUri = uri,
                fileName = displayName?.trim()?.takeIf { name -> name.isNotEmpty() } ?: "导出包",
                preview = null,
                selectedSourceIds = emptySet(),
                query = "",
                sessionActions = emptyMap(),
                progress = null,
                result = null,
                errorMessage = null,
            )
        }
        viewModelScope.launch {
            try {
                val preview = importer.preview(uri)
                _state.update { current ->
                    if (current.pickedUri != uri) {
                        current
                    } else {
                        current.copy(
                            phase = ImportUiPhase.READY,
                            preview = preview,
                            selectedSourceIds = preview.sessions
                                .filter { it.error == null }
                                .map { it.sourceId }
                                .toSet(),
                            errorMessage = null,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { current ->
                    if (current.pickedUri != uri) {
                        current
                    } else {
                        current.copy(
                            phase = ImportUiPhase.ERROR,
                            preview = null,
                            progress = null,
                            errorMessage = readableFailure(failure),
                        )
                    }
                }
            }
        }
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
    }

    fun toggleSelection(sourceId: String) {
        val current = _state.value
        if (current.phase == ImportUiPhase.IMPORTING) return
        val session = current.preview?.sessions?.firstOrNull { it.sourceId == sourceId } ?: return
        if (session.error != null) return
        _state.update { state ->
            val selected = state.selectedSourceIds.toMutableSet()
            if (!selected.add(sourceId)) {
                selected.remove(sourceId)
            }
            state.copy(selectedSourceIds = selected)
        }
    }

    fun selectAll() {
        val current = _state.value
        if (current.phase == ImportUiPhase.IMPORTING) return
        val validIds = current.preview?.sessions
            .orEmpty()
            .filter { it.error == null }
            .map { it.sourceId }
            .toSet()
        _state.update { it.copy(selectedSourceIds = validIds) }
    }

    fun clearSelection() {
        if (_state.value.phase == ImportUiPhase.IMPORTING) return
        _state.update { it.copy(selectedSourceIds = emptySet()) }
    }

    fun setDuplicatePolicy(policy: ImportDuplicatePolicy) {
        if (_state.value.phase == ImportUiPhase.IMPORTING) return
        _state.update { it.copy(duplicatePolicy = policy) }
    }

    fun setSessionAction(sourceId: String, action: com.example.dalyoko.data.importer.ImportSessionAction?) {
        if (_state.value.phase == ImportUiPhase.IMPORTING) return
        _state.update { state ->
            val next = state.sessionActions.toMutableMap()
            if (action == null) next.remove(sourceId) else next[sourceId] = action
            state.copy(sessionActions = next)
        }
    }

    fun startImport() {
        val snapshot = _state.value
        if (snapshot.phase != ImportUiPhase.READY) return
        val uri = snapshot.pickedUri ?: return
        val preview = snapshot.preview ?: return
        val validIds = preview.sessions
            .filter { it.error == null }
            .map { it.sourceId }
            .toSet()
        val chosen = snapshot.selectedSourceIds.intersect(validIds)
        if (chosen.isEmpty()) return
        val total = preview.sessions.count { it.sourceId in chosen && it.error == null }
        val policy = snapshot.duplicatePolicy

        _state.update {
            it.copy(
                phase = ImportUiPhase.IMPORTING,
                progress = ImportProgress(current = 0, total = total, sessionTitle = ""),
                result = null,
                errorMessage = null,
            )
        }
        viewModelScope.launch {
            try {
                val summary = importer.importSelected(
                    uri = uri,
                    selectedSourceIds = chosen,
                    duplicatePolicy = policy,
                    sessionActions = snapshot.sessionActions,
                    onProgress = { progress ->
                        _state.update { current ->
                            if (current.phase == ImportUiPhase.IMPORTING) {
                                current.copy(progress = progress)
                            } else {
                                current
                            }
                        }
                    },
                )
                // Re-read the package after importing so duplicate badges reflect the new DB state
                // and the user can immediately copy or skip the sessions they just imported.
                val refreshed = runCatching { importer.preview(uri) }.getOrNull()
                _state.update { current ->
                    if (current.pickedUri != uri) {
                        current
                    } else {
                        val nextPreview = refreshed ?: current.preview
                        val validAfter = nextPreview?.sessions
                            .orEmpty()
                            .filter { it.error == null }
                            .map { it.sourceId }
                            .toSet()
                        current.copy(
                            phase = ImportUiPhase.READY,
                            preview = nextPreview,
                            selectedSourceIds = current.selectedSourceIds.intersect(validAfter),
                            progress = null,
                            result = summary,
                            errorMessage = null,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { current ->
                    if (current.pickedUri != uri) {
                        current
                    } else {
                        current.copy(
                            phase = ImportUiPhase.READY,
                            progress = null,
                            errorMessage = "导入失败：${failure.message ?: failure.javaClass.simpleName}",
                        )
                    }
                }
            }
        }
    }

    private fun readableFailure(failure: Exception): String {
        val raw = failure.message?.trim().orEmpty().ifEmpty { failure.javaClass.simpleName }
        return if (raw.startsWith("无法") || raw.startsWith("这不是") ||
            raw.startsWith("不支持") || raw.startsWith("导出包")
        ) {
            raw
        } else {
            "无法读取导出包：$raw"
        }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ImportViewModel(container) as T
            }
    }
}

internal fun filterImportSessions(
    sessions: List<ImportSessionPreview>,
    query: String,
): List<ImportSessionPreview> {
    val needle = query.trim()
    if (needle.isEmpty()) return sessions
    return sessions.filter { session ->
        session.title.contains(needle, ignoreCase = true) ||
            session.sourceId.contains(needle, ignoreCase = true)
    }
}

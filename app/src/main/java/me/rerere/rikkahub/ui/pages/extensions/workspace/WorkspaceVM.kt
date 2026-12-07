package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.HuaDengSettings
import me.rerere.rikkahub.data.datastore.WorkspaceBackendType
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstallProgress

class WorkspaceVM(
    private val repository: WorkspaceRepository,
    private val terminalSessionManager: WorkspaceTerminalSessionManager,
    private val settingsStore: SettingsStore,
) : ViewModel() {
    val workspaces = repository.listFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val _workspaceBackend = MutableStateFlow(
        runCatching {
            WorkspaceBackendType.valueOf(settingsStore.settingsFlow.value.huadengSettings.workspaceBackend)
        }.getOrDefault(WorkspaceBackendType.PROOT)
    )
    val workspaceBackend: kotlinx.coroutines.flow.StateFlow<WorkspaceBackendType> = _workspaceBackend.asStateFlow()

    fun create(name: String) {
        viewModelScope.launch {
            runCatching { repository.create(name) }
        }
    }

    fun rename(workspace: WorkspaceEntity, name: String) {
        viewModelScope.launch {
            runCatching { repository.rename(workspace.id, name) }
        }
    }

    fun delete(workspace: WorkspaceEntity) {
        viewModelScope.launch {
            terminalSessionManager.closeWorkspace(workspace.root)
            repository.delete(workspace.id)
        }
    }

    fun setWorkspaceBackend(backend: WorkspaceBackendType) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                settings.copy(
                    huadengSettings = settings.huadengSettings.copy(workspaceBackend = backend.name)
                )
            }
            _workspaceBackend.value = backend
        }
    }
}

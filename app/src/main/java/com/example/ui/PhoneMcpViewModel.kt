package com.example.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ActivityLogEntry
import com.example.data.ApiKeyRecord
import com.example.data.CreatedKeyResult
import com.example.data.DeviceRegistration
import com.example.data.DeviceStatusCollector
import com.example.data.McpRepository
import com.example.data.PreferencesStore
import com.example.data.SafFileToolExecutor
import com.example.data.ToolCatalog
import com.example.data.UiState
import com.example.data.WorkerApiClient
import com.example.service.McpAgentService
import com.example.update.AppUpdater
import com.example.update.UpdateInfo
import com.example.update.UpdateUiState
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class PhoneMcpViewModel(
    private val repository: McpRepository,
    private val prefs: PreferencesStore,
    private val workerClient: WorkerApiClient,
    private val currentUserId: String,
    private val appContext: Context,
) : ViewModel() {

    private val _deviceId = MutableStateFlow<String?>(null)
    val deviceId: StateFlow<String?> = _deviceId.asStateFlow()

    private val _deviceState = MutableStateFlow<UiState<DeviceRegistration?>>(UiState.Loading)
    val deviceState: StateFlow<UiState<DeviceRegistration?>> = _deviceState.asStateFlow()

    private val _workerHealth = MutableStateFlow<String?>(null)
    val workerHealth: StateFlow<String?> = _workerHealth.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    private val _newlyCreatedKey = MutableStateFlow<CreatedKeyResult?>(null)
    val newlyCreatedKey: StateFlow<CreatedKeyResult?> = _newlyCreatedKey.asStateFlow()

    private val _localDeviceStatus = MutableStateFlow<Map<String, Any>?>(null)
    val localDeviceStatus: StateFlow<Map<String, Any>?> = _localDeviceStatus.asStateFlow()

    private val _updateState = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val updateState: StateFlow<UpdateUiState> = _updateState.asStateFlow()

    val keysState: StateFlow<UiState<List<ApiKeyRecord>>> = repository.observeApiKeys(currentUserId)
        .map<List<ApiKeyRecord>, UiState<List<ApiKeyRecord>>> { UiState.Success(it) }
        .catch { error ->
            val fsErr = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (fsErr == null && error is CancellationException) throw error
            emit(UiState.Error((fsErr ?: error).message ?: "Failed to load API keys"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = UiState.Loading,
        )

    val logsState: StateFlow<UiState<List<ActivityLogEntry>>> = repository.observeActivityLogs(currentUserId)
        .map<List<ActivityLogEntry>, UiState<List<ActivityLogEntry>>> { UiState.Success(it) }
        .catch { error ->
            val fsErr = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (fsErr == null && error is CancellationException) throw error
            emit(UiState.Error((fsErr ?: error).message ?: "Failed to load activity"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = UiState.Loading,
        )

    val allowedNotificationPackages: StateFlow<Set<String>> = prefs.allowedNotificationPackagesFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = emptySet(),
        )

    val safFolderUris: StateFlow<Set<String>> = prefs.safFolderUrisFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = emptySet(),
        )

    init {
        viewModelScope.launch {
            val id = prefs.getOrCreateDeviceId()
            _deviceId.value = id
            val cachedUrl = prefs.getWorkerUrl()
            val fcmToken = try {
                FirebaseMessaging.getInstance().token.await()
            } catch (_: Exception) {
                null
            }
            repository.ensureDeviceRegistered(id, cachedUrl, fcmToken)
                .onFailure { err ->
                    _toastMessage.value = "Sync failed: ${err.message}"
                }

            launch { refreshUpdateState(silent = true) }

            repository.observeDevice(currentUserId, id)
                .map<DeviceRegistration?, UiState<DeviceRegistration?>> { UiState.Success(it) }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    emit(UiState.Error((fsErr ?: error).message ?: "Failed to observe device"))
                }
                .collect { state ->
                    _deviceState.value = state
                    if (state is UiState.Success && state.data != null) {
                        val locEnabled = state.data.toolSwitches[ToolCatalog.GET_LOCATION] == true
                        prefs.saveLocationToolEnabled(locEnabled)
                        prefs.saveAccessEnabled(state.data.accessEnabled)
                        if (state.data.accessEnabled) {
                            McpAgentService.start(appContext, includeLocation = locEnabled)
                        } else {
                            McpAgentService.cancelScheduledRestart(appContext)
                        }
                    }
                }
        }
    }

    fun setAccessEnabled(enabled: Boolean) {
        val id = _deviceId.value ?: return
        viewModelScope.launch {
            _isBusy.value = true
            prefs.saveAccessEnabled(enabled)
            repository.updateAccessEnabled(id, enabled)
                .onSuccess {
                    if (enabled) {
                        val locEnabled = (_deviceState.value as? UiState.Success)?.data
                            ?.toolSwitches?.get(ToolCatalog.GET_LOCATION) == true
                        prefs.saveLocationToolEnabled(locEnabled)
                        McpAgentService.start(appContext, includeLocation = locEnabled)
                        repository.recordActivity("You", "access", "SUCCESS", "Turned on")
                    } else {
                        McpAgentService.stop(appContext)
                        repository.recordActivity("You", "access", "CANCELLED", "Paused")
                    }
                }
                .onFailure { err ->
                    _toastMessage.value = err.message ?: "Could not update status"
                }
            _isBusy.value = false
        }
    }

    fun setToolEnabled(toolName: String, enabled: Boolean) {
        val id = _deviceId.value ?: return
        viewModelScope.launch {
            if (toolName == ToolCatalog.GET_LOCATION) {
                prefs.saveLocationToolEnabled(enabled)
            }
            repository.updateToolSwitch(id, toolName, enabled)
                .onSuccess {
                    if (toolName == ToolCatalog.GET_LOCATION) {
                        val accessOn = (_deviceState.value as? UiState.Success)?.data?.accessEnabled == true
                        if (accessOn) {
                            McpAgentService.start(appContext, includeLocation = enabled)
                        }
                    }
                    repository.recordActivity(
                        "You",
                        toolName,
                        if (enabled) "SUCCESS" else "CANCELLED",
                        if (enabled) "Enabled" else "Disabled",
                    )
                }
                .onFailure { err ->
                    _toastMessage.value = err.message ?: "Could not update tool"
                }
        }
    }

    fun saveWorkerUrl(url: String) {
        val id = _deviceId.value ?: return
        val trimmed = url.trim().trimEnd('/')
        if (trimmed.isNotEmpty() && !trimmed.startsWith("https://")) {
            _toastMessage.value = "Server URL must start with https://"
            return
        }
        viewModelScope.launch {
            _isBusy.value = true
            prefs.saveWorkerUrl(trimmed)
            repository.updateWorkerUrl(id, trimmed)
                .onSuccess {
                    _toastMessage.value = "Server URL saved"
                    _workerHealth.value = null
                }
                .onFailure { err ->
                    _toastMessage.value = err.message ?: "Failed to save URL"
                }
            _isBusy.value = false
        }
    }

    fun pingWorkerHealth(url: String) {
        val target = url.trim().trimEnd('/')
        if (!target.startsWith("https://")) {
            _workerHealth.value = "URL must start with https://"
            return
        }
        viewModelScope.launch {
            _isBusy.value = true
            _workerHealth.value = "Checking…"
            workerClient.checkHealth(target)
                .onSuccess { res ->
                    _workerHealth.value = if (res.timestampIso != null) {
                        "${res.message} • ${res.timestampIso}"
                    } else {
                        res.message
                    }
                }
                .onFailure { err ->
                    _workerHealth.value = "Offline: ${err.message}"
                }
            _isBusy.value = false
        }
    }

    fun createKey(
        workerUrl: String,
        name: String,
        allowedTools: List<String>,
        expiresInDays: Int,
    ) {
        if (workerUrl.isBlank()) {
            _toastMessage.value = "Save your server URL on the Bridge tab first."
            return
        }
        viewModelScope.launch {
            _isBusy.value = true
            workerClient.createApiKey(workerUrl, name, allowedTools, expiresInDays)
                .onSuccess { created ->
                    _newlyCreatedKey.value = created
                    repository.recordActivity(created.name, "api_key_create", "SUCCESS", "Created key (${created.keyPrefix}…)")
                }
                .onFailure { err ->
                    _toastMessage.value = "Could not create key: ${err.message}"
                }
            _isBusy.value = false
        }
    }

    fun dismissNewlyCreatedKey() {
        _newlyCreatedKey.value = null
    }

    fun revokeKey(workerUrl: String, key: ApiKeyRecord) {
        viewModelScope.launch {
            _isBusy.value = true
            val result = if (workerUrl.isNotBlank() && workerUrl.startsWith("https://")) {
                workerClient.revokeApiKey(workerUrl, key.id)
                    .recoverCatching { repository.revokeKeyDirectly(key.id).getOrThrow() }
            } else {
                repository.revokeKeyDirectly(key.id)
            }
            result.onSuccess {
                repository.recordActivity(key.name, "api_key_revoke", "CANCELLED", "Revoked")
                _toastMessage.value = "Revoked '${key.name}'"
            }.onFailure { err ->
                _toastMessage.value = err.message ?: "Failed to revoke key"
            }
            _isBusy.value = false
        }
    }

    fun runLocalDeviceStatusCheck() {
        val status = DeviceStatusCollector.collect(appContext)
        _localDeviceStatus.value = status
        viewModelScope.launch {
            repository.recordActivity("You", "device_status", "SUCCESS", "Checked device status")
        }
    }

    fun dismissLocalDeviceStatus() {
        _localDeviceStatus.value = null
    }

    fun clearActivityLogs() {
        viewModelScope.launch {
            _isBusy.value = true
            repository.clearActivityLogs(currentUserId)
                .onSuccess { _toastMessage.value = "Log cleared" }
                .onFailure { err -> _toastMessage.value = err.message ?: "Failed to clear log" }
            _isBusy.value = false
        }
    }

    fun stopEverything(workerUrl: String) {
        val id = _deviceId.value ?: return
        viewModelScope.launch {
            _isBusy.value = true
            prefs.saveAccessEnabled(false)
            McpAgentService.stop(appContext)
            repository.stopEverything(id, workerUrl, workerClient)
                .onSuccess { summary ->
                    _toastMessage.value =
                        "Stopped: revoked ${summary.keysRevoked} keys, cancelled ${summary.commandsCancelled} requests"
                }
                .onFailure { err ->
                    _toastMessage.value = "Error stopping: ${err.message}"
                }
            _isBusy.value = false
        }
    }

    fun addAllowedNotificationApp(packageName: String) {
        val cleaned = packageName.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch {
            prefs.addAllowedNotificationPackage(cleaned)
            _toastMessage.value = "Added $cleaned"
        }
    }

    fun removeAllowedNotificationApp(packageName: String) {
        viewModelScope.launch {
            prefs.removeAllowedNotificationPackage(packageName)
            _toastMessage.value = "Removed $packageName"
        }
    }

    fun addSafFolder(uriString: String) {
        val cleaned = uriString.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch {
            prefs.addSafFolderUri(cleaned)
            val id = SafFileToolExecutor.folderIdFor(cleaned)
            _toastMessage.value = "Added folder ($id)"
        }
    }

    fun removeSafFolder(uriString: String) {
        viewModelScope.launch {
            prefs.removeSafFolderUri(uriString)
            _toastMessage.value = "Removed folder"
        }
    }

    fun checkForUpdate() {
        if (_updateState.value is UpdateUiState.Downloading) return
        viewModelScope.launch {
            refreshUpdateState(silent = false)
        }
    }

    private suspend fun refreshUpdateState(silent: Boolean) {
        _updateState.value = UpdateUiState.Checking
        AppUpdater.checkForUpdate()
            .onSuccess { info ->
                _updateState.value = if (info != null) {
                    UpdateUiState.Available(info)
                } else {
                    UpdateUiState.UpToDate
                }
            }
            .onFailure { err ->
                _updateState.value = if (silent) {
                    UpdateUiState.Idle
                } else {
                    UpdateUiState.Failed(err.message ?: "Could not check for updates")
                }
            }
    }

    fun downloadUpdate() {
        val info = (_updateState.value as? UpdateUiState.Available)?.info ?: return
        viewModelScope.launch {
            _updateState.value = UpdateUiState.Downloading(info, null)
            AppUpdater.downloadApk(appContext, info) { percent ->
                _updateState.value = UpdateUiState.Downloading(info, percent)
            }.onSuccess { file ->
                _updateState.value = UpdateUiState.ReadyToInstall(info, file)
            }.onFailure { err ->
                _updateState.value = UpdateUiState.Failed(err.message ?: "Update download failed")
            }
        }
    }

    fun onUpdateInstallerLaunched(info: UpdateInfo) {
        if (_updateState.value is UpdateUiState.ReadyToInstall) {
            _updateState.value = UpdateUiState.Available(info)
        }
    }

    fun consumeToast() {
        _toastMessage.value = null
    }
}

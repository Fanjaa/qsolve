package com.fanja.solvequiz.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fanja.solvequiz.data.AiProvider
import com.fanja.solvequiz.data.AppInfo
import com.fanja.solvequiz.data.QuizStateBus
import com.fanja.solvequiz.data.ReadMode
import com.fanja.solvequiz.data.SavedApiKey
import com.fanja.solvequiz.data.SecurePrefs
import com.fanja.solvequiz.data.TriggerMode
import com.fanja.solvequiz.network.AiClient
import com.fanja.solvequiz.service.QuizAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MainUiState(
    val selectedProvider: AiProvider = AiProvider.GEMINI,
    val savedKeys: List<SavedApiKey> = emptyList(),
    val activeKeyId: String? = null,
    val apiKeyLabelInput: String = "",
    val apiKeyInput: String = "",
    val hasSavedApiKey: Boolean = false,
    val isTestingConnection: Boolean = false,
    val connectionTestResult: String? = null,
    val connectionTestSuccess: Boolean? = null,
    val accessibilityEnabled: Boolean = false,
    val overlayPermissionGranted: Boolean = false,
    val screenCaptureReady: Boolean = false,
    val targetPackage: String = "",
    val targetAppLabel: String = "",
    val triggerMode: TriggerMode = TriggerMode.AUTO,
    val readMode: ReadMode = ReadMode.AUTO,
    val installedApps: List<AppInfo> = emptyList(),
    val overlayRunning: Boolean = false
) {
    val canStartOverlay: Boolean
        get() = hasSavedApiKey &&
            accessibilityEnabled &&
            overlayPermissionGranted &&
            targetPackage.isNotBlank() &&
            (readMode != ReadMode.OCR_ONLY || screenCaptureReady)
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val securePrefs = SecurePrefs(application)

    private val _uiState = MutableStateFlow(
        run {
            val initialProvider = securePrefs.getProvider()
            val keys = securePrefs.getKeysForProvider(initialProvider)
            val active = securePrefs.getActiveKey(initialProvider)
            MainUiState(
                selectedProvider = initialProvider,
                savedKeys = keys,
                activeKeyId = active?.id,
                apiKeyLabelInput = active?.label.orEmpty(),
                apiKeyInput = active?.key.orEmpty(),
                hasSavedApiKey = active != null,
                targetPackage = securePrefs.getTargetPackage(),
                targetAppLabel = securePrefs.getTargetAppLabel(),
                triggerMode = securePrefs.getTriggerMode(),
                readMode = securePrefs.getReadMode()
            )
        }
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        refreshPermissions()
        loadInstalledApps()

        viewModelScope.launch {
            QuizStateBus.overlayRunning.collect { running ->
                _uiState.update { it.copy(overlayRunning = running) }
            }
        }
        viewModelScope.launch {
            QuizStateBus.screenCaptureReady.collect { ready ->
                _uiState.update { it.copy(screenCaptureReady = ready) }
            }
        }
        viewModelScope.launch {
            QuizStateBus.accessibilityConnected.collect {
                refreshPermissions()
            }
        }
    }

    fun refreshPermissions() {
        val ctx = getApplication<Application>()
        val overlayGranted = Settings.canDrawOverlays(ctx)
        val accEnabled = isAccessibilityServiceEnabled() || QuizStateBus.accessibilityConnected.value
        _uiState.update {
            it.copy(
                overlayPermissionGranted = overlayGranted,
                accessibilityEnabled = accEnabled
            )
        }
    }

    fun selectProvider(provider: AiProvider) {
        securePrefs.setProvider(provider)
        val keys = securePrefs.getKeysForProvider(provider)
        val active = securePrefs.getActiveKey(provider)
        _uiState.update {
            it.copy(
                selectedProvider = provider,
                savedKeys = keys,
                activeKeyId = active?.id,
                apiKeyLabelInput = active?.label.orEmpty(),
                apiKeyInput = active?.key.orEmpty(),
                hasSavedApiKey = active != null,
                connectionTestResult = null,
                connectionTestSuccess = null
            )
        }
    }

    fun selectSavedKey(savedKey: SavedApiKey) {
        val provider = _uiState.value.selectedProvider
        securePrefs.selectActiveKey(provider, savedKey.id)
        _uiState.update {
            it.copy(
                activeKeyId = savedKey.id,
                apiKeyLabelInput = savedKey.label,
                apiKeyInput = savedKey.key,
                hasSavedApiKey = true,
                connectionTestResult = null,
                connectionTestSuccess = null
            )
        }
    }

    fun startNewKey() {
        _uiState.update {
            it.copy(
                activeKeyId = null,
                apiKeyLabelInput = "",
                apiKeyInput = "",
                connectionTestResult = null,
                connectionTestSuccess = null
            )
        }
    }

    fun deleteSavedKey(keyId: String) {
        val provider = _uiState.value.selectedProvider
        securePrefs.deleteKey(provider, keyId)
        val keys = securePrefs.getKeysForProvider(provider)
        val active = securePrefs.getActiveKey(provider)
        _uiState.update {
            it.copy(
                savedKeys = keys,
                activeKeyId = active?.id,
                apiKeyLabelInput = active?.label.orEmpty(),
                apiKeyInput = active?.key.orEmpty(),
                hasSavedApiKey = active != null,
                connectionTestResult = "API Key dihapus",
                connectionTestSuccess = false
            )
        }
    }

    fun onApiKeyLabelChanged(value: String) {
        _uiState.update { it.copy(apiKeyLabelInput = value) }
    }

    fun onApiKeyChanged(value: String) {
        _uiState.update {
            it.copy(
                apiKeyInput = value,
                connectionTestResult = null,
                connectionTestSuccess = null
            )
        }
    }

    fun addApiKey(label: String, rawKey: String) {
        val provider = _uiState.value.selectedProvider
        val key = rawKey.trim()
        if (key.isBlank()) return
        val saved = securePrefs.saveKey(
            provider = provider,
            label = label,
            rawKey = key,
            existingId = null
        )
        val keys = securePrefs.getKeysForProvider(provider)
        _uiState.update {
            it.copy(
                savedKeys = keys,
                activeKeyId = saved.id,
                apiKeyLabelInput = saved.label,
                apiKeyInput = saved.key,
                hasSavedApiKey = true,
                connectionTestResult = "\"${saved.label}\" tersimpan & aktif",
                connectionTestSuccess = true
            )
        }
    }

    fun testConnection() {
        val provider = _uiState.value.selectedProvider
        val key = securePrefs.getApiKey(provider)
        if (key.isBlank()) {
            _uiState.update {
                it.copy(
                    connectionTestResult = "Pilih atau tambah API Key terlebih dahulu",
                    connectionTestSuccess = false
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                isTestingConnection = true,
                connectionTestResult = null,
                connectionTestSuccess = null
            )
        }
        viewModelScope.launch {
            val result = AiClient.testConnection(provider, key)
            result.fold(
                onSuccess = { (modelUsed, latencyMs) ->
                    _uiState.update {
                        it.copy(
                            isTestingConnection = false,
                            connectionTestResult = "Terhubung: $modelUsed ($latencyMs ms)",
                            connectionTestSuccess = true
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isTestingConnection = false,
                            connectionTestResult = err.message ?: "Koneksi gagal",
                            connectionTestSuccess = false
                        )
                    }
                }
            )
        }
    }

    fun selectTargetApp(app: AppInfo) {
        securePrefs.setTargetApp(app.packageName, app.label)
        _uiState.update {
            it.copy(
                targetPackage = app.packageName,
                targetAppLabel = app.label
            )
        }
    }

    fun selectTriggerMode(mode: TriggerMode) {
        securePrefs.setTriggerMode(mode)
        QuizStateBus.setTriggerMode(mode)
        _uiState.update { it.copy(triggerMode = mode) }
    }

    fun selectReadMode(mode: ReadMode) {
        securePrefs.setReadMode(mode)
        _uiState.update { it.copy(readMode = mode) }
    }

    private fun loadInstalledApps() {
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) {
                val ctx = getApplication<Application>()
                val pm = ctx.packageManager
                val mainIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
                    .mapNotNull { resolveInfo ->
                        val pkg = resolveInfo.activityInfo?.packageName ?: return@mapNotNull null
                        if (pkg == ctx.packageName) return@mapNotNull null
                        val label = resolveInfo.loadLabel(pm)?.toString()?.trim().orEmpty()
                        AppInfo(
                            packageName = pkg,
                            label = label.ifEmpty { pkg }
                        )
                    }
                    .distinctBy { it.packageName }
                    .sortedBy { it.label.lowercase() }
            }
            _uiState.update { it.copy(installedApps = apps) }
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val ctx = getApplication<Application>()
        val expectedComponent = ComponentName(ctx, QuizAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        return enabledServices.split(':').any { entry ->
            ComponentName.unflattenFromString(entry) == expectedComponent
        }
    }
}

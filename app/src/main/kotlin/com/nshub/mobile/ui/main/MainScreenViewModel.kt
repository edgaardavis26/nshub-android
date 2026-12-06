package com.nshub.mobile.ui.main

import android.app.Application
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.CombatPreset
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.MissionGrade
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.service.BotForegroundService
import com.nshub.mobile.service.BotRuntimeState
import com.nshub.mobile.service.NshubAccessibilityService
import com.nshub.mobile.updater.AppUpdater
import com.nshub.mobile.updater.ReleaseInfo
import com.nshub.mobile.updater.UpdateUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainScreenViewModel(application: Application) : AndroidViewModel(application) {

    private val _config = MutableStateFlow(BotConfig.load(application))
    val config: StateFlow<BotConfig> = _config.asStateFlow()

    private val _overlayGranted = MutableStateFlow(Settings.canDrawOverlays(application))
    val overlayGranted: StateFlow<Boolean> = _overlayGranted.asStateFlow()

    private val _updateState = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val updateState: StateFlow<UpdateUiState> = _updateState.asStateFlow()

    val accessibilityConnected: StateFlow<Boolean> = NshubAccessibilityService.isConnected
    val runtimeState: StateFlow<BotRuntimeState> = BotForegroundService.runtimeState

    fun refreshPermissions() {
        _overlayGranted.value = Settings.canDrawOverlays(getApplication())
    }

    fun checkForUpdates() {
        if (_updateState.value is UpdateUiState.Checking || _updateState.value is UpdateUiState.Downloading) return
        viewModelScope.launch {
            _updateState.value = UpdateUiState.Checking
            _updateState.value = AppUpdater.checkLatestRelease()
        }
    }

    fun downloadAndInstallUpdate(release: ReleaseInfo) {
        if (_updateState.value is UpdateUiState.Downloading) return
        viewModelScope.launch {
            _updateState.value = UpdateUiState.Downloading(release, 0)
            val result = AppUpdater.downloadApk(getApplication(), release) { pct ->
                _updateState.value = UpdateUiState.Downloading(release, pct)
            }
            result.fold(
                onSuccess = { file ->
                    _updateState.value = UpdateUiState.ReadyToInstall(file, release.tagName)
                    AppUpdater.launchApkInstaller(getApplication(), file)
                },
                onFailure = { err ->
                    _updateState.value = UpdateUiState.Error(err.message ?: "Download gagal")
                },
            )
        }
    }

    fun installDownloadedApk() {
        val st = _updateState.value
        if (st is UpdateUiState.ReadyToInstall) {
            AppUpdater.launchApkInstaller(getApplication(), st.apkFile)
        }
    }

    fun setMissionMode(mode: MissionMode) = updateConfig { copy(missionMode = mode) }

    fun setCustomMissionGrade(grade: MissionGrade) = updateConfig { copy(customMissionGrade = grade) }

    fun setCustomMissionTitle(title: String) = updateConfig { copy(customMissionTitle = title) }

    fun setCombatPreset(preset: CombatPreset) = updateConfig { copy(combatPreset = preset) }

    fun setAspectMode(mode: DisplayAspectMode) = updateConfig { copy(aspectMode = mode) }

    fun setKeepScreenOn(enabled: Boolean) = updateConfig { copy(keepScreenOn = enabled) }

    fun setDimScreen(enabled: Boolean) = updateConfig { copy(dimScreenWhileRunning = enabled) }

    fun setAllowCharge(enabled: Boolean) = updateConfig { copy(allowCharge = enabled) }

    fun setChargeThreshold(percent: Int) = updateConfig {
        copy(chargeBelowCpPercent = percent.coerceIn(0, 80))
    }

    fun setCustomSlotOrder(raw: String) {
        val parsed = raw.split(",")
            .map { it.trim().uppercase() }
            .filter { it in VALID_TOKENS }
            .ifEmpty { listOf("B1", "B2", "B3", "B4", "ATTACK") }
        updateConfig { copy(customSlotOrder = parsed) }
    }

    private fun updateConfig(transform: BotConfig.() -> BotConfig) {
        val updated = _config.value.transform()
        _config.value = updated
        BotConfig.save(getApplication(), updated)
    }

    companion object {
        private val VALID_TOKENS = setOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8", "ATTACK", "CHARGE")
    }
}

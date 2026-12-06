package com.nshub.mobile.ui.main

import android.app.Application
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nshub.mobile.BuildConfig
import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.ChargeCombatScope
import com.nshub.mobile.config.CombatPreset
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.EnemyTargetPriority
import com.nshub.mobile.config.EudemonMonster
import com.nshub.mobile.config.MissionGrade
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.config.RecruitMode
import com.nshub.mobile.discord.DiscordNotifier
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

    private val _discordTestStatus = MutableStateFlow<String?>(null)
    val discordTestStatus: StateFlow<String?> = _discordTestStatus.asStateFlow()

    val accessibilityConnected: StateFlow<Boolean> = NshubAccessibilityService.isConnected
    val runtimeState: StateFlow<BotRuntimeState> = BotForegroundService.runtimeState

    init {
        // Quietly auto-check GitHub Releases on launch so user sees instant update banner when a new APK is out
        viewModelScope.launch {
            val res = AppUpdater.checkLatestRelease()
            if (res is UpdateUiState.Available) {
                _updateState.value = res
            }
        }
    }

    fun refreshPermissions() {
        _overlayGranted.value = Settings.canDrawOverlays(getApplication())
        _config.value = BotConfig.load(getApplication())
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

    fun testDiscordWebhook() {
        val url = _config.value.discordWebhookUrl.trim()
        if (!url.startsWith("https://")) {
            _discordTestStatus.value = "⚠ Masukkan Discord Webhook URL dulu (https://discord.com/api/webhooks/...)"
            return
        }
        _discordTestStatus.value = "Mengirim pesan tes ke Discord..."
        viewModelScope.launch {
            val res = DiscordNotifier.sendWebhookEmbed(
                webhookUrl = url,
                title = "✅ Tes Koneksi NSHUB Mobile v${BuildConfig.VERSION_NAME}",
                description = "Notifikasi Discord dari HP berhasil terhubung!\nLaporan selesai misi, Level Up, dan peringatan Watchdog akan dikirim ke channel ini.",
                color = 0x10B981,
            )
            _discordTestStatus.value = res.fold(
                onSuccess = { "✓ Berhasil terkirim ke Discord!" },
                onFailure = { "⚠ Gagal kirim: ${it.message ?: it.javaClass.simpleName}" },
            )
        }
    }

    // Mission & Combat
    fun setMissionMode(mode: MissionMode) = updateConfig { copy(missionMode = mode) }
    fun setCustomMissionGrade(grade: MissionGrade) = updateConfig { copy(customMissionGrade = grade) }
    fun setCustomMissionTitle(title: String) = updateConfig { copy(customMissionTitle = title) }
    fun setEudemonMonster(monster: EudemonMonster) = updateConfig { copy(eudemonMonster = monster) }
    fun setCombatPreset(preset: CombatPreset) = updateConfig { copy(combatPreset = preset) }
    fun setCombatScriptText(script: String) = updateConfig { copy(combatScriptText = script) }
    fun setEnemyTargetPriority(priority: EnemyTargetPriority) = updateConfig { copy(enemyTargetPriority = priority) }
    fun setChargeCombatScope(scope: ChargeCombatScope) = updateConfig { copy(chargeCombatScope = scope) }
    fun setAllowCharge(enabled: Boolean) = updateConfig { copy(allowCharge = enabled) }
    fun setChargeThreshold(percent: Int) = updateConfig { copy(chargeBelowCpPercent = percent.coerceIn(0, 80)) }
    fun setFinisherAttackHpPercent(percent: Int) = updateConfig { copy(finisherAttackHpPercent = percent.coerceIn(0, 45)) }
    fun setAutoClaimVillagePopups(enabled: Boolean) = updateConfig { copy(autoClaimVillagePopups = enabled) }
    fun setFleetModeEnabled(enabled: Boolean) = updateConfig { copy(fleetModeEnabled = enabled) }
    fun setFleetRunsPerChar(runs: Int) = updateConfig { copy(fleetRunsPerChar = runs.coerceIn(1, 500)) }
    fun toggleFleetSlot(slot: Int) = updateConfig {
        val next = if (slot in fleetSlots) {
            (fleetSlots - slot).ifEmpty { listOf(slot) }
        } else {
            (fleetSlots + slot).distinct().sorted()
        }
        copy(fleetSlots = next)
    }

    fun setCustomSlotOrder(raw: String) {
        val parsed = raw.split(",")
            .map { it.trim().uppercase() }
            .filter { it in VALID_TOKENS }
            .ifEmpty { listOf("B1", "B2", "B3", "B4", "ATTACK") }
        updateConfig { copy(customSlotOrder = parsed) }
    }

    fun setCustomWave12Order(raw: String) {
        val parsed = raw.split(",")
            .map { it.trim().uppercase() }
            .filter { it in VALID_TOKENS }
            .ifEmpty { listOf("ATTACK") }
        updateConfig { copy(customWave12Order = parsed) }
    }

    // Auto-Recruit
    fun setAutoRecruitFriends(enabled: Boolean) = updateConfig { copy(autoRecruitFriends = enabled) }
    fun setRecruitMode(mode: RecruitMode) = updateConfig { copy(recruitMode = mode) }
    fun setRecruitFriendNames(names: String) = updateConfig { copy(recruitFriendNames = names) }
    fun setRecruitTargetCount(count: Int) = updateConfig { copy(recruitTargetCount = count.coerceIn(1, 2)) }

    // Target Level & Watchdog
    fun setTargetLevel(level: Int) = updateConfig { copy(targetLevel = level.coerceIn(0, 100)) }
    fun setStopAtTargetLevel(enabled: Boolean) = updateConfig { copy(stopAtTargetLevel = enabled) }
    fun setTargetRuns(runs: Int) = updateConfig { copy(targetRuns = runs.coerceAtLeast(0)) }
    fun setAutoReconnectEnabled(enabled: Boolean) = updateConfig { copy(autoReconnectEnabled = enabled) }
    fun setStuckTimeoutSeconds(sec: Int) = updateConfig { copy(stuckTimeoutSeconds = sec.coerceIn(20, 300)) }
    fun setAutoRelaunchOnFreeze(enabled: Boolean) = updateConfig { copy(autoRelaunchOnFreeze = enabled) }
    fun setCharacterSlot(slot: Int) = updateConfig { copy(characterSlot = slot.coerceIn(1, 6)) }

    // Discord
    fun setDiscordWebhookUrl(url: String) = updateConfig { copy(discordWebhookUrl = url.trim()) }
    fun setDiscordReportEveryRuns(runs: Int) = updateConfig { copy(discordReportEveryRuns = runs.coerceIn(0, 200)) }
    fun setDiscordNotifyLevelUp(enabled: Boolean) = updateConfig { copy(discordNotifyLevelUp = enabled) }
    fun setDiscordNotifyStuck(enabled: Boolean) = updateConfig { copy(discordNotifyStuck = enabled) }
    fun setDiscordIncludeScreenshot(enabled: Boolean) = updateConfig { copy(discordIncludeScreenshot = enabled) }
    fun setDiscordRemoteEnabled(enabled: Boolean) = updateConfig { copy(discordRemoteEnabled = enabled) }
    fun setDiscordBotToken(token: String) = updateConfig { copy(discordBotToken = token.trim()) }
    fun setDiscordChannelId(channelId: String) = updateConfig { copy(discordChannelId = channelId.trim()) }

    // Display & Battery
    fun setAspectMode(mode: DisplayAspectMode) = updateConfig { copy(aspectMode = mode) }
    fun setKeepScreenOn(enabled: Boolean) = updateConfig { copy(keepScreenOn = enabled) }
    fun setDimScreen(enabled: Boolean) = updateConfig { copy(dimScreenWhileRunning = enabled) }
    fun setLoopIntervalMs(ms: Long) = updateConfig { copy(loopIntervalMs = ms.coerceIn(12L, 400L)) }

    private fun updateConfig(transform: BotConfig.() -> BotConfig) {
        val updated = _config.value.transform()
        _config.value = updated
        BotConfig.save(getApplication(), updated)
    }

    companion object {
        private val VALID_TOKENS = setOf(
            "B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8",
            "T1", "T2", "T3", "T4", "T5", "T6", "T7", "T8", "TALENT",
            "ATTACK", "CHARGE",
        )
    }
}

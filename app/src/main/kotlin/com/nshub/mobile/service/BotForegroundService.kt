package com.nshub.mobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.nshub.mobile.MainActivity
import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.discord.DiscordNotifier
import com.nshub.mobile.discord.DiscordRemoteCallbacks
import com.nshub.mobile.discord.DiscordRemoteController
import com.nshub.mobile.engine.MissionRunner
import com.nshub.mobile.engine.RecoveryActions
import com.nshub.mobile.engine.RoiProfileStat
import com.nshub.mobile.engine.RunnerEvent
import com.nshub.mobile.engine.RunnerMetrics
import com.nshub.mobile.engine.SelfLearningBrain
import com.nshub.mobile.engine.TapDispatcher
import com.nshub.mobile.overlay.FloatingHudController
import com.nshub.mobile.vision.AssetTemplateStore
import com.nshub.mobile.vision.MissionOcrParser
import com.nshub.mobile.vision.MlKitScreenTextOcr
import com.nshub.mobile.vision.RgbFrame
import com.nshub.mobile.vision.Roi
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class BotRuntimeState(
    val overlayActive: Boolean = false,
    val running: Boolean = false,
    val dimActive: Boolean = false,
    val templatesLoaded: Int = 0,
    val metrics: RunnerMetrics = RunnerMetrics(),
    val roiTopProfiles: List<RoiProfileStat> = emptyList(),
)

/**
 * Foreground service hosting MediaProjection capture, the pure-Kotlin MissionRunner loop,
 * draggable Floating HUD Overlay, Auto-Reconnect relauncher, Self-Learning Brain, and Discord Bot.
 */
class BotForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureManager: ScreenCaptureManager? = null
    private var hudController: FloatingHudController? = null
    private var templateStore: AssetTemplateStore? = null
    private var ocrEngine: MlKitScreenTextOcr? = null
    private var brain: SelfLearningBrain? = null
    private var runner: MissionRunner? = null
    private var discordRemote: DiscordRemoteController? = null
    private var loopJob: Job? = null

    @Volatile
    private var isRunningBot: Boolean = false

    @Volatile
    private var dimEnabled: Boolean = false

    @Volatile
    private var lastCapturedFrame: RgbFrame? = null

    private var lastStuckDiscordSentMs: Long = 0L
    private var lastReportedRunMilestone: Int = 0
    private val asyncHudOcrBusy = AtomicBoolean(false)
    private var lastHudPushAtMs: Long = 0L
    private var lastPushedAction: String = ""
    private var lastPushedRuns: Int = -1
    private var lastPushedTurn: Int = -1
    private var lastPushedRunning: Boolean = false
    private var lastPushedDim: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownAndStop()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_RUN -> {
                toggleBotRunning()
                return START_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (data == null) {
                    shutdownAndStop()
                    return START_NOT_STICKY
                }
                startForegroundCompat()
                initializeEngine(resultCode, data)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val channelId = "nshub_mobile_bot"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            channelId,
            "NSHUB Mobile Auto-Farming",
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BotForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("NSHUB Mobile Aktif")
            .setContentText("Floating HUD siap di atas Ninja Saga")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun initializeEngine(resultCode: Int, data: Intent) {
        val cfg = BotConfig.load(this)
        dimEnabled = cfg.dimScreenWhileRunning
        lastStuckDiscordSentMs = 0L
        lastReportedRunMilestone = 0

        val store = templateStore ?: AssetTemplateStore.loadFromAssets(this).also { templateStore = it }
        val ocr = ocrEngine ?: MlKitScreenTextOcr().also { ocrEngine = it }
        val br = brain ?: SelfLearningBrain(File(filesDir, "nshub_brain.json")).also { brain = it }
        val r = runner ?: MissionRunner(
            templates = store,
            ocr = ocr,
            brain = br,
            asyncHudXpTrigger = { fullFrame, vp, cfgSnap ->
                if (asyncHudOcrBusy.compareAndSet(false, true)) {
                    scope.launch(Dispatchers.Default) {
                        try {
                            val lines = ocr.recognizeOutlinedTextLines(fullFrame, vp, Roi(12, 0, 134, 48))
                            val reading = MissionOcrParser.parseHudXpAndLevel(lines)
                            if (reading != null) {
                                runner?.applyAsyncHudXpReading(reading, cfgSnap)
                            }
                        } catch (_: Throwable) {
                        } finally {
                            asyncHudOcrBusy.set(false)
                        }
                    }
                }
            },
        ).also { runner = it }
        r.resetSession()

        captureManager?.stop()
        val cap = ScreenCaptureManager(this) {
            shutdownAndStop()
        }
        if (!cap.start(resultCode, data)) {
            shutdownAndStop()
            return
        }
        captureManager = cap

        hudController?.hide()
        val hud = FloatingHudController(
            context = this,
            onToggleRun = { toggleBotRunning() },
            onStopService = { shutdownAndStop() },
            onToggleDim = {
                dimEnabled = !dimEnabled
                pushState()
            },
        )
        hud.show(keepScreenOn = cfg.keepScreenOn)
        hudController = hud

        discordRemote?.stop()
        val remote = DiscordRemoteController(
            scope = scope,
            callbacks = object : DiscordRemoteCallbacks {
                override fun currentConfig(): BotConfig = BotConfig.load(this@BotForegroundService)

                override fun updateConfig(transform: BotConfig.() -> BotConfig) {
                    val updated = BotConfig.load(this@BotForegroundService).transform()
                    BotConfig.save(this@BotForegroundService, updated)
                    pushState()
                }

                override fun currentMetrics(): RunnerMetrics {
                    val c = BotConfig.load(this@BotForegroundService)
                    return runner?.metrics(c) ?: RunnerMetrics()
                }

                override fun isRunning(): Boolean = isRunningBot

                override fun isDimActive(): Boolean = dimEnabled

                override fun setRunning(running: Boolean) {
                    isRunningBot = running
                    if (running) captureManager?.ensureOrientationMatchesScreen()
                    pushState()
                }

                override fun setDim(enabled: Boolean) {
                    dimEnabled = enabled
                    pushState()
                }

                override fun triggerReconnect() {
                    runner?.resetRecoveryState()
                    relaunchNinjaSagaApp()
                    pushState()
                }

                override fun requestStopService() {
                    shutdownAndStop()
                }

                override fun captureLatestFrame(): RgbFrame? =
                    captureManager?.getLatestFrame() ?: lastCapturedFrame

                override fun roiReport(): String = brain?.formatRoiReport() ?: "Belum ada data ROI."

                override fun brainReport(): String = brain?.formatBrainReport() ?: "Belum ada data Brain."
            },
        )
        remote.start()
        discordRemote = remote

        isRunningBot = false
        pushState()
        startWorkerLoop()
    }

    private fun toggleBotRunning() {
        isRunningBot = !isRunningBot
        if (isRunningBot) {
            captureManager?.ensureOrientationMatchesScreen()
        }
        pushState()
    }

    private fun startWorkerLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            var orientationCheckCounter = 0
            var lastProcessedFrameSeq = -1
            var lastStepCompletedMs = 0L

            while (isActive) {
                val cfg = BotConfig.load(this@BotForegroundService)
                if (!isRunningBot) {
                    delay(180L)
                    continue
                }
                val cap = captureManager
                val r = runner
                val acc = NshubAccessibilityService.instance
                if (cap == null || r == null) {
                    delay(200L)
                    continue
                }
                if (acc == null) {
                    val m = r.metrics(cfg).copy(lastAction = "Aktifkan Accessibility dulu!")
                    pushState(m, force = true)
                    delay(500L)
                    continue
                }

                val loopStartNs = System.nanoTime()
                var postDelayOverrideMs: Long? = null

                try {
                    // DisplayListener already handles instant rotation; fallback-check only once every ~1s!
                    if (orientationCheckCounter++ % 40 == 0) {
                        cap.ensureOrientationMatchesScreen()
                    }
                    val curSeq = cap.capturedFrameCount()
                    val nowMs = System.currentTimeMillis()
                    if (curSeq == lastProcessedFrameSeq && (nowMs - lastStepCompletedMs) < 95L) {
                        delay(8L)
                        continue
                    }

                    val frame = cap.getLatestFrame()
                    if (frame != null) {
                        lastProcessedFrameSeq = curSeq
                        lastCapturedFrame = frame
                        val (physW, physH) = cap.physicalScreenSize()
                        val scaleX = if (frame.width > 0 && physW > 0) physW.toFloat() / frame.width.toFloat() else 1f
                        val scaleY = if (frame.height > 0 && physH > 0) physH.toFloat() / frame.height.toFloat() else 1f
                        val tapper = TapDispatcher { sx, sy -> acc.tap(sx * scaleX, sy * scaleY) }
                        val recovery = object : RecoveryActions {
                            override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean =
                                acc.swipe(x1 * scaleX, y1 * scaleY, x2 * scaleX, y2 * scaleY)

                            override fun pressBack(): Boolean = acc.pressBack()
                        }
                        val stepRes = r.step(frame, cfg, tapper, recovery)
                        lastStepCompletedMs = System.currentTimeMillis()
                        val m = r.metrics(cfg)
                        handleRunnerEvents(stepRes.events, cfg, m, frame)

                        if (cfg.targetRuns > 0 && m.runsCompleted >= cfg.targetRuns) {
                            isRunningBot = false
                            pushState(m, force = true)
                        } else {
                            pushState(m, force = stepRes.tapped || stepRes.events.isNotEmpty())
                        }

                        // After focusing an enemy, allow 42ms so the 20ms gesture finishes & game updates target before casting!
                        if (stepRes.tapped && stepRes.action.startsWith("target_enemy_")) {
                            postDelayOverrideMs = 42L
                        }
                    } else {
                        val (cw, ch) = cap.currentCaptureSize()
                        val err = cap.lastError
                        val msg = if (!err.isNullOrBlank()) {
                            "Capture: $err"
                        } else {
                            "Menunggu frame (${cw}x${ch}, f=${cap.capturedFrameCount()})..."
                        }
                        pushState(r.metrics(cfg).copy(lastAction = msg))
                    }
                } catch (t: Throwable) {
                    pushState(r.metrics(cfg).copy(lastAction = "Err: ${t.javaClass.simpleName}: ${t.message}"), force = true)
                }

                val elapsedMs = (System.nanoTime() - loopStartNs) / 1_000_000L
                val waitMs = postDelayOverrideMs ?: (cfg.loopIntervalMs - elapsedMs).coerceAtLeast(6L)
                delay(waitMs)
            }
        }
    }

    private fun handleRunnerEvents(
        events: List<RunnerEvent>,
        cfg: BotConfig,
        metrics: RunnerMetrics,
        frame: RgbFrame,
    ) {
        if (events.isEmpty()) return
        val webhook = cfg.discordWebhookUrl.trim()

        for (ev in events) {
            when (ev) {
                is RunnerEvent.MissionCompleted -> {
                    val interval = cfg.discordReportEveryRuns
                    if (webhook.isNotEmpty() &&
                        interval > 0 &&
                        ev.runsCompleted > 0 &&
                        ev.runsCompleted != lastReportedRunMilestone &&
                        ev.runsCompleted % interval == 0
                    ) {
                        lastReportedRunMilestone = ev.runsCompleted
                        val snap = if (cfg.discordIncludeScreenshot) frame else null
                        sendDiscordAsync(
                            webhookUrl = webhook,
                            title = "✅ Laporan Farming NSHUB (#${ev.runsCompleted} Misi)",
                            description = DiscordNotifier.formatStatusDescription(cfg, metrics, isRunningBot),
                            color = 0x10B981,
                            frame = snap,
                        )
                    }
                }

                is RunnerEvent.LevelUp -> {
                    if (webhook.isNotEmpty() && cfg.discordNotifyLevelUp) {
                        val lvText = ev.newLevel?.let { "Lv $it" } ?: "Level Baru"
                        val snap = if (cfg.discordIncludeScreenshot) frame else null
                        sendDiscordAsync(
                            webhookUrl = webhook,
                            title = "🎉 LEVEL UP! Mencapai $lvText",
                            description = DiscordNotifier.formatStatusDescription(
                                cfg,
                                metrics,
                                isRunningBot,
                                extraNote = "Karakter berhasil naik ke **$lvText**!",
                            ),
                            color = 0xF59E0B,
                            frame = snap,
                        )
                    }
                }

                is RunnerEvent.ReconnectTriggered -> {
                    val now = System.currentTimeMillis()
                    if (webhook.isNotEmpty() && cfg.discordNotifyStuck && (now - lastStuckDiscordSentMs) >= 120_000L) {
                        lastStuckDiscordSentMs = now
                        val snap = if (cfg.discordIncludeScreenshot) frame else null
                        sendDiscordAsync(
                            webhookUrl = webhook,
                            title = "🔄 Auto-Reconnect Dipicu",
                            description = DiscordNotifier.formatStatusDescription(
                                cfg,
                                metrics,
                                isRunningBot,
                                extraNote = "Terdeteksi disconnect/login: **${ev.reason}**",
                            ),
                            color = 0x38BDF8,
                            frame = snap,
                        )
                    }
                }

                is RunnerEvent.StuckAlert -> {
                    val now = System.currentTimeMillis()
                    if (webhook.isNotEmpty() && cfg.discordNotifyStuck && (now - lastStuckDiscordSentMs) >= 180_000L) {
                        lastStuckDiscordSentMs = now
                        val snap = if (cfg.discordIncludeScreenshot) frame else null
                        sendDiscordAsync(
                            webhookUrl = webhook,
                            title = "⚠️ Watchdog Anti-Stuck (Lv ${ev.recoveryLevel})",
                            description = DiscordNotifier.formatStatusDescription(
                                cfg,
                                metrics,
                                isRunningBot,
                                extraNote = ev.detail,
                            ),
                            color = 0xEF4444,
                            frame = snap,
                        )
                    }
                }

                is RunnerEvent.RelaunchGameRequested -> {
                    relaunchNinjaSagaApp()
                }

                is RunnerEvent.SwitchCharacterRequested -> {
                    val updated = cfg.copy(characterSlot = ev.nextSlot)
                    BotConfig.save(this@BotForegroundService, updated)
                    if (webhook.isNotEmpty()) {
                        sendDiscordAsync(
                            webhookUrl = webhook,
                            title = "🔁 Fleet Mode — Pindah ke Slot Karakter ${ev.nextSlot}",
                            description = DiscordNotifier.formatStatusDescription(updated, metrics, isRunningBot, extraNote = ev.reason),
                            color = 0x38BDF8,
                            frame = if (cfg.discordIncludeScreenshot) frame else null,
                        )
                    }
                    runner?.resetRecoveryState()
                    relaunchNinjaSagaApp()
                }

                is RunnerEvent.TargetReached -> {
                    isRunningBot = false
                    if (webhook.isNotEmpty()) {
                        val snap = if (cfg.discordIncludeScreenshot) frame else null
                        sendDiscordAsync(
                            webhookUrl = webhook,
                            title = "🏆 Target Farming Tercapai!",
                            description = DiscordNotifier.formatStatusDescription(
                                cfg,
                                metrics,
                                running = false,
                                extraNote = "**${ev.reason}** — Bot otomatis dijeda.",
                            ),
                            color = 0x22C55E,
                            frame = snap,
                        )
                    }
                }
            }
        }
    }

    private fun sendDiscordAsync(
        webhookUrl: String,
        title: String,
        description: String,
        color: Int,
        frame: RgbFrame?,
    ) {
        scope.launch(Dispatchers.IO) {
            val jpeg = DiscordNotifier.encodeFrameToJpeg(frame)
            DiscordNotifier.sendWebhookEmbed(
                webhookUrl = webhookUrl,
                title = title,
                description = description,
                color = color,
                jpegBytes = jpeg,
            )
        }
    }

    private fun relaunchNinjaSagaApp(): Boolean {
        return try {
            val pm = packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(launcherIntent, 0)
            val match = resolved.firstOrNull { info ->
                val pkg = info.activityInfo.packageName.lowercase()
                val label = info.loadLabel(pm).toString().lowercase()
                pkg != packageName && (pkg.contains("ninjasaga") || label.contains("ninja saga"))
            }
            val targetPkg = match?.activityInfo?.packageName ?: return false
            val launch = pm.getLaunchIntentForPackage(targetPkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            } ?: return false
            startActivity(launch)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun pushState(overrideMetrics: RunnerMetrics? = null, force: Boolean = false) {
        val cfg = BotConfig.load(this)
        val m = overrideMetrics ?: runner?.metrics(cfg) ?: RunnerMetrics()
        val now = System.currentTimeMillis()
        val changed = force ||
            m.lastAction != lastPushedAction ||
            m.runsCompleted != lastPushedRuns ||
            m.turnNumber != lastPushedTurn ||
            isRunningBot != lastPushedRunning ||
            dimEnabled != lastPushedDim
        if (!changed && (now - lastHudPushAtMs) < 220L) {
            return
        }
        lastHudPushAtMs = now
        lastPushedAction = m.lastAction
        lastPushedRuns = m.runsCompleted
        lastPushedTurn = m.turnNumber
        lastPushedRunning = isRunningBot
        lastPushedDim = dimEnabled

        val st = BotRuntimeState(
            overlayActive = hudController != null,
            running = isRunningBot,
            dimActive = dimEnabled,
            templatesLoaded = templateStore?.size() ?: 0,
            metrics = m,
            roiTopProfiles = brain?.topRoiProfiles(5).orEmpty(),
        )
        _runtimeState.value = st
        hudController?.update(isRunningBot, m, dimEnabled)
    }

    private fun shutdownAndStop() {
        cleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        isRunningBot = false
        loopJob?.cancel()
        loopJob = null
        discordRemote?.stop()
        discordRemote = null
        hudController?.hide()
        hudController = null
        captureManager?.stop()
        captureManager = null
        ocrEngine?.close()
        ocrEngine = null
        lastCapturedFrame = null
        _runtimeState.value = BotRuntimeState()
        scope.cancel()
    }

    companion object {
        const val ACTION_START = "com.nshub.mobile.action.START"
        const val ACTION_STOP = "com.nshub.mobile.action.STOP"
        const val ACTION_TOGGLE_RUN = "com.nshub.mobile.action.TOGGLE_RUN"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val NOTIFICATION_ID = 7801

        private val _runtimeState = MutableStateFlow(BotRuntimeState())
        val runtimeState: StateFlow<BotRuntimeState> = _runtimeState.asStateFlow()
    }
}

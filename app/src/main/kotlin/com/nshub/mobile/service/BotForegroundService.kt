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
import com.nshub.mobile.engine.MissionRunner
import com.nshub.mobile.engine.RunnerMetrics
import com.nshub.mobile.engine.TapDispatcher
import com.nshub.mobile.overlay.FloatingHudController
import com.nshub.mobile.vision.AssetTemplateStore
import com.nshub.mobile.vision.MlKitScreenTextOcr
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
)

/**
 * Foreground service hosting MediaProjection capture, the pure-Kotlin MissionRunner loop,
 * and the draggable Floating HUD Overlay.
 */
class BotForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureManager: ScreenCaptureManager? = null
    private var hudController: FloatingHudController? = null
    private var templateStore: AssetTemplateStore? = null
    private var ocrEngine: MlKitScreenTextOcr? = null
    private var runner: MissionRunner? = null
    private var loopJob: Job? = null

    @Volatile
    private var isRunningBot: Boolean = false

    @Volatile
    private var dimEnabled: Boolean = false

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

        val store = templateStore ?: AssetTemplateStore.loadFromAssets(this).also { templateStore = it }
        val ocr = ocrEngine ?: MlKitScreenTextOcr().also { ocrEngine = it }
        val r = runner ?: MissionRunner(store, ocr = ocr).also { runner = it }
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
            while (isActive) {
                val cfg = BotConfig.load(this@BotForegroundService)
                if (!isRunningBot) {
                    delay(220L)
                    continue
                }
                val cap = captureManager
                val r = runner
                val acc = NshubAccessibilityService.instance
                if (cap == null || r == null) {
                    delay(250L)
                    continue
                }
                if (acc == null) {
                    val m = r.metrics(cfg).copy(lastAction = "Aktifkan Accessibility dulu!")
                    pushState(m)
                    delay(600L)
                    continue
                }

                try {
                    cap.ensureOrientationMatchesScreen()
                    val frame = cap.getLatestFrame()
                    if (frame != null) {
                        val (physW, physH) = cap.physicalScreenSize()
                        val scaleX = if (frame.width > 0 && physW > 0) physW.toFloat() / frame.width.toFloat() else 1f
                        val scaleY = if (frame.height > 0 && physH > 0) physH.toFloat() / frame.height.toFloat() else 1f
                        val tapper = TapDispatcher { sx, sy -> acc.tap(sx * scaleX, sy * scaleY) }
                        r.step(frame, cfg, tapper)
                        val m = r.metrics(cfg)
                        if (cfg.targetRuns > 0 && m.runsCompleted >= cfg.targetRuns) {
                            isRunningBot = false
                        }
                        pushState(m)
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
                    pushState(r.metrics(cfg).copy(lastAction = "Err: ${t.javaClass.simpleName}: ${t.message}"))
                }
                delay(cfg.loopIntervalMs)
            }
        }
    }

    private fun pushState(overrideMetrics: RunnerMetrics? = null) {
        val cfg = BotConfig.load(this)
        val m = overrideMetrics ?: runner?.metrics(cfg) ?: RunnerMetrics()
        val st = BotRuntimeState(
            overlayActive = hudController != null,
            running = isRunningBot,
            dimActive = dimEnabled,
            templatesLoaded = templateStore?.size() ?: 0,
            metrics = m,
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
        hudController?.hide()
        hudController = null
        captureManager?.stop()
        captureManager = null
        ocrEngine?.close()
        ocrEngine = null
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

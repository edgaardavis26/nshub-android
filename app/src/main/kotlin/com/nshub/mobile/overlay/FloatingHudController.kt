package com.nshub.mobile.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.nshub.mobile.engine.RunnerMetrics
import com.nshub.mobile.engine.XpProgressTracker
import kotlin.math.abs

/**
 * Draggable Floating HUD Overlay designed to sit cleanly in the Ninja Saga blackbar / screen edge
 * without blocking gameplay controls. Displays live Level, XP%, Target Level ETA, Team count,
 * Run stats, Start/Pause, Minimize to tiny "NS" bubble, Stop, and optional battery-saving Dim curtain.
 */
class FloatingHudController(
    private val context: Context,
    private val onToggleRun: () -> Unit,
    private val onStopService: () -> Unit,
    private val onToggleDim: () -> Unit,
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: LinearLayout? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var dimView: View? = null

    private var titleText: TextView? = null
    private var statusText: TextView? = null
    private var xpEtaText: TextView? = null
    private var statsText: TextView? = null
    private var runButton: TextView? = null
    private var dimButton: TextView? = null
    private var bodyContainer: LinearLayout? = null
    private var miniButton: TextView? = null

    private var minimized: Boolean = false
    private var dimActive: Boolean = false

    fun show(keepScreenOn: Boolean) {
        mainHandler.post {
            if (rootView != null) return@post
            val dp = context.resources.displayMetrics.density

            var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            if (keepScreenOn) {
                flags = flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            }

            val dm = context.resources.displayMetrics
            val shortSide = minOf(dm.widthPixels, dm.heightPixels)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT,
            ).apply {
                // Spawn cleanly near bottom-left (never obscures Ninja Saga's top-left Lv/HP/CP/XP HUD!)
                gravity = Gravity.TOP or Gravity.START
                x = (6 * dp).toInt()
                y = (shortSide - 124 * dp).toInt().coerceAtLeast((150 * dp).toInt())
            }
            hudParams = params

            val cardBg = GradientDrawable().apply {
                setColor(Color.argb(232, 15, 23, 42))
                cornerRadius = 12 * dp
                setStroke((1.2f * dp).toInt(), Color.argb(210, 56, 189, 248))
            }

            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg
                setPadding((8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
            }

            // Header bar (draggable)
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val title = TextView(context).apply {
                text = "⚡ NSHUB"
                setTextColor(Color.rgb(56, 189, 248))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            titleText = title

            val minBtn = makeChip("—", Color.rgb(51, 65, 85), Color.WHITE, dp) {
                toggleMinimize()
            }.apply {
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.marginStart = (8 * dp).toInt()
                layoutParams = lp
            }
            miniButton = minBtn

            header.addView(title)
            header.addView(minBtn)

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.topMargin = (4 * dp).toInt()
                layoutParams = lp
            }
            bodyContainer = body

            val st = TextView(context).apply {
                text = "Siap · Tekan ▶"
                setTextColor(Color.rgb(226, 232, 240))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                maxWidth = (224 * dp).toInt()
                maxLines = 2
            }
            statusText = st

            val xpLine = TextView(context).apply {
                text = ""
                setTextColor(Color.rgb(52, 211, 153))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxWidth = (224 * dp).toInt()
                maxLines = 1
                visibility = View.GONE
            }
            xpEtaText = xpLine

            val stats = TextView(context).apply {
                text = "Run: 0 · Avg: --"
                setTextColor(Color.rgb(148, 163, 184))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                maxWidth = (224 * dp).toInt()
            }
            statsText = stats

            val controls = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.topMargin = (5 * dp).toInt()
                layoutParams = lp
            }

            val playBtn = makeChip("▶ Mulai", Color.rgb(16, 185, 129), Color.WHITE, dp) {
                onToggleRun()
            }
            runButton = playBtn

            val dimBtn = makeChip("🌙", Color.rgb(51, 65, 85), Color.WHITE, dp) {
                onToggleDim()
            }.apply {
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.marginStart = (5 * dp).toInt()
                layoutParams = lp
            }
            dimButton = dimBtn

            val stopBtn = makeChip("✕", Color.rgb(220, 38, 38), Color.WHITE, dp) {
                onStopService()
            }.apply {
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.marginStart = (5 * dp).toInt()
                layoutParams = lp
            }

            controls.addView(playBtn)
            controls.addView(dimBtn)
            controls.addView(stopBtn)

            body.addView(st)
            body.addView(xpLine)
            body.addView(stats)
            body.addView(controls)

            container.addView(header)
            container.addView(body)

            attachDragListener(container, params)
            wm.addView(container, params)
            rootView = container
        }
    }

    fun update(running: Boolean, metrics: RunnerMetrics, dimEnabled: Boolean) {
        mainHandler.post {
            dimActive = dimEnabled
            statusText?.text = metrics.lastAction

            // Live Level, XP% & ETA Target Level line
            val xp = metrics.xpProgress
            if (xp.currentLevel != null) {
                val pctStr = xp.xpPercent?.let { String.format("%.1f%%", it) } ?: ""
                val targetPart = if (xp.targetLevel != null) {
                    val etaPart = xp.etaSeconds?.let { XpProgressTracker.formatDurationShort(it) }
                    val runsPart = xp.runsRemainingToTarget?.let { "${it}r" }
                    val detail = listOfNotNull(runsPart, etaPart).joinToString("·")
                    if (detail.isNotEmpty()) " → Lv${xp.targetLevel} ($detail)" else " → Lv${xp.targetLevel}"
                } else {
                    ""
                }
                xpEtaText?.apply {
                    text = "Lv${xp.currentLevel} $pctStr$targetPart"
                    visibility = View.VISIBLE
                }
            } else {
                xpEtaText?.visibility = View.GONE
            }

            val avgStr = XpProgressTracker.formatDurationShort(metrics.avgRunSeconds)
            val xpStr = if (metrics.xpPerHour > 0) " · ${XpProgressTracker.formatCompactXp(metrics.xpPerHour.toLong())}/j" else ""
            val teamStr = metrics.teamCount?.let { " · 👥$it/${metrics.teamMax}" } ?: ""
            val scanStr = if (metrics.lastScanMs > 0) " · ${metrics.lastScanMs}ms" else ""
            statsText?.text = "Run ${metrics.runsCompleted} · Avg $avgStr$xpStr$teamStr$scanStr"

            runButton?.apply {
                text = if (running) "⏸ Jeda" else "▶ Mulai"
                background = chipBg(
                    if (running) Color.rgb(245, 158, 11) else Color.rgb(16, 185, 129),
                    context.resources.displayMetrics.density,
                )
            }
            dimButton?.background = chipBg(
                if (dimEnabled) Color.rgb(99, 102, 241) else Color.rgb(51, 65, 85),
                context.resources.displayMetrics.density,
            )
            titleText?.text = if (minimized) {
                val lvMini = xp.currentLevel?.let { " L$it" } ?: ""
                if (running) "⚡ ON$lvMini" else "⚡ NS$lvMini"
            } else {
                if (running) "⚡ NSHUB · ON" else "⚡ NSHUB"
            }

            setDimCurtain(dimEnabled)
        }
    }

    fun hide() {
        mainHandler.post {
            setDimCurtain(false)
            rootView?.let { v ->
                try {
                    wm.removeView(v)
                } catch (_: Throwable) {
                }
            }
            rootView = null
            hudParams = null
        }
    }

    private fun toggleMinimize() {
        minimized = !minimized
        bodyContainer?.visibility = if (minimized) View.GONE else View.VISIBLE
        miniButton?.text = if (minimized) "+" else "—"
        titleText?.text = if (minimized) "⚡ NS" else "⚡ NSHUB"
    }

    private fun setDimCurtain(enable: Boolean) {
        if (enable && dimView == null) {
            val curtain = View(context).apply {
                setBackgroundColor(Color.argb(195, 0, 0, 0))
            }
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            )
            try {
                wm.addView(curtain, p)
                dimView = curtain
                val hud = rootView
                val hp = hudParams
                if (hud != null && hp != null) {
                    wm.removeView(hud)
                    wm.addView(hud, hp)
                }
            } catch (_: Throwable) {
            }
        } else if (!enable && dimView != null) {
            try {
                wm.removeView(dimView)
            } catch (_: Throwable) {
            }
            dimView = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(view: View, params: WindowManager.LayoutParams) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var dragged = false

        view.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (abs(dx) > 4 || abs(dy) > 4) dragged = true
                    params.x = initX + dx
                    params.y = initY + dy
                    try {
                        wm.updateViewLayout(view, params)
                    } catch (_: Throwable) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged && minimized) toggleMinimize()
                    true
                }
                else -> false
            }
        }
    }

    private fun makeChip(
        label: String,
        bgColor: Int,
        fgColor: Int,
        dp: Float,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(fgColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.DEFAULT_BOLD
        background = chipBg(bgColor, dp)
        setPadding((7 * dp).toInt(), (4 * dp).toInt(), (7 * dp).toInt(), (4 * dp).toInt())
        setOnClickListener { onClick() }
    }

    private fun chipBg(color: Int, dp: Float): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = 7 * dp
    }
}

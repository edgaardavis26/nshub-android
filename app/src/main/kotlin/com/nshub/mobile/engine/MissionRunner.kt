package com.nshub.mobile.engine

import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.EnemyTargetPriority
import com.nshub.mobile.config.MissionGrade
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.config.RecruitMode
import com.nshub.mobile.vision.AssetTemplateStore
import com.nshub.mobile.vision.BattleAnalyzer
import com.nshub.mobile.vision.DetectedEnemy
import com.nshub.mobile.vision.ExamMinigameSolver
import com.nshub.mobile.vision.GrayIntegralImage
import com.nshub.mobile.vision.MatchResult
import com.nshub.mobile.vision.MissionOcrParser
import com.nshub.mobile.vision.NoOpScreenTextOcr
import com.nshub.mobile.vision.OcrLine
import com.nshub.mobile.vision.RgbFrame
import com.nshub.mobile.vision.Roi
import com.nshub.mobile.vision.ScreenTextOcr
import com.nshub.mobile.vision.StageViewport
import com.nshub.mobile.vision.TemplateMatcher
import com.nshub.mobile.vision.VillagePopupHandler
import kotlin.math.abs

fun interface TapDispatcher {
    fun tap(screenX: Float, screenY: Float): Boolean
}

interface RecoveryActions {
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean = false
    fun pressBack(): Boolean = false
}

sealed interface RunnerEvent {
    data class MissionCompleted(val runsCompleted: Int, val lastRunSeconds: Double?) : RunnerEvent
    data class LevelUp(val newLevel: Int?) : RunnerEvent
    data class ReconnectTriggered(val reason: String) : RunnerEvent
    data class StuckAlert(val stuckSeconds: Int, val recoveryLevel: Int, val detail: String) : RunnerEvent
    data class RelaunchGameRequested(val reason: String) : RunnerEvent
    data class SwitchCharacterRequested(val nextSlot: Int, val reason: String) : RunnerEvent
    data class TargetReached(val reason: String) : RunnerEvent
}

data class RunnerStepResult(
    val action: String,
    val statusText: String,
    val tapped: Boolean = false,
    val tapCanonicalX: Float? = null,
    val tapCanonicalY: Float? = null,
    val tapScreenX: Float? = null,
    val tapScreenY: Float? = null,
    val score: Float = 0f,
    val events: List<RunnerEvent> = emptyList(),
)

data class RunnerMetrics(
    val runsCompleted: Int = 0,
    val battleNumber: Int = 0,
    val turnNumber: Int = 0,
    val lastRunSeconds: Double? = null,
    val avgRunSeconds: Double? = null,
    val xpPerHour: Int = 0,
    val hpPercent: Int? = null,
    val cpPercent: Int? = null,
    val teamCount: Int? = null,
    val teamMax: Int = 2,
    val aliveEnemies: Int = 0,
    val focusedEnemyLabel: String = "",
    val recoveriesCount: Int = 0,
    val stuckSeconds: Int = 0,
    val xpProgress: XpProgressSnapshot = XpProgressSnapshot(),
    val lastAction: String = "Siap",
    val viewportSummary: String = "--",
    val lastScanMs: Int = 0,
)

private enum class RunnerPhase {
    GENERAL,
    MISSION_ROOM,
    IN_BATTLE,
}

/**
 * PC-class standalone Ninja Saga mission, recruit, targeting, XP-tracking, and anti-stuck engine
 * for Android (canonical 480x288):
 * - Instant <5ms battle-turn fast path with Boss Jounin / Lowest-HP enemy targeting & Finisher logic
 * - Auto-Recruit 2 friends (0/2 -> 2/2) in Smart (Lv <= char) or Manual (friend names) mode
 * - Live HUD Level / XP / Target-Level ETA via offline ML Kit OCR + Lv 1..100 XP curve
 * - 3-level Auto-Reconnect & Anti-Stuck Watchdog (disconnect popups, modals, freeze recovery, relaunch)
 * - Strict Village guard + anti-last-page double-click + 2-step Character Select (Slots 1..6)
 */
class MissionRunner(
    private val templates: AssetTemplateStore,
    private val matcher: TemplateMatcher = TemplateMatcher(),
    private val ocr: ScreenTextOcr = NoOpScreenTextOcr,
    private val brain: SelfLearningBrain = SelfLearningBrain(),
    private val asyncHudXpTrigger: ((RgbFrame, StageViewport, BotConfig) -> Unit)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val xpTracker = XpProgressTracker()
    private var runsOnCurrentFleetChar: Int = 0
    private var eudemonPageFlips: Int = 0
    private var lastScanLatencyMs: Int = 0
    private var activeIntegral: GrayIntegralImage? = null

    // Mission Room page OCR cache & anti-double-flip guard (prevents Cloud VPS double-tap onto "This is the last page.")
    private var lastMissionPageSig: IntArray? = null
    private var lastMissionPageOcrAtMs: Long = 0L
    private var lastMissionPageOcrLines: List<OcrLine> = emptyList()
    private var sigBeforePageFlip: IntArray? = null
    private var lastMissionRoomFallbackOcrAtMs: Long = 0L
    private var consecutiveNoMoveFlips: Int = 0
    private var lastMissionRowTapAtMs: Long = 0L
    private var wrongConfirmRejectCount: Int = 0

    // Async HUD XP events queue (populated safely from background OCR coroutine)
    private val pendingAsyncEvents = ArrayDeque<RunnerEvent>()
    private val asyncEventLock = Any()

    private var lastTapAtMs: Long = 0L
    private var lastActionId: String = ""
    private var lastStoryContinueMs: Long = 0L
    private var lastStoryNudgeMs: Long = 0L
    private var storyNudgeCount: Int = 0
    private var lastToxicGoSeenMs: Long = 0L
    private var lastToxicGoX: Float = 403f
    private var lastToxicGoY: Float = 150f

    private var phase: RunnerPhase = RunnerPhase.GENERAL
    private var phaseUpdatedAtMs: Long = 0L
    private var idleTicksInPhase: Int = 0
    private var pageFlipCount: Int = 0
    private var lastPageSawCount: Int = 0
    private var lastSeenPageCur: Int = 0
    private var lastSeenPageTotal: Int = 0
    private var lastPageFlipAtMs: Long = 0L
    private var missionCompletedCooldownUntilMs: Long = 0L
    private var lastCharOcrAtMs: Long = 0L
    private var lastHudXpOcrAtMs: Long = 0L
    private var lastReconnectOcrAtMs: Long = 0L

    // Auto-Recruit state
    private var teamCount: Int? = null
    private var teamMax: Int = 2
    private var recruitDoneThisRound: Boolean = false
    private var pendingRecruitAtMs: Long = 0L
    private var teamCountBeforeRecruit: Int? = null
    private var recruitAttemptsThisRound: Int = 0
    private val clickedRecruitCentersX = mutableListOf<Float>()
    private var scrolledToFriendBar: Boolean = false
    private var scrolledAtMs: Long = 0L
    private var friendBarUnavailableUntilMs: Long = 0L

    // Battle & Targeting state
    private var inBattle: Boolean = false
    private var lastBattleSightMs: Long = 0L
    private var lastAttackButtonSeenMs: Long = 0L
    private var battleNumber: Int = 0
    private var turnNumber: Int = 0
    private var lastBattleDecisionId: String = ""
    private var sameBattleDecisionAttempts: Int = 0
    private val blockedTurnSlots = mutableSetOf<String>()
    private var targetedThisTurn: Boolean = false
    private var lastTargetedEnemyHpRatio: Float? = null
    private var lastFocusedEnemyLabel: String = ""
    private var lastAliveEnemyCount: Int = 0
    private val enemyNameCache = mutableMapOf<Int, Pair<String, Boolean>>()
    private val attemptedEnemyOcrSlots = mutableSetOf<Int>()

    // Watchdog & Freeze detection state
    private var lastProgressAtMs: Long = 0L
    private var lastFrameSignature: IntArray? = null
    private var lastFrameChangedAtMs: Long = 0L
    private var watchdogLevelFired: Int = 0
    private var lastWatchdogActionAtMs: Long = 0L
    private var lastRelaunchAtMs: Long = 0L
    private var recoveriesCount: Int = 0

    // Session metrics
    private var runStartedAtMs: Long = 0L
    private var runsCompleted: Int = 0
    private val runDurationsSec = ArrayDeque<Double>()
    private var lastHpPct: Int? = null
    private var lastCpPct: Int? = null
    private var lastStatus: String = "Siap"
    private var lastViewportSummary: String = "--"

    private var cachedViewport: StageViewport? = null
    private var cachedAspectMode: DisplayAspectMode? = null
    private var viewportRefreshCounter: Int = 0

    fun resetSession() {
        xpTracker.reset()
        lastTapAtMs = 0L
        lastActionId = ""
        lastStoryContinueMs = 0L
        lastStoryNudgeMs = 0L
        storyNudgeCount = 0
        lastToxicGoSeenMs = 0L
        phase = RunnerPhase.GENERAL
        phaseUpdatedAtMs = 0L
        idleTicksInPhase = 0
        pageFlipCount = 0
        lastPageSawCount = 0
        lastSeenPageCur = 0
        lastSeenPageTotal = 0
        lastPageFlipAtMs = 0L
        missionCompletedCooldownUntilMs = 0L
        lastCharOcrAtMs = 0L
        lastHudXpOcrAtMs = 0L
        lastReconnectOcrAtMs = 0L
        teamCount = null
        teamMax = 2
        resetRecruitRoundState()
        friendBarUnavailableUntilMs = 0L
        inBattle = false
        lastBattleSightMs = 0L
        lastAttackButtonSeenMs = 0L
        battleNumber = 0
        turnNumber = 0
        lastBattleDecisionId = ""
        sameBattleDecisionAttempts = 0
        blockedTurnSlots.clear()
        targetedThisTurn = false
        lastTargetedEnemyHpRatio = null
        lastFocusedEnemyLabel = ""
        lastAliveEnemyCount = 0
        enemyNameCache.clear()
        attemptedEnemyOcrSlots.clear()
        lastMissionPageSig = null
        lastMissionPageOcrAtMs = 0L
        lastMissionPageOcrLines = emptyList()
        sigBeforePageFlip = null
        lastMissionRoomFallbackOcrAtMs = 0L
        consecutiveNoMoveFlips = 0
        lastMissionRowTapAtMs = 0L
        wrongConfirmRejectCount = 0
        synchronized(asyncEventLock) { pendingAsyncEvents.clear() }
        lastScanLatencyMs = 0
        lastProgressAtMs = 0L
        lastFrameSignature = null
        lastFrameChangedAtMs = 0L
        watchdogLevelFired = 0
        lastWatchdogActionAtMs = 0L
        lastRelaunchAtMs = 0L
        recoveriesCount = 0
        runStartedAtMs = 0L
        runsCompleted = 0
        runsOnCurrentFleetChar = 0
        eudemonPageFlips = 0
        runDurationsSec.clear()
        lastHpPct = null
        lastCpPct = null
        lastStatus = "Siap"
        cachedViewport = null
        cachedAspectMode = null
        viewportRefreshCounter = 0
    }

    /** Resets stuck/phase state after an external recovery command (e.g. Discord `!reconnect`). */
    fun resetRecoveryState() {
        val now = clockMs()
        phase = RunnerPhase.GENERAL
        phaseUpdatedAtMs = now
        lastProgressAtMs = now
        watchdogLevelFired = 0
        clearBattleState()
        resetRecruitRoundState()
    }

    /** Applies a HUD XP/Level reading produced asynchronously off the hot loop (0ms stall!). */
    fun applyAsyncHudXpReading(reading: HudXpReading, config: BotConfig) {
        val now = clockMs()
        val leveledUp = xpTracker.recordHudReading(reading, now)
        synchronized(asyncEventLock) {
            if (leveledUp) {
                pendingAsyncEvents.addLast(RunnerEvent.LevelUp(xpTracker.currentLevelOrNull()))
            }
            if (config.stopAtTargetLevel && config.targetLevel > 0 && xpTracker.isLevelConfirmed()) {
                val curLv = xpTracker.currentLevelOrNull()
                if (curLv != null && curLv >= config.targetLevel) {
                    pendingAsyncEvents.addLast(
                        RunnerEvent.TargetReached("Target Level ${config.targetLevel} tercapai (Lv $curLv)!"),
                    )
                }
            }
        }
    }

    fun metrics(config: BotConfig): RunnerMetrics {
        val now = clockMs()
        val lastDur = runDurationsSec.lastOrNull()
        val avgDur = if (runDurationsSec.isNotEmpty()) runDurationsSec.average() else null
        val xpSnap = xpTracker.snapshot(
            configuredTargetLevel = config.targetLevel,
            missionRewardXp = config.missionMode.rewardXp,
            avgRunSeconds = avgDur,
            runsCompleted = runsCompleted,
            nowMs = now,
        )
        val xph = if (xpSnap.xpPerHour > 0) {
            xpSnap.xpPerHour
        } else if (avgDur != null && avgDur > 5.0 && config.missionMode.rewardXp > 0) {
            ((config.missionMode.rewardXp.toDouble() / avgDur) * 3600.0).toInt()
        } else {
            0
        }
        val stuckSec = if (lastProgressAtMs > 0L && now > lastProgressAtMs) {
            ((now - lastProgressAtMs) / 1000L).toInt().coerceAtLeast(0)
        } else {
            0
        }
        return RunnerMetrics(
            runsCompleted = runsCompleted,
            battleNumber = battleNumber,
            turnNumber = turnNumber,
            lastRunSeconds = lastDur,
            avgRunSeconds = avgDur,
            xpPerHour = xph,
            hpPercent = lastHpPct,
            cpPercent = lastCpPct,
            teamCount = teamCount,
            teamMax = teamMax,
            aliveEnemies = lastAliveEnemyCount,
            focusedEnemyLabel = lastFocusedEnemyLabel,
            recoveriesCount = recoveriesCount,
            stuckSeconds = stuckSec,
            xpProgress = xpSnap,
            lastAction = lastStatus,
            viewportSummary = lastViewportSummary,
            lastScanMs = lastScanLatencyMs,
        )
    }

    fun step(
        fullScreen: RgbFrame,
        config: BotConfig,
        tapper: TapDispatcher,
        recovery: RecoveryActions? = null,
    ): RunnerStepResult {
        val stepStartNs = System.nanoTime()
        val result = stepInternal(fullScreen, config, tapper, recovery)
        lastScanLatencyMs = ((System.nanoTime() - stepStartNs) / 1_000_000L).toInt().coerceAtLeast(1)
        activeIntegral = null
        return result
    }

    private fun stepInternal(
        fullScreen: RgbFrame,
        config: BotConfig,
        tapper: TapDispatcher,
        recovery: RecoveryActions? = null,
    ): RunnerStepResult {
        val now = clockMs()
        if (lastProgressAtMs == 0L) lastProgressAtMs = now
        if (lastFrameChangedAtMs == 0L) lastFrameChangedAtMs = now

        val emittedEvents = mutableListOf<RunnerEvent>()
        synchronized(asyncEventLock) {
            while (pendingAsyncEvents.isNotEmpty()) {
                emittedEvents.add(pendingAsyncEvents.removeFirst())
            }
        }
        val vp = resolveViewport(fullScreen, config.aspectMode)
        lastViewportSummary = "${fullScreen.width}x${fullScreen.height} → ${vp.width}x${vp.height}@x${vp.left}"

        if (vp.isPortrait) {
            lastStatus = "Layar Portrait (${fullScreen.width}x${fullScreen.height}) · Buka Ninja Saga!"
            return RunnerStepResult("wait_landscape", lastStatus, tapped = false, events = emittedEvents.toList())
        }

        val (frame, gray) = vp.extractCanonicalWithGray(fullScreen)
        activeIntegral = GrayIntegralImage.build(gray, StageViewport.CANONICAL_W, StageViewport.CANONICAL_H)

        // Super-cheap 16x10 frame signature for Watchdog freeze detection (<0.05ms)
        val sig = BattleAnalyzer.computeFrameSignature(frame)
        val prevSig = lastFrameSignature
        if (prevSig == null || BattleAnalyzer.signatureDiff(prevSig, sig) >= 2.2f) {
            lastFrameChangedAtMs = now
        }
        lastFrameSignature = sig

        if (inBattle && lastBattleSightMs > 0L && (now - lastBattleSightMs) > 14_000L) {
            clearBattleState()
            if (phase == RunnerPhase.IN_BATTLE) phase = RunnerPhase.GENERAL
        }
        if (phase == RunnerPhase.MISSION_ROOM && (now - phaseUpdatedAtMs) > 9000L) {
            phase = RunnerPhase.GENERAL
        }

        fun markProgress() {
            lastProgressAtMs = now
            watchdogLevelFired = 0
        }

        fun fireTap(
            actionId: String,
            status: String,
            cx: Float,
            cy: Float,
            score: Float,
            minGapMs: Long,
            nextPhase: RunnerPhase? = null,
            countsAsProgress: Boolean = true,
        ): RunnerStepResult {
            lastStatus = status
            idleTicksInPhase = 0
            if (nextPhase != null) {
                phase = nextPhase
                phaseUpdatedAtMs = now
            }
            if (actionId == lastActionId && (now - lastTapAtMs) < minGapMs) {
                return RunnerStepResult(actionId, status, tapped = false, score = score, events = emittedEvents.toList())
            }
            val (sx, sy) = vp.canonicalToScreen(cx, cy)
            val ok = tapper.tap(sx, sy)
            lastTapAtMs = now
            lastActionId = actionId
            if (ok && countsAsProgress) markProgress()
            return RunnerStepResult(
                action = actionId,
                statusText = status,
                tapped = ok,
                tapCanonicalX = cx,
                tapCanonicalY = cy,
                tapScreenX = sx,
                tapScreenY = sy,
                score = score,
                events = emittedEvents.toList(),
            )
        }

        // === ULTRA-FAST EXAM MINI-GAME MODE (45ms Red Orb / Yin-Yang Target) ===
        if (config.missionMode == MissionMode.EXAM_MINIGAME) {
            val yinYang = find("target_yinyang_red", gray, 0.62f, Roi(24, 38, 432, 222))
            if (yinYang.matched) {
                return fireTap("exam_target_yinyang", "Exam: Klik Target!", yinYang.centerX, yinYang.centerY, yinYang.score, 60L)
            }
            val redOrb = ExamMinigameSolver.detectRedOrbTarget(frame)
            if (redOrb != null) {
                return fireTap("exam_target_orb", "Exam: Klik Orb Merah!", redOrb.first, redOrb.second, 0.96f, 60L)
            }
            lastStatus = "Exam Mini-Game: Scan Target..."
            return RunnerStepResult("exam_scan", lastStatus, tapped = false)
        }

        // === INSTANT VILLAGE RE-ENTRY POST-MISSION (<2ms!) ===
        if (now < missionCompletedCooldownUntilMs && isMissionRoomMode(config.missionMode)) {
            val submenuHit = detectBattleMissionSubmenu(frame)
            if (submenuHit != null) {
                clearBattleState()
                missionCompletedCooldownUntilMs = 0L
                resetScrollTrackingState()
                return fireTap(
                    "open_mission_room_submenu",
                    "Buka Mission Room (Menu)",
                    submenuHit.first,
                    submenuHit.second,
                    0.99f,
                    260L,
                    nextPhase = RunnerPhase.MISSION_ROOM,
                )
            }
            val quickMr = find("btn_mission_room", gray, 0.64f, Roi(28, 82, 135, 68))
            if (quickMr.matched) {
                clearBattleState()
                missionCompletedCooldownUntilMs = 0L
                lastStoryContinueMs = 0L
                storyNudgeCount = 0
                lastToxicGoSeenMs = 0L
                pageFlipCount = 0
                lastPageSawCount = 0
                maybeSampleHudXp(fullScreen, vp, now, emittedEvents, config)
                val recruitHit = handleVillageRecruit(fullScreen, vp, frame, gray, config, now, ::fireTap, recovery, onVillage = true)
                if (recruitHit != null) return recruitHit
                return fireTap(
                    "open_mission_room",
                    "Buka Mission Room",
                    quickMr.centerX,
                    quickMr.centerY,
                    quickMr.score,
                    260L,
                    nextPhase = RunnerPhase.MISSION_ROOM,
                )
            }
        }

        // === ULTRA-FAST PATH A: MISSION ROOM PHASE ===
        val hasLowerGreenCheck = hasLowerGreenCheckPixels(frame)
        val doFullSweep = when (phase) {
            RunnerPhase.GENERAL -> true
            RunnerPhase.MISSION_ROOM -> idleTicksInPhase >= 5
            RunnerPhase.IN_BATTLE -> idleTicksInPhase >= 20
        }
        if (phase == RunnerPhase.MISSION_ROOM && !doFullSweep && config.missionMode != MissionMode.AUTO_BATTLE_ONLY) {
            val navHit = checkMissionRoomNavigation(fullScreen, vp, frame, gray, config, now, ::fireTap, hasLowerGreenCheck, villageAlreadyChecked = false)
            if (navHit != null) return navHit
            idleTicksInPhase++
            return RunnerStepResult("idle_mr", lastStatus, tapped = false, events = emittedEvents.toList())
        }

        // === ULTRA-FAST PATH B: CHECK BATTLE TURN FIRST (<2ms!) ===
        val attackMatch = find("btn_attack", gray, 0.62f, Roi(155, 135, 160, 110))
        if (attackMatch.matched) {
            if (lastAttackButtonSeenMs > 0L && (now - lastAttackButtonSeenMs) >= 850L) {
                blockedTurnSlots.clear()
                lastBattleDecisionId = ""
                sameBattleDecisionAttempts = 0
                targetedThisTurn = false
                lastTargetedEnemyHpRatio = null
            }
            lastAttackButtonSeenMs = now

            if (!inBattle) {
                inBattle = true
                battleNumber++
                turnNumber = 0
                blockedTurnSlots.clear()
                lastBattleDecisionId = ""
                sameBattleDecisionAttempts = 0
                targetedThisTurn = false
                lastTargetedEnemyHpRatio = null
                lastFocusedEnemyLabel = ""
                enemyNameCache.clear()
                attemptedEnemyOcrSlots.clear()
                if (runStartedAtMs == 0L) runStartedAtMs = now
            }
            lastBattleSightMs = now
            lastStoryContinueMs = 0L
            storyNudgeCount = 0
            lastToxicGoSeenMs = 0L

            maybeSampleHudXp(fullScreen, vp, now, emittedEvents, config)

            val restriction = find("banner_restriction", gray, 0.66f, Roi(110, 40, 260, 90)).matched
            val rawSnapshot = BattleAnalyzer.analyze(frame, attackMatch)
            rawSnapshot.hpRatio?.let { lastHpPct = (it * 100f).toInt() }
            rawSnapshot.cpRatio?.let { lastCpPct = (it * 100f).toInt() }
            lastAliveEnemyCount = rawSnapshot.enemies.size

            // Smart Priority Enemy Targeting (at most 1 quick tap per turn when >= 2 enemies alive!)
            val activeBattleNum = battleNumber.coerceAtLeast(1)
            val enrichedEnemies = enrichEnemiesWithBossOcr(fullScreen, vp, rawSnapshot.enemies, config, activeBattleNum)
            if (config.enemyTargetPriority != EnemyTargetPriority.OFF &&
                enrichedEnemies.size >= 2 &&
                !targetedThisTurn
            ) {
                val chosen = BattleAnalyzer.chooseTargetEnemy(enrichedEnemies, config.enemyTargetPriority, activeBattleNum)
                if (chosen != null) {
                    targetedThisTurn = true
                    lastTargetedEnemyHpRatio = chosen.hpRatio
                    val tag = when {
                        chosen.isBoss -> "Boss"
                        chosen.name.isNotBlank() -> chosen.name.take(14)
                        else -> "Musuh #${chosen.index}"
                    }
                    lastFocusedEnemyLabel = "$tag (${(chosen.hpRatio * 100).toInt()}%)"
                    return fireTap(
                        actionId = "target_enemy_${chosen.index}",
                        status = "C$activeBattleNum · Fokus $tag",
                        cx = chosen.tapX,
                        cy = chosen.tapY,
                        score = 0.99f,
                        minGapMs = 55L,
                        nextPhase = RunnerPhase.IN_BATTLE,
                    )
                }
            }

            val snapshot = rawSnapshot.copy(enemies = enrichedEnemies)
            val targetHp = lastTargetedEnemyHpRatio
                ?: BattleAnalyzer.chooseTargetEnemy(enrichedEnemies, config.enemyTargetPriority, activeBattleNum)?.hpRatio
                ?: enrichedEnemies.firstOrNull()?.hpRatio

            val decision = BattleAnalyzer.chooseAction(
                snapshot = snapshot,
                config = config,
                battleNumber = activeBattleNum,
                restrictionActive = restriction,
                blockedSlots = blockedTurnSlots,
                targetedEnemyHpRatio = targetHp,
                turnNumber = (turnNumber + 1).coerceAtLeast(1),
                enemyName = lastFocusedEnemyLabel,
            )
            val res = fireTap(
                actionId = "battle_${decision.actionId}",
                status = "C$activeBattleNum · ${decision.label}",
                cx = decision.tapX,
                cy = decision.tapY,
                score = attackMatch.score,
                minGapMs = 190L,
                nextPhase = RunnerPhase.IN_BATTLE,
            )
            if (res.tapped) {
                turnNumber++
                brain.recordSkillCast(decision.actionId)
                if (decision.actionId == lastBattleDecisionId) {
                    sameBattleDecisionAttempts++
                    if (sameBattleDecisionAttempts >= 2) {
                        blacklistDecision(decision.actionId)
                        sameBattleDecisionAttempts = 0
                    }
                } else {
                    lastBattleDecisionId = decision.actionId
                    sameBattleDecisionAttempts = 1
                }
            }
            return res
        }

        // === PRIORITY POPUPS: LEVEL UP (STRICT WHITE BANNER!) / MISSION SUCCESS / VICTORY ===
        // All 4 Ninja Saga green checkmark buttons share identical pixels, so NEVER classify by checkmark alone:
        // 1. Level Up! strictly requires white Level Up banner
        // 2. Mission Success / Victory strictly require their upper banner OR OCR confirmation (never steals Mission Confirm!)
        val levelUpHit = checkLevelUpPopup(fullScreen, vp, frame, gray, config, now, emittedEvents, ::fireTap, hasLowerGreenCheck)
        if (levelUpHit != null) return levelUpHit

        if (hasLowerGreenCheck && phase != RunnerPhase.MISSION_ROOM) {
            val postBattlePopup = checkMissionSuccessOrVictoryPopup(
                fullScreen, vp, frame, gray, config, now, emittedEvents, ::fireTap,
            )
            if (postBattlePopup != null) return postBattlePopup
        }

        // === ULTRA-FAST BATTLE ANIMATION WAIT (skips Village/Recruit/Exploration/OCR during enemy turn!) ===
        if (phase == RunnerPhase.IN_BATTLE && !doFullSweep) {
            if (now >= missionCompletedCooldownUntilMs && BattleAnalyzer.hasBlockingWhiteTooltip(frame)) {
                if (lastBattleDecisionId.startsWith("cast_")) {
                    blacklistDecision(lastBattleDecisionId)
                }
                return fireTap(
                    actionId = "dismiss_tooltip",
                    status = "Tutup Deskripsi Jutsu",
                    cx = 430f,
                    cy = 58f,
                    score = 1.0f,
                    minGapMs = 180L,
                    nextPhase = RunnerPhase.IN_BATTLE,
                )
            }
            idleTicksInPhase++
            lastStatus = "Menunggu giliran (C$battleNumber)..."
            return RunnerStepResult("wait_turn", lastStatus, tapped = false, events = emittedEvents.toList())
        }

        // === RECRUIT ERROR POPUP DISMISSAL (only scan when actively recruiting or scrolled to Friend Bar!) ===
        if (config.autoRecruitFriends &&
            (scrolledToFriendBar || (pendingRecruitAtMs > 0L && (now - pendingRecruitAtMs) < 6000L))
        ) {
            val popupDismiss = checkRecruitErrorPopup(fullScreen, vp, frame, gray, config, now, ::fireTap)
            if (popupDismiss != null) return popupDismiss
        }

        // === IF CURRENTLY SCROLLED DOWN TO FRIEND BAR, FINISH RECRUITING & SCROLL BACK UP ===
        if (scrolledToFriendBar && config.autoRecruitFriends) {
            val recHit = handleVillageRecruit(fullScreen, vp, frame, gray, config, now, ::fireTap, recovery, onVillage = false)
            if (recHit != null) return recHit
        }

        // === VILLAGE GUARD: Check Village Navigation BEFORE tooltip / dialog / NPC clicks ===
        // First handle the 3-button Battle/Mission submenu popup (`Mission Room` / `Challenge Friends` / `Live PvP`)
        // because the background Village `Mission Room` building label stays visible behind it!
        val battleSubmenuHit = detectBattleMissionSubmenu(frame)
        if (battleSubmenuHit != null) {
            if (isMissionRoomMode(config.missionMode)) {
                clearBattleState()
                missionCompletedCooldownUntilMs = 0L
                lastStoryContinueMs = 0L
                storyNudgeCount = 0
                lastToxicGoSeenMs = 0L
                resetScrollTrackingState()
                return fireTap(
                    "open_mission_room_submenu",
                    "Buka Mission Room (Menu)",
                    battleSubmenuHit.first,
                    battleSubmenuHit.second,
                    0.99f,
                    260L,
                    nextPhase = RunnerPhase.MISSION_ROOM,
                )
            } else {
                val closeX = BattleAnalyzer.detectRedModalCloseX(frame)
                if (closeX != null) {
                    return fireTap(
                        "close_battle_submenu",
                        "Tutup Menu Battle",
                        closeX.first,
                        closeX.second,
                        0.96f,
                        360L,
                        nextPhase = RunnerPhase.GENERAL,
                    )
                }
            }
        }

        var villageCheckedThisTick = false
        if (isMissionRoomMode(config.missionMode)) {
            villageCheckedThisTick = true
            val missionRoomFast = find("btn_mission_room", gray, 0.64f, Roi(28, 82, 135, 68))
            if (missionRoomFast.matched) {
                clearBattleState()
                missionCompletedCooldownUntilMs = 0L
                lastStoryContinueMs = 0L
                storyNudgeCount = 0
                lastToxicGoSeenMs = 0L
                pageFlipCount = 0
                lastPageSawCount = 0
                maybeSampleHudXp(fullScreen, vp, now, emittedEvents, config)

                // Auto-Recruit 2 Friends (0/2 -> 2/2) before entering Mission Room!
                val recruitHit = handleVillageRecruit(fullScreen, vp, frame, gray, config, now, ::fireTap, recovery, onVillage = true)
                if (recruitHit != null) return recruitHit

                return fireTap(
                    "open_mission_room",
                    "Buka Mission Room",
                    missionRoomFast.centerX,
                    missionRoomFast.centerY,
                    missionRoomFast.score,
                    260L,
                    nextPhase = RunnerPhase.MISSION_ROOM,
                )
            }
        } else if (config.missionMode in setOf(MissionMode.HUNTING_HOUSE, MissionMode.EUDEMON_GARDEN, MissionMode.EVENT_BOSS)) {
            val specialHit = handleSpecialModeNavigation(fullScreen, vp, frame, gray, config, now, ::fireTap, recovery, emittedEvents)
            if (specialHit != null) return specialHit
        }

        // === WHITE JUTSU TOOLTIP RECOVERY (Strictly guarded: NEVER fires right after Mission Success or on Village!) ===
        if (now >= missionCompletedCooldownUntilMs && BattleAnalyzer.hasBlockingWhiteTooltip(frame)) {
            if (lastBattleDecisionId.startsWith("cast_")) {
                blacklistDecision(lastBattleDecisionId)
            }
            return fireTap(
                actionId = "dismiss_tooltip",
                status = "Tutup Deskripsi Jutsu",
                cx = 430f,
                cy = 58f,
                score = 1.0f,
                minGapMs = 180L,
                nextPhase = RunnerPhase.IN_BATTLE,
            )
        }

        // 3. Cutscene / Click Anywhere to Continue + Fast Story Dialog Advance
        val clickContinue = find("banner_click_continue", gray, 0.68f, Roi(110, 205, 260, 74))
        if (clickContinue.matched) {
            lastStoryContinueMs = now
            storyNudgeCount = 0
            return fireTap(
                "banner_click_continue",
                "Lewati Cutscene",
                clickContinue.centerX,
                clickContinue.centerY,
                clickContinue.score,
                150L,
                nextPhase = RunnerPhase.GENERAL,
            )
        }

        if (now >= missionCompletedCooldownUntilMs &&
            lastStoryContinueMs > 0L &&
            (now - lastStoryContinueMs) in 170L..4000L &&
            storyNudgeCount < 6
        ) {
            if ((now - lastStoryNudgeMs) >= 165L) {
                lastStoryNudgeMs = now
                storyNudgeCount++
                return fireTap("story_dialog_advance", "Lanjut Dialog ($storyNudgeCount)", 240f, 235f, 1.0f, 160L)
            }
        }

        if (config.missionMode == MissionMode.AUTO_BATTLE_ONLY) {
            val watchdogHit = maybeRunAutoReconnectAndWatchdog(fullScreen, vp, frame, gray, config, now, ::fireTap, recovery, emittedEvents)
            if (watchdogHit != null) return watchdogHit
            lastStatus = if (inBattle) "Menunggu giliran (C$battleNumber)..." else "Standby Battle (${fullScreen.width}x${fullScreen.height})"
            return RunnerStepResult("wait_battle", lastStatus, tapped = false, events = emittedEvents.toList())
        }

        // 4. Mission Room navigation (OCR-primary + strict template fallback — zero phantom Grade A clicks!)
        if (isMissionRoomMode(config.missionMode)) {
            val navHit = checkMissionRoomNavigation(fullScreen, vp, frame, gray, config, now, ::fireTap, hasLowerGreenCheck, villageAlreadyChecked = villageCheckedThisTick)
            if (navHit != null) return navHit
        }

        // 5. Auto-Select Character 2-Step (checked BEFORE exploration & popups so green 'Create' buttons NEVER interfere!)
        val selectCharHit = checkSelectCharacterScreen(fullScreen, frame, gray, config, now, ::fireTap, hasLowerGreenCheck)
        if (selectCharHit != null) return selectCharHit

        // 6. Exploration / Walk to Mission NPCs & Arrows
        if (now >= missionCompletedCooldownUntilMs) {
            val walkStep = detectExplorationTarget(gray, config.missionMode)
            if (walkStep != null) {
                val (name, match, statusLabel) = walkStep
                clearBattleState()
                if (runStartedAtMs == 0L) runStartedAtMs = now
                val (tapX, tapY) = if (config.missionMode == MissionMode.THE_LEGENDARY_WEAPON &&
                    (name == "arrow_toxic_go" || name == "arrow_go_right")
                ) {
                    val dx = (match.centerX - 22.5f).coerceIn(355f, 422f)
                    val dy = (match.centerY + 39.0f).coerceIn(121f, 190f)
                    lastToxicGoSeenMs = now
                    lastToxicGoX = dx
                    lastToxicGoY = dy
                    dx to dy
                } else {
                    lastToxicGoSeenMs = 0L
                    match.centerX to match.centerY
                }
                return fireTap(
                    actionId = "walk_$name",
                    status = statusLabel,
                    cx = tapX,
                    cy = tapY,
                    score = match.score,
                    minGapMs = 50L,
                    nextPhase = RunnerPhase.GENERAL,
                )
            }
            if (config.missionMode == MissionMode.THE_LEGENDARY_WEAPON &&
                lastToxicGoSeenMs > 0L &&
                (now - lastToxicGoSeenMs) < 4500L
            ) {
                return fireTap(
                    actionId = "walk_arrow_toxic_go",
                    status = "Masuk Pintu Gua",
                    cx = lastToxicGoX,
                    cy = lastToxicGoY,
                    score = 1.0f,
                    minGapMs = 70L,
                    nextPhase = RunnerPhase.GENERAL,
                )
            }
        }

        // 7. Auto-Reconnect & 3-Level Anti-Stuck Watchdog (disconnect popups, modals, freeze recovery)
        val watchdogHit = maybeRunAutoReconnectAndWatchdog(fullScreen, vp, frame, gray, config, now, ::fireTap, recovery, emittedEvents)
        if (watchdogHit != null) return watchdogHit

        idleTicksInPhase++
        return RunnerStepResult("idle", lastStatus, tapped = false, events = emittedEvents.toList())
    }

    // -------------------------------------------------------------------------
    // Auto-Recruit 2 Friends (0/2 -> 2/2)
    // -------------------------------------------------------------------------

    private fun detectTeamCount(
        fullScreen: RgbFrame,
        vp: StageViewport,
        gray: FloatArray,
    ): Pair<Int, Int>? {
        val roi = Roi(125, 0, 62, 46)
        val m0 = find("team_badge_0_2", gray, 0.68f, roi)
        val m1 = find("team_badge_1_2", gray, 0.68f, roi)
        val m2 = find("team_badge_2_2", gray, 0.68f, roi)
        val best = listOf(0 to m0, 1 to m1, 2 to m2).maxByOrNull { it.second.score }
        if (best != null && best.second.matched) {
            teamCount = best.first
            teamMax = 2
            return best.first to 2
        }
        // OCR fallback for Team badge (handles Android crisp Roboto / font scaling cleanly)
        val lines = ocr.recognizeLines(fullScreen, vp, roi)
        val parsed = MissionOcrParser.parseTeamCount(lines)
        if (parsed != null) {
            teamCount = parsed.first
            teamMax = parsed.second
        }
        return parsed
    }

    private fun checkRecruitErrorPopup(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
    ): RunnerStepResult? {
        val roiPopup = Roi(60, 55, 360, 145)
        val cannotRec = find("popup_cannot_recruit", gray, 0.65f, roiPopup)
        val maxFriends = find("popup_max_friends", gray, 0.65f, roiPopup)
        var isErr = cannotRec.matched || maxFriends.matched
        var isMax = maxFriends.matched

        if (!isErr && pendingRecruitAtMs > 0L && (now - pendingRecruitAtMs) < 3500L) {
            val lines = ocr.recognizeLines(fullScreen, vp, roiPopup)
            val (ocrErr, ocrMax) = MissionOcrParser.detectRecruitErrorPopup(lines)
            if (ocrErr) {
                isErr = true
                isMax = isMax || ocrMax
            }
        }
        if (!isErr) return null

        pendingRecruitAtMs = 0L
        teamCountBeforeRecruit = null
        if (isMax || (teamCount != null && teamCount!! >= config.recruitTargetCount)) {
            recruitDoneThisRound = true
        }

        val okRoi = Roi(120, 120, 240, 140)
        for (okKey in listOf("btn_recruit_error_ok", "btn_token_ok", "btn_mission_confirm_ok", "btn_level_up_ok")) {
            val m = find(okKey, gray, 0.58f, okRoi)
            if (m.matched && isGreenCheckButton(frame, m)) {
                return fireTap(
                    "dismiss_recruit_popup",
                    if (isMax) "Party Penuh (2/2) · OK" else "Lewati Teman · OK",
                    m.centerX,
                    m.centerY,
                    m.score,
                    400L,
                    RunnerPhase.GENERAL,
                    true,
                )
            }
        }
        return fireTap("dismiss_recruit_popup", "Tutup Popup Recruit", 240f, 185f, 0.9f, 450L, RunnerPhase.GENERAL, true)
    }

    private fun handleVillageRecruit(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        recovery: RecoveryActions?,
        onVillage: Boolean,
    ): RunnerStepResult? {
        if (!config.autoRecruitFriends || recruitDoneThisRound || inBattle) {
            if (scrolledToFriendBar && recovery != null) {
                swipeBackFromFriendBar(fullScreen, recovery)
            }
            return null
        }

        val targetCount = config.recruitTargetCount.coerceIn(1, 2)
        val teamStatus = if (onVillage) detectTeamCount(fullScreen, vp, gray) else (teamCount?.let { it to teamMax })

        // Confirm pending recruit click via "joined your party!" or Team count rising
        if (pendingRecruitAtMs > 0L) {
            val joined = find("banner_joined_party", gray, 0.64f, Roi(80, 60, 320, 140)).matched
            val raised = teamStatus != null && teamCountBeforeRecruit != null && teamStatus.first > teamCountBeforeRecruit!!
            if (joined || raised) {
                pendingRecruitAtMs = 0L
                teamCountBeforeRecruit = null
                if (joined && teamStatus == null) {
                    teamCount = ((teamCount ?: 0) + 1).coerceAtMost(2)
                }
            } else if ((now - pendingRecruitAtMs) < 950L) {
                lastStatus = "Konfirmasi recruit teman..."
                return RunnerStepResult("wait_recruit_confirm", lastStatus, tapped = false)
            } else {
                pendingRecruitAtMs = 0L
                teamCountBeforeRecruit = null
            }
        }

        val effectiveCount = teamStatus?.first ?: teamCount ?: 0
        if (teamStatus != null && effectiveCount >= targetCount) {
            recruitDoneThisRound = true
            if (scrolledToFriendBar && recovery != null) {
                swipeBackFromFriendBar(fullScreen, recovery)
            }
            return null
        }

        // Scan visible orange 'Recruit' buttons anywhere in lower/modal canvas
        val recruitTemplates = templates.get("btn_recruit")
        val rawButtons = if (recruitTemplates.isNotEmpty()) {
            matcher.matchAll(
                grayFrame = gray,
                frameW = StageViewport.CANONICAL_W,
                frameH = StageViewport.CANONICAL_H,
                templates = recruitTemplates,
                threshold = 0.60f,
                roi = Roi(0, 65, StageViewport.CANONICAL_W, StageViewport.CANONICAL_H - 65),
                maxResults = 6,
                minDistancePx = 28,
                integral = activeIntegral,
            ).filter { BattleAnalyzer.isOrangeRecruitButton(frame, it) }
        } else {
            emptyList()
        }

        val unclicked = rawButtons.filter { btn ->
            clickedRecruitCentersX.none { prevX -> abs(prevX - btn.centerX) < 18f }
        }

        if (unclicked.isNotEmpty() && recruitAttemptsThisRound < 4) {
            val chosen = pickBestRecruitButton(fullScreen, vp, unclicked, config)
            if (chosen != null) {
                val (btn, label) = chosen
                clickedRecruitCentersX.add(btn.centerX)
                recruitAttemptsThisRound++
                pendingRecruitAtMs = now
                teamCountBeforeRecruit = teamStatus?.first ?: teamCount
                return fireTap(
                    "recruit_friend_$recruitAttemptsThisRound",
                    "Recruit $label ($effectiveCount/$targetCount)",
                    btn.centerX,
                    btn.centerY,
                    btn.score,
                    650L,
                    RunnerPhase.GENERAL,
                    true,
                )
            }
        }

        // If we already scrolled down to reveal the friend bar on Mobile WebView:
        if (scrolledToFriendBar) {
            if (rawButtons.isEmpty() && (now - scrolledAtMs) < 1600L) {
                lastStatus = "Mencari daftar teman..."
                return RunnerStepResult("wait_friend_bar", lastStatus, tapped = false)
            }
            if (rawButtons.isEmpty()) {
                // Page did not reveal friend bar -> remember for 5 minutes so we never stall future runs!
                friendBarUnavailableUntilMs = now + 300_000L
            }
            if (recovery != null) {
                swipeBackFromFriendBar(fullScreen, recovery)
            }
            recruitDoneThisRound = true
            return null
        }

        // If on Village with Team < target and NO visible Recruit buttons yet:
        // On Mobile 5:3 blackbar, do ONE gentle scroll-up swipe on the safe left blackbar (never touches Village buildings!)
        if (onVillage &&
            rawButtons.isEmpty() &&
            recovery != null &&
            vp.left >= 36 &&
            now >= friendBarUnavailableUntilMs &&
            (teamStatus != null && teamStatus.first < targetCount)
        ) {
            val safeX = (vp.left * 0.5f).coerceAtLeast(16f)
            val ok = recovery.swipe(safeX, fullScreen.height * 0.80f, safeX, fullScreen.height * 0.25f)
            if (ok) {
                scrolledToFriendBar = true
                scrolledAtMs = now
                lastStatus = "Buka bar teman (${teamStatus.first}/$targetCount)..."
                return RunnerStepResult("scroll_to_friends", lastStatus, tapped = true)
            }
        }

        // No visible recruit buttons & no scroll available -> don't stall, continue straight to Mission Room!
        recruitDoneThisRound = true
        return null
    }

    private fun swipeBackFromFriendBar(fullScreen: RgbFrame, recovery: RecoveryActions) {
        val vp = cachedViewport
        val safeX = if (vp != null && vp.left >= 36) (vp.left * 0.5f).coerceAtLeast(16f) else fullScreen.width * 0.04f
        recovery.swipe(safeX, fullScreen.height * 0.25f, safeX, fullScreen.height * 0.82f)
        scrolledToFriendBar = false
    }

    private fun pickBestRecruitButton(
        fullScreen: RgbFrame,
        vp: StageViewport,
        buttons: List<MatchResult>,
        config: BotConfig,
    ): Pair<MatchResult, String>? {
        val myLevel = xpTracker.currentLevelOrNull()
        val desiredNames = config.parsedRecruitNames()

        if (config.recruitMode == RecruitMode.MANUAL && desiredNames.isNotEmpty()) {
            for (btn in buttons) {
                val cardRoi = Roi(
                    x = (btn.x - 16).coerceIn(0, StageViewport.CANONICAL_W - 24),
                    y = (btn.y - 72).coerceIn(0, StageViewport.CANONICAL_H - 24),
                    w = (btn.width + 32).coerceAtMost(StageViewport.CANONICAL_W - (btn.x - 16).coerceIn(0, StageViewport.CANONICAL_W - 24)),
                    h = 74.coerceAtMost(StageViewport.CANONICAL_H - (btn.y - 72).coerceIn(0, StageViewport.CANONICAL_H - 24)),
                )
                val lines = ocr.recognizeLines(fullScreen, vp, cardRoi)
                val hitName = MissionOcrParser.matchFriendName(lines, desiredNames)
                if (hitName != null) {
                    return btn to hitName
                }
            }
            return null
        }

        // SMART mode: read card levels via OCR and pick highest level <= myLevel
        data class ScoredCard(val btn: MatchResult, val level: Int?, val idx: Int)
        val cards = buttons.mapIndexed { idx, btn ->
            val cardRoi = Roi(
                x = (btn.x - 12).coerceIn(0, StageViewport.CANONICAL_W - 24),
                y = (btn.y - 46).coerceIn(0, StageViewport.CANONICAL_H - 20),
                w = (btn.width + 24).coerceAtMost(StageViewport.CANONICAL_W - (btn.x - 12).coerceIn(0, StageViewport.CANONICAL_W - 24)),
                h = 46.coerceAtMost(StageViewport.CANONICAL_H - (btn.y - 46).coerceIn(0, StageViewport.CANONICAL_H - 20)),
            )
            val lines = ocr.recognizeLines(fullScreen, vp, cardRoi)
            val lv = MissionOcrParser.parseFriendLevel(lines)
            ScoredCard(btn, lv, idx)
        }

        val eligible = if (myLevel != null) {
            val knownEligible = cards.filter { it.level != null && it.level <= myLevel }
            if (knownEligible.isNotEmpty()) knownEligible else cards.filter { it.level == null }
        } else {
            cards
        }
        val best = eligible.maxWithOrNull(
            compareBy<ScoredCard> { it.level ?: -1 }.thenByDescending { -it.idx },
        ) ?: return null
        val label = if (best.level != null) "Lv ${best.level}" else "Teman #${best.idx + 1}"
        return best.btn to label
    }

    private fun resetRecruitRoundState() {
        recruitDoneThisRound = false
        pendingRecruitAtMs = 0L
        teamCountBeforeRecruit = null
        recruitAttemptsThisRound = 0
        clickedRecruitCentersX.clear()
        scrolledToFriendBar = false
        scrolledAtMs = 0L
    }

    // -------------------------------------------------------------------------
    // Live HUD Level / XP Sampling & Enemy Boss OCR
    // -------------------------------------------------------------------------

    private fun maybeSampleHudXp(
        fullScreen: RgbFrame,
        vp: StageViewport,
        now: Long,
        emittedEvents: MutableList<RunnerEvent>,
        config: BotConfig,
    ) {
        val sampleGap = if (asyncHudXpTrigger != null) 6000L else 4200L
        if ((now - lastHudXpOcrAtMs) < sampleGap) return
        lastHudXpOcrAtMs = now
        val asyncTrigger = asyncHudXpTrigger
        if (asyncTrigger != null) {
            // Non-blocking background OCR on Android/VPS -> ZERO latency added to battle turns!
            asyncTrigger(fullScreen, vp, config)
            return
        }
        val lines = ocr.recognizeOutlinedTextLines(fullScreen, vp, Roi(12, 0, 134, 48))
        val reading = MissionOcrParser.parseHudXpAndLevel(lines) ?: return
        val leveledUp = xpTracker.recordHudReading(reading, now)
        if (leveledUp) {
            emittedEvents.add(RunnerEvent.LevelUp(xpTracker.currentLevelOrNull()))
        }
        if (config.stopAtTargetLevel && config.targetLevel > 0 && xpTracker.isLevelConfirmed()) {
            val curLv = xpTracker.currentLevelOrNull()
            if (curLv != null && curLv >= config.targetLevel) {
                emittedEvents.add(RunnerEvent.TargetReached("Target Level ${config.targetLevel} tercapai (Lv $curLv)!"))
            }
        }
    }

    private fun enrichEnemiesWithBossOcr(
        fullScreen: RgbFrame,
        vp: StageViewport,
        enemies: List<DetectedEnemy>,
        config: BotConfig,
        battleNumber: Int,
    ): List<DetectedEnemy> {
        if (enemies.size < 2) return enemies
        val needsBossNames = config.enemyTargetPriority == EnemyTargetPriority.BOSS_FIRST ||
            (config.enemyTargetPriority == EnemyTargetPriority.AUTO_SMART && battleNumber >= 3)
        if (!needsBossNames) return enemies

        // 1-shot per enemy slot per battle: if OCR already attempted a slot, NEVER stall future turns retrying!
        val missingAny = enemies.any { (it.barTop / 14) !in attemptedEnemyOcrSlots }
        if (missingAny) {
            val labelLines = ocr.recognizeLines(fullScreen, vp, Roi(255, 30, 222, 185))
            for (e in enemies) {
                val slotKey = e.barTop / 14
                attemptedEnemyOcrSlots.add(slotKey)
                val nearLines = labelLines.filter { line ->
                    line.centerY in (e.barTop - 22f)..(e.barTop + 4f) &&
                        line.centerX in (e.barLeft - 24f)..(e.barLeft + e.barWidth + 24f)
                }
                val combined = nearLines.joinToString(" ") { it.text }.trim()
                if (combined.isNotEmpty()) {
                    enemyNameCache[slotKey] = combined to MissionOcrParser.isBossEnemyName(combined)
                }
            }
        }

        return enemies.map { e ->
            val cached = enemyNameCache[e.barTop / 14]
            if (cached != null) e.copy(name = cached.first, isBoss = cached.second) else e
        }
    }

    // -------------------------------------------------------------------------
    // Auto-Reconnect & 3-Level Anti-Stuck Watchdog
    // -------------------------------------------------------------------------

    private fun maybeRunAutoReconnectAndWatchdog(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        recovery: RecoveryActions?,
        emittedEvents: MutableList<RunnerEvent>,
    ): RunnerStepResult? {
        if (!config.autoReconnectEnabled) return null

        val idleSinceProgressMs = now - lastProgressAtMs
        val frozenMs = now - lastFrameChangedAtMs

        // Fast Disconnect / Login / Play Now OCR check (runs every 3.5s once idle >= 3.5s)
        if (idleSinceProgressMs >= 3500L && (now - lastReconnectOcrAtMs) >= 3500L) {
            lastReconnectOcrAtMs = now
            val lines = ocr.recognizeLines(fullScreen, vp, Roi(45, 22, 390, 240))
            val recAction = MissionOcrParser.detectDisconnectOrLoginAction(lines)
            if (recAction != null) {
                recoveriesCount++
                emittedEvents.add(RunnerEvent.ReconnectTriggered(recAction.label))
                return fireTap(
                    recAction.kind,
                    recAction.label,
                    recAction.tapX,
                    recAction.tapY,
                    0.99f,
                    1500L,
                    RunnerPhase.GENERAL,
                    true,
                )
            }
        }

        // Blocking Village Daily / Gift / Spin / Announcement modal auto-claim & close
        // Strictly guarded against Mission Room screens so Watchdog NEVER misclicks Grade B or closes Mission Room's red X!
        if (idleSinceProgressMs >= 3800L && phase == RunnerPhase.GENERAL && !isMissionRoomScreenVisual(frame, gray)) {
            if (config.autoClaimVillagePopups) {
                val claimAct = VillagePopupHandler.detectClaimOrSpinPill(frame)
                if (claimAct != null) {
                    recoveriesCount++
                    return fireTap(
                        "village_popup_claim",
                        claimAct.description,
                        claimAct.tapX,
                        claimAct.tapY,
                        0.96f,
                        1000L,
                        RunnerPhase.GENERAL,
                        true,
                    )
                }
            }
            val closeWin = find("btn_win_close", gray, 0.70f, Roi(235, 4, 240, 140))
            if (closeWin.matched) {
                recoveriesCount++
                return fireTap(
                    "close_blocking_modal",
                    "Tutup Popup Penghalang",
                    closeWin.centerX,
                    closeWin.centerY,
                    closeWin.score,
                    900L,
                    RunnerPhase.GENERAL,
                    true,
                )
            }
        }

        // Escalating Stuck / Freeze Watchdog
        val timeoutMs = config.stuckTimeoutSeconds.coerceIn(20, 300) * 1000L
        if (idleSinceProgressMs < timeoutMs) return null
        if ((now - lastWatchdogActionAtMs) < 6000L) return null

        val stuckSec = (idleSinceProgressMs / 1000L).toInt()
        val isVisualFreeze = frozenMs >= timeoutMs

        // Level 1: Safe modal close / dialog advance tap
        if (watchdogLevelFired < 1) {
            watchdogLevelFired = 1
            lastWatchdogActionAtMs = now
            recoveriesCount++
            val detail = if (isVisualFreeze) "Layar freeze ${stuckSec}d · coba recovery Lv1" else "Idle ${stuckSec}d · coba recovery Lv1"
            emittedEvents.add(RunnerEvent.StuckAlert(stuckSec, 1, detail))

            val redX = BattleAnalyzer.detectRedModalCloseX(frame)
            if (redX != null) {
                return fireTap("watchdog_close_x", "Watchdog: Tutup Modal (X)", redX.first, redX.second, 0.95f, 1200L, RunnerPhase.GENERAL, false)
            }
            return fireTap("watchdog_nudge", "Watchdog: Lanjut Layar (${stuckSec}d)", 240f, 235f, 1.0f, 1200L, RunnerPhase.GENERAL, false)
        }

        // Level 2 (+20s): Press Android Back & reset phase
        if (watchdogLevelFired < 2 && idleSinceProgressMs >= timeoutMs + 20_000L) {
            watchdogLevelFired = 2
            lastWatchdogActionAtMs = now
            recoveriesCount++
            phase = RunnerPhase.GENERAL
            clearBattleState()
            resetRecruitRoundState()
            val detail = "Stuck ${stuckSec}d · Watchdog Lv2 (Back + Reset Fase)"
            emittedEvents.add(RunnerEvent.StuckAlert(stuckSec, 2, detail))
            val backed = recovery?.pressBack() ?: false
            lastStatus = "Watchdog: Recovery Lv2 (${stuckSec}d)"
            return RunnerStepResult("watchdog_back_reset", lastStatus, tapped = backed, events = emittedEvents.toList())
        }

        // Level 3 (+45s): Relaunch Ninja Saga app cleanly (max once per 90s)
        if (watchdogLevelFired < 3 &&
            config.autoRelaunchOnFreeze &&
            idleSinceProgressMs >= timeoutMs + 45_000L &&
            (now - lastRelaunchAtMs) >= 90_000L
        ) {
            watchdogLevelFired = 3
            lastWatchdogActionAtMs = now
            lastRelaunchAtMs = now
            lastProgressAtMs = now
            recoveriesCount++
            phase = RunnerPhase.GENERAL
            clearBattleState()
            resetRecruitRoundState()
            val detail = "Freeze/Stuck ${stuckSec}d · Auto-Relaunch Ninja Saga"
            emittedEvents.add(RunnerEvent.StuckAlert(stuckSec, 3, detail))
            emittedEvents.add(RunnerEvent.RelaunchGameRequested(detail))
            lastStatus = "Watchdog: Relaunch Game!"
            return RunnerStepResult("watchdog_relaunch", lastStatus, tapped = true, events = emittedEvents.toList())
        }

        return null
    }

    // -------------------------------------------------------------------------
    // Mission Room Navigation
    // -------------------------------------------------------------------------

    private fun checkMissionRoomNavigation(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        hasLowerGreenCheck: Boolean,
        villageAlreadyChecked: Boolean,
    ): RunnerStepResult? {
        val targetTitle = config.effectiveTitleQuery()

        // 1. Confirm OK modal (accept & start mission) — gated by fast green-pixel pre-filter!
        val confirmOk = if (hasLowerGreenCheck) {
            find("btn_mission_confirm_ok", gray, 0.58f, Roi(110, 120, 368, 165))
        } else {
            MatchResult("btn_mission_confirm_ok", false, 0f, 0, 0, 0, 0)
        }
        if (confirmOk.matched && isGreenCheckButton(frame, confirmOk)) {
            val wrongReject = maybeRejectWrongMissionConfirm(fullScreen, vp, frame, config, fireTap)
            if (wrongReject != null) return wrongReject
            return fireMissionConfirmTap(confirmOk.centerX, confirmOk.centerY, confirmOk.score, now, fireTap)
        }

        // 2. Fast multi-scale checks for Open Scroll (Next Page arrow) & Grade S/A/B/C scroll list
        val nextPage = find("btn_mission_next_page", gray, 0.56f, Roi(210, 170, 268, 115))
        val gradeA = find("btn_grade_a_mission", gray, 0.60f, Roi(185, 82, 280, 106))
        val gradeAValid = gradeA.matched && (gradeA.score >= 0.64f || hasBlueScrollPixels(frame, gradeA))

        // 2b. Pure-color Mission Confirm OK fallback for compressed/blurry Cloud VPS screens where template misses!
        // Strictly guarded so it NEVER fires on Level Up!, Battle Victory, Mission Success, or non-confirm screens.
        if (!confirmOk.matched &&
            hasLowerGreenCheck &&
            !nextPage.matched &&
            !gradeAValid &&
            !BattleAnalyzer.looksLikeWhiteLevelUpBanner(frame)
        ) {
            val confirmCircle = BattleAnalyzer.detectGreenCheckCircle(frame, 120, 130, 474, 272)
            if (confirmCircle != null) {
                val recentRowSelect = phase == RunnerPhase.MISSION_ROOM &&
                    lastMissionRowTapAtMs > 0L &&
                    (now - lastMissionRowTapAtMs) < 10_000L
                val modalLines = if (!recentRowSelect && (now - lastMissionRoomFallbackOcrAtMs) >= 850L) {
                    lastMissionRoomFallbackOcrAtMs = now
                    ocr.recognizeLines(fullScreen, vp, Roi(165, 22, 305, 195))
                } else {
                    emptyList()
                }
                val ocrConfirmed = !recentRowSelect && MissionOcrParser.looksLikeMissionConfirmModal(modalLines, targetTitle)
                if (recentRowSelect || ocrConfirmed) {
                    val wrongReject = maybeRejectWrongMissionConfirm(fullScreen, vp, frame, config, fireTap, preReadLines = modalLines.ifEmpty { null })
                    if (wrongReject != null) return wrongReject
                    return fireMissionConfirmTap(confirmCircle.first, confirmCircle.second, 0.95f, now, fireTap)
                }
            }
        }

        // 3. Open Mission Scroll (Next Page arrow visible)
        if (nextPage.matched) {
            return handleOpenMissionScroll(
                fullScreen = fullScreen,
                vp = vp,
                frame = frame,
                gray = gray,
                config = config,
                now = now,
                fireTap = fireTap,
                nextArrowX = nextPage.centerX,
                nextArrowY = nextPage.centerY,
                nextArrowScore = nextPage.score,
                preReadOcrLines = null,
            )
        }

        // 4. Grade S/A/B/C Scroll selection in Mission Room (fast template match)
        if (gradeAValid) {
            return fireGradeSelectionTap(gradeA.centerX, gradeA.centerY, gradeA.score, config.effectiveGrade(), fireTap)
        }

        // 4b. Pure-color Grade S/A/B/C vertical scroll stack fallback (Royal Blue + Bright Green + Vivid Purple)
        // Recovers immediately on blurry/stretched Cloud VPS screens even when BOTH template & OCR miss!
        val gradeStack = detectMissionRoomGradeStack(frame)
        if (gradeStack != null) {
            return fireGradeSelectionTap(gradeStack.first, gradeStack.second, 0.94f, config.effectiveGrade(), fireTap)
        }

        // 4c. 3-button Battle/Mission submenu popup (`Mission Room` / `Challenge Friends` / `Live PvP`)
        val submenuHit = detectBattleMissionSubmenu(frame)
        if (submenuHit != null) {
            resetScrollTrackingState()
            return fireTap(
                "open_mission_room_submenu",
                "Buka Mission Room (Menu)",
                submenuHit.first,
                submenuHit.second,
                0.99f,
                260L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
        }

        // 5. Mission Room OCR + Open-Scroll Visual Fallback:
        // Handles (a) Battle/Mission submenu via OCR, (b) accidental 'Special' tab -> tap 'Story',
        // (c) blurry Grade S/A/B/C list via OCR, and (d) open Mission Scroll when '>' template missed!
        val visualOpenScroll = detectOpenScrollGrade(frame) != MissionGrade.NONE && detectRedScrollBackButton(frame) != null
        val allowFallbackScan = visualOpenScroll ||
            phase == RunnerPhase.MISSION_ROOM ||
            (now - lastProgressAtMs) >= 1400L
        if (allowFallbackScan && (visualOpenScroll || (now - lastMissionRoomFallbackOcrAtMs) >= 900L)) {
            val fbLines = if ((now - lastMissionRoomFallbackOcrAtMs) >= 900L) {
                lastMissionRoomFallbackOcrAtMs = now
                ocr.recognizeLines(fullScreen, vp, Roi(145, 14, 330, 248))
            } else {
                emptyList()
            }

            // 5.0. 3-button Battle/Mission submenu via OCR fallback
            val ocrSubmenu = MissionOcrParser.findMissionRoomSubmenuButton(fbLines)
            if (ocrSubmenu != null) {
                resetScrollTrackingState()
                return fireTap(
                    "open_mission_room_submenu",
                    "Buka Mission Room (Menu)",
                    ocrSubmenu.first,
                    ocrSubmenu.second,
                    0.97f,
                    260L,
                    RunnerPhase.MISSION_ROOM,
                    true,
                )
            }

            // 5a. Accidental Special tab -> switch back to Story tab!
            val storyTab = MissionOcrParser.findStoryTabToRecoverFromSpecial(fbLines)
            if (storyTab != null) {
                resetScrollTrackingState()
                return fireTap(
                    "switch_mission_story_tab",
                    "Pindah ke Tab Story",
                    storyTab.first,
                    storyTab.second,
                    0.96f,
                    450L,
                    RunnerPhase.MISSION_ROOM,
                    true,
                )
            }

            // 5b. Grade S/A/B/C list via OCR when template & color stack missed
            val ocrGradeTarget = MissionOcrParser.findGradeScrollTapTarget(fbLines, config.effectiveGrade())
            if (ocrGradeTarget != null) {
                return fireGradeSelectionTap(
                    ocrGradeTarget.first,
                    ocrGradeTarget.second,
                    0.95f,
                    config.effectiveGrade(),
                    fireTap,
                    directTargetY = true,
                )
            }

            // 5c. Open Mission Scroll detected via OCR or colored roller + Back button even though '>' template missed!
            val ratioInfo = MissionOcrParser.findPageRatioLine(fbLines)
            val ocrLooksLikeOpenScroll = visualOpenScroll ||
                ratioInfo != null ||
                MissionOcrParser.isLastPage(fbLines) ||
                (targetTitle.isNotBlank() && MissionOcrParser.findMatchingMissionLine(fbLines, targetTitle, config.missionMode.rewardXp) != null)
            if (ocrLooksLikeOpenScroll) {
                val inferredNextX = ratioInfo?.third?.let { (it.right + 22f).coerceIn(362f, 430f) } ?: 408f
                val inferredNextY = ratioInfo?.third?.centerY?.coerceIn(202f, 232f) ?: 218f
                return handleOpenMissionScroll(
                    fullScreen = fullScreen,
                    vp = vp,
                    frame = frame,
                    gray = gray,
                    config = config,
                    now = now,
                    fireTap = fireTap,
                    nextArrowX = inferredNextX,
                    nextArrowY = inferredNextY,
                    nextArrowScore = 0.92f,
                    preReadOcrLines = fbLines.ifEmpty { null },
                )
            }
        }

        // 6. Village -> Mission Room button (skip if Village Guard already scanned it this tick!)
        if (!villageAlreadyChecked) {
            val missionRoom = find("btn_mission_room", gray, 0.64f, Roi(28, 82, 135, 68))
            if (missionRoom.matched) {
                resetScrollTrackingState()
                return fireTap(
                    "open_mission_room",
                    "Buka Mission Room",
                    missionRoom.centerX,
                    missionRoom.centerY,
                    missionRoom.score,
                    280L,
                    RunnerPhase.MISSION_ROOM,
                    true,
                )
            }
        }

        lastStatus = "Scan · NP:${(nextPage.score * 100).toInt()} OK:${(confirmOk.score * 100).toInt()} GA:${(gradeA.score * 100).toInt()}"
        return null
    }

    private fun resetScrollTrackingState() {
        pageFlipCount = 0
        lastPageSawCount = 0
        consecutiveNoMoveFlips = 0
        lastMissionPageSig = null
        sigBeforePageFlip = null
    }

    private fun expectedMissionLevel(mode: MissionMode): Int = when (mode) {
        MissionMode.THE_LEGENDARY_WEAPON -> 78
        MissionMode.SAVE_THE_TEMPLE -> 60
        MissionMode.FIERCE_CATS -> 45
        MissionMode.ASSASSINS_PLOT -> 40
        else -> 0
    }

    /**
     * Ported from PC `bot/runner.py`: before accepting a Mission Confirm modal, verify OCR did NOT open
     * the wrong mission (e.g., Lv 44 "Request from the Rock Village" while farming Lv 78 "The Legendary Weapon").
     * If clearly wrong, press the Red Back button instead of starting the wrong mission!
     */
    private fun maybeRejectWrongMissionConfirm(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        config: BotConfig,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        preReadLines: List<OcrLine>? = null,
    ): RunnerStepResult? {
        val targetTitle = config.effectiveTitleQuery()
        if (targetTitle.isBlank() || wrongConfirmRejectCount >= 3) return null
        val lines = preReadLines ?: ocr.recognizeOutlinedTextLines(fullScreen, vp, Roi(165, 22, 305, 175))
        if (lines.isEmpty()) return null
        val wrong = MissionOcrParser.isWrongMissionConfirmModal(
            lines = lines,
            targetTitle = targetTitle,
            expectedLevel = expectedMissionLevel(config.missionMode),
            expectedRewardXp = config.missionMode.rewardXp,
        )
        if (!wrong) return null
        wrongConfirmRejectCount++
        lastMissionRowTapAtMs = 0L
        lastMissionPageSig = null
        sigBeforePageFlip = null
        val (bx, by) = detectRedScrollBackButton(frame) ?: (238f to 218f)
        return fireTap(
            "reject_wrong_mission_confirm",
            "Salah Misi · Kembali",
            bx,
            by,
            0.99f,
            360L,
            RunnerPhase.MISSION_ROOM,
            true,
        )
    }

    private fun fireMissionConfirmTap(
        cx: Float,
        cy: Float,
        score: Float,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
    ): RunnerStepResult {
        runStartedAtMs = now
        resetScrollTrackingState()
        lastMissionRowTapAtMs = 0L
        wrongConfirmRejectCount = 0
        battleNumber = 0
        turnNumber = 0
        clearBattleState()
        return fireTap(
            "mission_confirm_ok",
            "Mulai Misi!",
            cx,
            cy,
            score,
            260L,
            RunnerPhase.GENERAL,
            true,
        )
    }

    private fun fireGradeSelectionTap(
        anchorX: Float,
        anchorY: Float,
        score: Float,
        targetGrade: MissionGrade,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        directTargetY: Boolean = false,
    ): RunnerStepResult? {
        resetScrollTrackingState()
        lastMissionRowTapAtMs = 0L
        return when (targetGrade) {
            MissionGrade.GRADE_S -> fireTap(
                "open_grade_s",
                "Buka Grade S",
                anchorX,
                if (directTargetY) anchorY else anchorY - 47.5f,
                score,
                260L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
            MissionGrade.GRADE_A -> fireTap(
                "open_grade_a",
                "Buka Grade A",
                anchorX,
                anchorY,
                score,
                260L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
            MissionGrade.GRADE_B -> fireTap(
                "open_grade_b",
                "Buka Grade B",
                anchorX,
                if (directTargetY) anchorY else anchorY + 47.5f,
                score,
                260L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
            MissionGrade.GRADE_C -> fireTap(
                "open_grade_c",
                "Buka Grade C",
                anchorX,
                if (directTargetY) anchorY else anchorY + 94f,
                score,
                260L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
            MissionGrade.NONE -> null
        }
    }

    private fun handleOpenMissionScroll(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        nextArrowX: Float,
        nextArrowY: Float,
        nextArrowScore: Float,
        preReadOcrLines: List<OcrLine>?,
    ): RunnerStepResult {
        val targetTitle = config.effectiveTitleQuery()
        val targetGrade = config.effectiveGrade()
        val colorGrade = detectOpenScrollGrade(frame)

        // Wrong-Grade Scroll Guard (e.g., accidentally opened Grade B/C while targeting Grade A):
        // Immediately back out instead of flipping 7 pages in the wrong scroll!
        if (targetGrade in setOf(MissionGrade.GRADE_A, MissionGrade.GRADE_B, MissionGrade.GRADE_C) &&
            colorGrade != MissionGrade.NONE &&
            colorGrade != targetGrade
        ) {
            resetScrollTrackingState()
            val (bx, by) = detectRedScrollBackButton(frame) ?: (247f to 218f)
            return fireTap(
                "exit_wrong_grade_scroll",
                "Salah Grade · Kembali",
                bx,
                by,
                0.98f,
                360L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
        }

        val pageSig = computeScrollListSignature(frame)

        // Anti-double-flip guard + Same-Page Stuck detector:
        // After tapping Next Page on Cloud VPS, wait until scroll pixels actually change (up to 750ms).
        // If two flips in a row leave pixels unchanged, we know we reached the last page even if OCR missed '7/7'!
        val beforeFlip = sigBeforePageFlip
        if (beforeFlip != null) {
            val moved = BattleAnalyzer.signatureDiff(beforeFlip, pageSig) >= 2.8f
            if (moved) {
                sigBeforePageFlip = null
                consecutiveNoMoveFlips = 0
                lastMissionPageSig = null
            } else if ((now - lastPageFlipAtMs) < 750L) {
                lastStatus = "Memuat hal. ${if (lastSeenPageCur > 0) lastSeenPageCur + 1 else pageFlipCount + 1}..."
                return RunnerStepResult("wait_page_flip", lastStatus, tapped = false)
            } else {
                sigBeforePageFlip = null
                consecutiveNoMoveFlips++
                lastMissionPageSig = null
            }
        }

        // OCR-PRIMARY Mission Scroll reading with white-outlined-text preprocessing (cached by scroll signature!)
        val prevSig = lastMissionPageSig
        val ocrLines = if (prevSig != null &&
            (now - lastMissionPageOcrAtMs) < 1200L &&
            BattleAnalyzer.signatureDiff(prevSig, pageSig) < 2.2f
        ) {
            lastMissionPageOcrLines
        } else {
            val fresh = ocr.recognizeOutlinedTextLines(fullScreen, vp, Roi(165, 0, 310, 240))
            val combined = if (fresh.isEmpty() && !preReadOcrLines.isNullOrEmpty()) preReadOcrLines else fresh
            lastMissionPageSig = pageSig
            lastMissionPageOcrAtMs = now
            lastMissionPageOcrLines = combined
            combined
        }

        // Secondary OCR Wrong-Grade Guard (also catches Grade S silver scroll vs Grade A!)
        val ocrGrade = MissionOcrParser.detectOpenScrollGradeFromOcr(ocrLines)
        if (colorGrade == MissionGrade.NONE &&
            ocrGrade != MissionGrade.NONE &&
            targetGrade in setOf(MissionGrade.GRADE_S, MissionGrade.GRADE_A, MissionGrade.GRADE_B, MissionGrade.GRADE_C) &&
            ocrGrade != targetGrade
        ) {
            resetScrollTrackingState()
            val (bx, by) = detectRedScrollBackButton(frame) ?: (247f to 218f)
            return fireTap(
                "exit_wrong_grade_scroll",
                "Salah Grade · Kembali",
                bx,
                by,
                0.98f,
                360L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
        }

        val pageRatio = MissionOcrParser.parsePageRatio(ocrLines)
        if (pageRatio != null) {
            lastSeenPageCur = pageRatio.first
            lastSeenPageTotal = pageRatio.second
        }

        if (targetTitle.isNotBlank() && ocrLines.isNotEmpty()) {
            val hitLine = MissionOcrParser.findMatchingMissionLine(
                lines = ocrLines,
                targetTitle = targetTitle,
                expectedRewardXp = config.missionMode.rewardXp,
            )
            if (hitLine != null) {
                lastPageSawCount = 0
                lastMissionPageSig = null
                sigBeforePageFlip = null
                lastMissionRowTapAtMs = now
                return fireTap(
                    "select_mission_row",
                    "Pilih: ${hitLine.text.take(24)}",
                    hitLine.centerX.coerceIn(220f, 430f),
                    hitLine.centerY.coerceIn(60f, 200f),
                    0.99f,
                    260L,
                    RunnerPhase.MISSION_ROOM,
                    true,
                )
            }
        }

        // Bulletproof Last-Page Row-1 Guarantee for Lv 78 "The Legendary Weapon":
        // STRICT DOUBLE-LOCK:
        // 1. NEVER fires if OCR says we are on an earlier page (e.g. 1/7..6/7, where Row 1 is Lv 44 Rock Village!)
        // 2. Requires EITHER last-page OCR (`7/7` / `"This is the last page."`), OR >= 5 flips, OR >= 1 unchanged flip!
        // 3. `hasSingleMissionRowOnLastPage` verifies the ENTIRE lower scroll (`y=112..196`) has ZERO Row 2/3 brown bars!
        val isOnLastPage = MissionOcrParser.isLastPage(ocrLines)
        val clearlyEarlierPage = pageRatio != null && pageRatio.first < pageRatio.second
        val reachedLastPageSignal = isOnLastPage || pageFlipCount >= 5 || consecutiveNoMoveFlips >= 1
        if (config.missionMode == MissionMode.THE_LEGENDARY_WEAPON &&
            !clearlyEarlierPage &&
            reachedLastPageSignal &&
            (colorGrade == MissionGrade.GRADE_A || colorGrade == MissionGrade.NONE) &&
            hasSingleMissionRowOnLastPage(frame)
        ) {
            lastPageSawCount = 0
            lastMissionPageSig = null
            sigBeforePageFlip = null
            lastMissionRowTapAtMs = now
            val row1X = (nextArrowX - 88f).coerceIn(272f, 340f)
            return fireTap(
                "select_mission_row",
                "Pilih: The Legendary Weapon (Hal. Akhir)",
                row1X,
                85f,
                0.96f,
                260L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
        }

        // High-confidence template fallback ONLY when OCR returned no lines at all (e.g. NoOp OCR in tests)
        val rowKey = config.missionMode.rowTemplate
        val earlySkip = config.missionMode == MissionMode.THE_LEGENDARY_WEAPON &&
            (clearlyEarlierPage || (!isOnLastPage && pageFlipCount < 5 && !hasSingleMissionRowOnLastPage(frame)))
        if (rowKey != null && ocrLines.isEmpty() && !earlySkip) {
            val rowMatch = matchMissionRow(rowKey, gray)
            if (rowMatch.matched) {
                lastPageSawCount = 0
                lastMissionPageSig = null
                sigBeforePageFlip = null
                lastMissionRowTapAtMs = now
                return fireTap(
                    "select_mission_row",
                    "Pilih Misi Target",
                    rowMatch.centerX,
                    rowMatch.centerY,
                    rowMatch.score,
                    260L,
                    RunnerPhase.MISSION_ROOM,
                    true,
                )
            }
        }

        if (isOnLastPage) {
            lastPageSawCount++
            if (lastPageSawCount < 2 && consecutiveNoMoveFlips < 2) {
                lastStatus = "Baca halaman akhir ($lastSeenPageCur/$lastSeenPageTotal)..."
                return RunnerStepResult("wait_last_page_render", lastStatus, tapped = false)
            }
            resetScrollTrackingState()
            val (bx, by) = detectRedScrollBackButton(frame) ?: (247f to 218f)
            return fireTap(
                "scroll_back_last_page",
                "Halaman Akhir · Kembali",
                bx,
                by,
                1.0f,
                360L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
        }
        lastPageSawCount = 0

        if (consecutiveNoMoveFlips >= 2 || pageFlipCount >= 9) {
            resetScrollTrackingState()
            val (bx, by) = detectRedScrollBackButton(frame) ?: (247f to 218f)
            return fireTap(
                "scroll_back_last_page",
                "Reset Halaman Misi",
                bx,
                by,
                1.0f,
                360L,
                RunnerPhase.MISSION_ROOM,
                true,
            )
        }

        val approachingLast = (lastSeenPageTotal >= 2 && lastSeenPageCur >= lastSeenPageTotal - 1) ||
            (config.missionMode == MissionMode.THE_LEGENDARY_WEAPON && pageFlipCount >= 5)
        val flipGapMs = if (approachingLast) 380L else 240L
        if (lastPageFlipAtMs > 0L && (now - lastPageFlipAtMs) < flipGapMs) {
            lastStatus = "Memuat hal. ${if (lastSeenPageCur > 0) lastSeenPageCur + 1 else pageFlipCount + 1}..."
            return RunnerStepResult("wait_page_flip", lastStatus, tapped = false)
        }

        val r = fireTap(
            "mission_next_page",
            "Hal. Berikutnya (${if (lastSeenPageCur > 0) "$lastSeenPageCur/$lastSeenPageTotal" else "${pageFlipCount + 1}"})",
            nextArrowX,
            nextArrowY,
            nextArrowScore,
            flipGapMs,
            RunnerPhase.MISSION_ROOM,
            true,
        )
        if (r.tapped) {
            pageFlipCount++
            lastPageFlipAtMs = now
            lastMissionPageSig = null
            sigBeforePageFlip = pageSig
        }
        return r
    }

    private fun blacklistDecision(decisionId: String) {
        when {
            decisionId.startsWith("cast_") -> blockedTurnSlots.add(decisionId.removePrefix("cast_"))
            decisionId == "charge" -> blockedTurnSlots.add("CHARGE")
        }
    }

    private fun matchMissionRow(rowKey: String, gray: FloatArray): MatchResult {
        val roi = Roi(170, 30, 305, 235)
        val full = find(rowKey, gray, 0.72f, roi)
        if (full.matched) return full

        val halves = templates.getTitleHalves(rowKey) ?: return full
        val leftHit = matcher.matchMultiScale(
            gray,
            StageViewport.CANONICAL_W,
            StageViewport.CANONICAL_H,
            halves.first,
            0.74f,
            roi,
            activeIntegral,
        )
        if (!leftHit.matched) {
            return if (leftHit.score > full.score) full.copy(score = leftHit.score) else full
        }
        val rx = (leftHit.x + leftHit.width - 10).coerceIn(roi.x, StageViewport.CANONICAL_W - 20)
        val ry = (leftHit.y - 6).coerceIn(0, StageViewport.CANONICAL_H - 20)
        val rightRoi = Roi(
            x = rx,
            y = ry,
            w = (StageViewport.CANONICAL_W - rx).coerceAtMost(leftHit.width + 45),
            h = (leftHit.height + 12).coerceAtMost(StageViewport.CANONICAL_H - ry),
        )
        val rightHit = matcher.matchMultiScale(
            gray,
            StageViewport.CANONICAL_W,
            StageViewport.CANONICAL_H,
            halves.second,
            0.74f,
            rightRoi,
            activeIntegral,
        )
        if (rightHit.matched && abs(leftHit.y - rightHit.y) <= 6 && rightHit.x > leftHit.x) {
            val combinedW = (rightHit.x + rightHit.width) - leftHit.x
            val combinedScore = (leftHit.score + rightHit.score) * 0.5f
            return MatchResult(rowKey, true, combinedScore, leftHit.x, leftHit.y, combinedW, leftHit.height)
        }
        return full
    }

    /**
     * Locates the exact center of the green rectangular "Play" button below Slot 6 on the Select Character
     * screen (`x=335..448, y=223..252`). Strictly inside the tan lower-right card border (zero green pixels
     * when no character is selected; vivid dark/bright green pill when selected!) across 20:9, 16:9 VPS, and Full Stretch.
     */
    private fun detectGreenPlayButton(frame: RgbFrame): Pair<Float, Float>? {
        val x0 = 335.coerceIn(0, frame.width - 1)
        val x1 = 448.coerceIn(x0, frame.width - 1)
        val y0 = 223.coerceIn(0, frame.height - 1)
        val y1 = 252.coerceIn(y0, frame.height - 1)
        var greenPx = 0
        var sumX = 0L
        var sumY = 0L
        var minGx = x1
        var maxGx = x0
        var minGy = y1
        var maxGy = y0
        for (y in y0..y1) {
            for (x in x0..x1) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (g >= 75 && g > r + 24 && g > b + 24) {
                    greenPx++
                    sumX += x
                    sumY += y
                    if (x < minGx) minGx = x
                    if (x > maxGx) maxGx = x
                    if (y < minGy) minGy = y
                    if (y > maxGy) maxGy = y
                }
            }
        }
        val spanW = maxGx - minGx + 1
        val spanH = maxGy - minGy + 1
        // Play button is a crisp horizontal green pill (~36..68px wide, ~11..24px tall)
        if (greenPx >= 140 && spanW in 24..88 && spanH in 8..30 && spanW > spanH * 1.4f) {
            return (sumX.toFloat() / greenPx.toFloat()) to (sumY.toFloat() / greenPx.toFloat())
        }
        return null
    }

    private fun checkSelectCharacterScreen(
        fullScreen: RgbFrame,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        hasLowerGreenCheck: Boolean,
    ): RunnerStepResult? {
        if (inBattle) return null

        // 1. Direct green Play button template (multi-scale, fast <2ms)
        val playTemplate = if (hasLowerGreenCheck) {
            find("btn_play_character", gray, 0.62f, Roi(290, 200, 188, 86))
        } else {
            MatchResult("btn_play_character", false, 0f, 0, 0, 0, 0)
        }
        if (playTemplate.matched && detectGreenPlayButton(frame) != null) {
            return fireTap(
                "play_character",
                "Masuk Karakter (Play)",
                playTemplate.centerX,
                playTemplate.centerY,
                playTemplate.score,
                400L,
                RunnerPhase.GENERAL,
                true,
            )
        }

        // 2. Fast visual template match on the "Select Character" scroll header (multi-scale, <2ms)
        val charHeaderMatch = find("popup_select_character", gray, 0.50f, Roi(8, 0, 315, 88))
        var onSelectChar = charHeaderMatch.matched

        // 3. Full-screen uncropped OCR fallback (NEVER cuts off "Select" in AUTO_BLACKBAR_5_3 mode!)
        val charOcrCooldown = when {
            lastActionId.startsWith("select_character_") -> 450L
            lastActionId.isEmpty() -> 0L
            else -> 950L
        }
        if (!onSelectChar && (now - lastCharOcrAtMs) >= charOcrCooldown) {
            lastCharOcrAtMs = now
            val fullVp = StageViewport.detect(fullScreen.width, fullScreen.height, DisplayAspectMode.FULL_STRETCH)
            val headerLines = ocr.recognizeLines(fullScreen, fullVp, Roi(28, 6, 290, 74))
            if (MissionOcrParser.isSelectCharacterScreen(headerLines)) {
                onSelectChar = true
            }
        }

        if (!onSelectChar) return null

        // Step 2: Character already highlighted -> tap exact green Play button center!
        val playPos = detectGreenPlayButton(frame)
        if (playPos != null) {
            return fireTap(
                "play_character",
                "Masuk Karakter (Play)",
                playPos.first,
                playPos.second,
                0.98f,
                400L,
                RunnerPhase.GENERAL,
                true,
            )
        }

        // Step 1: Tap configured Character Slot 1..6 (verified dead-center across 20:9, 16:9 VPS, and Full Stretch!)
        val slotIdx = config.characterSlot.coerceIn(1, 6) - 1
        val col = slotIdx % 2
        val row = slotIdx / 2
        val sx = 221f + col * 134f
        val sy = 98f + row * 52f
        return fireTap(
            "select_character_slot${slotIdx + 1}",
            "Pilih Slot Karakter ${slotIdx + 1}",
            sx,
            sy,
            0.98f,
            400L,
            RunnerPhase.GENERAL,
            true,
        )
    }

    private fun isGreenCheckButton(frame: RgbFrame, match: MatchResult): Boolean {
        if (match.score >= 0.70f) return true
        val cx = match.centerX.toInt().coerceIn(4, frame.width - 5)
        val cy = match.centerY.toInt().coerceIn(4, frame.height - 5)
        var greenPx = 0
        var total = 0
        for (y in (cy - 4)..(cy + 4)) {
            for (x in (cx - 4)..(cx + 4)) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (g >= 82 && g > r + 22 && g > b + 22) greenPx++
                total++
            }
        }
        return total > 0 && (greenPx.toFloat() / total.toFloat()) >= 0.16f
    }

    private fun clearBattleState() {
        inBattle = false
        turnNumber = 0
        lastAttackButtonSeenMs = 0L
        lastBattleDecisionId = ""
        sameBattleDecisionAttempts = 0
        blockedTurnSlots.clear()
        targetedThisTurn = false
        lastTargetedEnemyHpRatio = null
        lastFocusedEnemyLabel = ""
        lastAliveEnemyCount = 0
        enemyNameCache.clear()
        attemptedEnemyOcrSlots.clear()
    }

    private fun resolveViewport(fullScreen: RgbFrame, mode: DisplayAspectMode): StageViewport {
        val prev = cachedViewport
        viewportRefreshCounter++
        if (prev != null &&
            cachedAspectMode == mode &&
            prev.screenWidth == fullScreen.width &&
            prev.screenHeight == fullScreen.height &&
            viewportRefreshCounter % 15 != 0
        ) {
            return prev
        }
        val detected = StageViewport.detectFromFrame(fullScreen, mode)
        cachedViewport = detected
        cachedAspectMode = mode
        return detected
    }

    // -------------------------------------------------------------------------
    // Bulletproof Level Up! Popup (Cloud VPS & Phone Resolution-Agnostic)
    // & Special Modes (Hunting House, Eudemon Garden, Event Boss)
    // -------------------------------------------------------------------------

    private fun isMissionRoomMode(mode: MissionMode): Boolean =
        mode !in setOf(
            MissionMode.AUTO_BATTLE_ONLY,
            MissionMode.HUNTING_HOUSE,
            MissionMode.EUDEMON_GARDEN,
            MissionMode.EVENT_BOSS,
            MissionMode.EXAM_MINIGAME,
        )

    /**
     * Ultra-cheap (<0.04ms) color pre-filter: checks whether any vivid green checkmark pixels exist
     * in the lower/right popup region (`x=100..476, y=112..280`). Skips 9–12 heavy multi-scale NCC
     * popup scans per frame during normal combat and walking!
     */
    private fun hasLowerGreenCheckPixels(frame: RgbFrame): Boolean {
        val xEnd = minOf(476, frame.width - 1)
        val yEnd = minOf(282, frame.height - 1)
        val argb = frame.argb
        val fw = frame.width
        var hits = 0
        var y = 112
        while (y <= yEnd) {
            val row = y * fw
            var x = 100
            while (x <= xEnd) {
                val px = argb[row + x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (g >= 88 && g > r + 24 && g > b + 24) {
                    hits++
                    if (hits >= 5) return true
                }
                x += 3
            }
            y += 3
        }
        return false
    }

    private fun hasBlueScrollPixels(frame: RgbFrame, match: MatchResult): Boolean {
        val x0 = (match.x - 16).coerceIn(0, frame.width - 1)
        val x1 = (match.x + match.width + 16).coerceIn(x0, frame.width - 1)
        val y0 = (match.y - 6).coerceIn(0, frame.height - 1)
        val y1 = (match.y + match.height + 6).coerceIn(y0, frame.height - 1)
        var blue = 0
        var total = 0
        for (y in y0..y1 step 2) {
            for (x in x0..x1 step 2) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (b >= 145 && b > r + 50 && g in 45..195) blue++
                total++
            }
        }
        return total > 0 && (blue.toFloat() / total.toFloat()) >= 0.10f
    }

    /**
     * Detects Ninja Saga's 3-button Village Battle/Mission submenu popup (`Mission Room` / `Challenge Friends` / `Live PvP`):
     * 3 evenly-spaced wide glossy green horizontal pills stacked in a single center column (`cx ≈ 235`) over a warm brown panel.
     * MUST run BEFORE Village `btn_mission_room` because the background Village `Mission Room` building remains visible behind it!
     * Returns the exact center `(x, y)` of the top green `Mission Room` button, or null on any other screen.
     */
    internal fun detectBattleMissionSubmenu(frame: RgbFrame): Pair<Float, Float>? {
        val x0 = 148.coerceIn(0, frame.width - 1)
        val x1 = 336.coerceIn(x0, frame.width - 1)
        val y0 = 66.coerceIn(0, frame.height - 1)
        val y1 = 220.coerceIn(y0, frame.height - 1)

        data class GreenBand(val minY: Int, val maxY: Int, val cx: Float, val width: Int) {
            val cy: Float get() = (minY + maxY) * 0.5f
            val height: Int get() = maxY - minY + 1
        }

        val bands = mutableListOf<GreenBand>()
        var curMinY = -1
        var curMaxY = -1
        var curSumX = 0L
        var curPx = 0
        var curMinX = x1
        var curMaxX = x0

        fun flushBand() {
            if (curMinY >= 0 && curPx > 0) {
                val bw = curMaxX - curMinX + 1
                val bh = curMaxY - curMinY + 1
                if (bh in 10..36 && bw in 60..172) {
                    bands.add(GreenBand(curMinY, curMaxY, curSumX.toFloat() / curPx.toFloat(), bw))
                }
            }
            curMinY = -1
            curMaxY = -1
            curSumX = 0L
            curPx = 0
            curMinX = x1
            curMaxX = x0
        }

        for (y in y0..y1 step 2) {
            var gCnt = 0
            var rowSumX = 0L
            var rowMinX = x1
            var rowMaxX = x0
            for (x in x0..x1 step 2) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (g >= 70 && (g - r) >= 24 && (g - b) >= 24) {
                    gCnt++
                    rowSumX += x
                    if (x < rowMinX) rowMinX = x
                    if (x > rowMaxX) rowMaxX = x
                }
            }
            val isGreenRow = gCnt >= 10 && (rowMaxX - rowMinX) >= 50
            if (isGreenRow) {
                if (curMinY < 0) {
                    curMinY = y
                    curMaxY = y
                } else if (y - curMaxY <= 10) {
                    curMaxY = y
                } else {
                    flushBand()
                    curMinY = y
                    curMaxY = y
                }
                curSumX += rowSumX
                curPx += gCnt
                if (rowMinX < curMinX) curMinX = rowMinX
                if (rowMaxX > curMaxX) curMaxX = rowMaxX
            } else if (curMinY >= 0 && (y - curMaxY) > 10) {
                flushBand()
            }
        }
        flushBand()

        if (bands.size < 3) return null

        for (i in 0..(bands.size - 3)) {
            val p1 = bands[i]
            val p2 = bands[i + 1]
            val p3 = bands[i + 2]
            if (p1.cx !in 182f..298f) continue
            if (abs(p1.cx - p2.cx) > 20f || abs(p2.cx - p3.cx) > 20f) continue
            val dy12 = p2.cy - p1.cy
            val dy23 = p3.cy - p2.cy
            if (dy12 !in 22f..48f || dy23 !in 22f..48f || abs(dy12 - dy23) > 12f) continue

            // Verify warm brown wooden modal background sits in the gaps between the 3 green buttons
            if (hasWarmBrownGap(frame, p1.cx.toInt(), p1.maxY + 2, p2.minY - 2) &&
                hasWarmBrownGap(frame, p2.cx.toInt(), p2.maxY + 2, p3.minY - 2)
            ) {
                return p1.cx to p1.cy
            }
        }
        return null
    }

    private fun hasWarmBrownGap(frame: RgbFrame, centerX: Int, yStart: Int, yEnd: Int): Boolean {
        if (yEnd < yStart) return false
        val x0 = (centerX - 42).coerceIn(0, frame.width - 1)
        val x1 = (centerX + 42).coerceIn(x0, frame.width - 1)
        val sy0 = yStart.coerceIn(0, frame.height - 1)
        val sy1 = yEnd.coerceIn(sy0, frame.height - 1)
        var brown = 0
        var total = 0
        for (y in sy0..sy1 step 2) {
            for (x in x0..x1 step 4) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r >= 95 && g in 55..170 && b <= 115 && (r - b) >= 24) brown++
                total++
            }
        }
        return total > 0 && (brown.toFloat() / total.toFloat()) >= 0.40f
    }

    /**
     * Detects the bottom colored roller of an open Mission Scroll (`x=235..410, y=242..270`),
     * which is NEVER obscured by the top `"This is the last page."` banner!
     * Royal Blue = Grade A, Vivid Green = Grade B, Vivid Purple = Grade C.
     */
    internal fun detectOpenScrollGrade(frame: RgbFrame): MissionGrade {
        val x0 = 235.coerceIn(0, frame.width - 1)
        val x1 = 410.coerceIn(x0, frame.width - 1)
        val y0 = 242.coerceIn(0, frame.height - 1)
        val y1 = 270.coerceIn(y0, frame.height - 1)
        var blue = 0
        var green = 0
        var purple = 0
        var total = 0
        for (y in y0..y1 step 3) {
            for (x in x0..x1 step 3) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                when {
                    b >= 130 && b > r + 45 && g in 40..195 -> blue++
                    g >= 130 && g > r + 40 && g > b + 40 -> green++
                    r in 55..185 && b >= 85 && (r - g) >= 24 && (b - g) >= 32 -> purple++
                }
                total++
            }
        }
        if (total == 0) return MissionGrade.NONE
        val minCount = (total * 0.22f).toInt().coerceAtLeast(12)
        return when {
            blue >= minCount && blue >= green && blue >= purple -> MissionGrade.GRADE_A
            green >= minCount && green >= blue && green >= purple -> MissionGrade.GRADE_B
            purple >= minCount && purple >= blue && purple >= green -> MissionGrade.GRADE_C
            else -> MissionGrade.NONE
        }
    }

    /**
     * Detects the unmistakable vertical stack of Royal Blue (Grade A) -> Bright Green (Grade B) ->
     * Vivid Purple (Grade C) mission scrolls inside the Mission Room Story panel (`x=240..408`).
     * Returns `(centerX, gradeACenterY)` ONLY when all 3 colored scroll bands appear in exact vertical order!
     */
    internal fun detectMissionRoomGradeStack(frame: RgbFrame): Pair<Float, Float>? {
        val x0 = 236.coerceIn(0, frame.width - 1)
        val x1 = 406.coerceIn(x0, frame.width - 1)
        val yStart = 108.coerceIn(0, frame.height - 1)
        val yEnd = 258.coerceIn(yStart, frame.height - 1)

        var blueSumY = 0L
        var blueSumX = 0L
        var blueRows = 0
        var bluePxTotal = 0

        var greenSumY = 0L
        var greenRows = 0

        var purpleSumY = 0L
        var purpleRows = 0

        val minRowPx = 4

        for (y in yStart..yEnd step 2) {
            var bCnt = 0
            var bSumX = 0L
            var gCnt = 0
            var pCnt = 0
            for (x in x0..x1 step 2) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                when {
                    b >= 130 && b > r + 45 && g in 40..195 -> {
                        bCnt++
                        bSumX += x
                    }
                    g >= 130 && g > r + 40 && g > b + 40 -> gCnt++
                    r in 55..185 && b >= 85 && (r - g) >= 24 && (b - g) >= 32 -> pCnt++
                }
            }
            if (bCnt >= minRowPx) {
                blueSumY += y
                blueSumX += bSumX
                bluePxTotal += bCnt
                blueRows++
            }
            if (gCnt >= minRowPx) {
                greenSumY += y
                greenRows++
            }
            if (pCnt >= minRowPx) {
                purpleSumY += y
                purpleRows++
            }
        }

        if (blueRows < 5 || greenRows < 5 || purpleRows < 5 || bluePxTotal == 0) return null
        val blueY = blueSumY.toFloat() / blueRows.toFloat()
        val greenY = greenSumY.toFloat() / greenRows.toFloat()
        val purpleY = purpleSumY.toFloat() / purpleRows.toFloat()
        val dyAB = greenY - blueY
        val dyBC = purpleY - greenY
        if (dyAB !in 32f..58f || dyBC !in 32f..58f) return null
        val centerX = (blueSumX.toFloat() / bluePxTotal.toFloat()).coerceIn(265f, 375f)
        return centerX to blueY.coerceIn(118f, 168f)
    }

    /**
     * Locates the crimson circular Back button (`↩`) at the bottom-left of an open Mission Scroll
     * (`x=224..274, y=196..238`) so Back taps land dead-center in both 5:3 Blackbar and Full Stretch!
     */
    internal fun detectRedScrollBackButton(frame: RgbFrame): Pair<Float, Float>? {
        val x0 = 224.coerceIn(8, frame.width - 10)
        val x1 = 274.coerceIn(x0 + 1, frame.width - 9)
        val y0 = 196.coerceIn(8, frame.height - 10)
        val y1 = 238.coerceIn(y0 + 1, frame.height - 9)
        var bestScore = 0f
        var bestX = -1f
        var bestY = -1f
        val half = 7
        var cy = y0 + half
        while (cy <= y1 - half) {
            var cx = x0 + half
            while (cx <= x1 - half) {
                var redCnt = 0
                var whiteCnt = 0
                var total = 0
                for (dy in -half..half step 2) {
                    for (dx in -half..half step 2) {
                        if (dx * dx + dy * dy > half * half) continue
                        val px = frame.pixel(cx + dx, cy + dy)
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        if (r >= 135 && g <= 80 && b <= 90 && (r - g) >= 65) {
                            redCnt++
                        } else if (r >= 200 && g >= 200 && b >= 200) {
                            whiteCnt++
                        }
                        total++
                    }
                }
                val redFrac = redCnt.toFloat() / total.coerceAtLeast(1).toFloat()
                val whiteFrac = whiteCnt.toFloat() / total.coerceAtLeast(1).toFloat()
                if (redFrac >= 0.28f && whiteFrac in 0.06f..0.48f) {
                    val sc = redFrac + whiteFrac * 0.6f
                    if (sc > bestScore) {
                        bestScore = sc
                        bestX = cx.toFloat()
                        bestY = cy.toFloat()
                    }
                }
                cx += 3
            }
            cy += 3
        }
        return if (bestX > 0f) bestX to bestY else null
    }

    /**
     * Fast visual check used to prevent Watchdog's 3.8s modal closer (`VillagePopupHandler` / `btn_win_close`)
     * from misclicking Grade B or closing Mission Room's own red 'X' during slow Cloud VPS frames!
     */
    internal fun isMissionRoomScreenVisual(frame: RgbFrame, gray: FloatArray): Boolean {
        if (detectMissionRoomGradeStack(frame) != null) return true
        if (detectOpenScrollGrade(frame) != MissionGrade.NONE && detectRedScrollBackButton(frame) != null) return true
        if (find("btn_mission_next_page", gray, 0.54f, Roi(210, 170, 268, 115)).matched) return true
        val gA = find("btn_grade_a_mission", gray, 0.58f, Roi(185, 82, 280, 106))
        if (gA.matched && hasBlueScrollPixels(frame, gA)) return true
        return false
    }

    private fun computeScrollListSignature(frame: RgbFrame): IntArray {
        val out = IntArray(12 * 8)
        var i = 0
        for (gy in 0 until 8) {
            val y = 52 + (gy * 168) / 8
            for (gx in 0 until 12) {
                val x = 178 + (gx * 272) / 12
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                out[i++] = (r * 77 + g * 150 + b * 29) ushr 8
            }
        }
        return out
    }

    /**
     * Checks the exact structural visual layout of Grade A's last page (`7/7`, "The Legendary Weapon"):
     * - Row 1 (`x=235..385, y=74..90`) has the warm brown mission title strip
     * - Row 2 (`x=235..385, y=124..144`) is empty light-grey parchment (no 2nd mission row!)
     * Works identically in both Mobile Blackbar 5:3 and Desktop Full Stretch!
     */
    /**
     * Checks the exact structural visual layout of Grade A's last page (`7/7`, "The Legendary Weapon"):
     * - Row 1 (`x=242..362, y=72..92`) has the warm brown mission title strip
     * - ENTIRE Row 2 + Row 3 zone (`x=242..362, y=112..196`) is empty light-grey parchment with ZERO brown bars!
     * Checking the full 84px lower zone guarantees Page 1/7..6/7 (which have 2 more brown rows, like Lv 44 Rock Village!)
     * can NEVER false-trigger even if Cloud VPS shifts the viewport vertically by ±20px!
     */
    internal fun hasSingleMissionRowOnLastPage(frame: RgbFrame): Boolean {
        var row1Brown = 0
        var row1Total = 0
        for (y in 72..92 step 2) {
            for (x in 242..362 step 3) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r in 78..192 && g in 68..178 && b in 54..162 && r >= b + 3) {
                    row1Brown++
                }
                row1Total++
            }
        }
        var lowerLightGrey = 0
        var lowerBrown = 0
        var lowerTotal = 0
        for (y in 112..196 step 3) {
            for (x in 242..362 step 3) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r >= 165 && g >= 165 && b >= 165 && abs(r - b) <= 28) {
                    lowerLightGrey++
                } else if (r in 78..192 && g in 68..178 && b in 54..162 && r >= b + 6) {
                    lowerBrown++
                }
                lowerTotal++
            }
        }
        val r1Frac = if (row1Total > 0) row1Brown.toFloat() / row1Total.toFloat() else 0f
        val lowerGreyFrac = if (lowerTotal > 0) lowerLightGrey.toFloat() / lowerTotal.toFloat() else 0f
        val lowerBrownFrac = if (lowerTotal > 0) lowerBrown.toFloat() / lowerTotal.toFloat() else 1f
        return r1Frac >= 0.30f && lowerGreyFrac >= 0.68f && lowerBrownFrac <= 0.05f
    }

    private fun checkLevelUpPopup(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        emittedEvents: MutableList<RunnerEvent>,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        hasLowerGreenCheck: Boolean,
    ): RunnerStepResult? {
        // HARD GATE: Ninja Saga's "Level Up!" popup ALWAYS has a huge pure-white banner.
        // Because btn_level_up_ok, btn_mission_success_ok, btn_mission_victory_ok, and btn_mission_confirm_ok
        // are pixel-identical green checkmarks, NEVER treat a non-white screen as Level Up!
        if (!BattleAnalyzer.looksLikeWhiteLevelUpBanner(frame)) {
            return null
        }

        val levelUpOk = if (hasLowerGreenCheck) {
            find("btn_level_up_ok", gray, 0.58f, Roi(100, 110, 378, 176))
        } else {
            MatchResult("btn_level_up_ok", false, 0f, 0, 0, 0, 0)
        }
        val bannerHit = find("level_up_banner", gray, 0.54f, Roi(80, 10, 320, 105)).matched

        var parsedLv: Int? = null
        var parsedNextXp: Long? = null
        var ocrConfirmed = false

        val ocrLines = ocr.recognizeLines(fullScreen, vp, Roi(40, 20, 400, 225))
        val parsed = MissionOcrParser.parseLevelUpScreen(ocrLines)
        if (parsed != null) {
            parsedLv = parsed.first
            parsedNextXp = parsed.second
            ocrConfirmed = true
        }

        val greenCircle = if (!levelUpOk.matched) {
            BattleAnalyzer.detectGreenCheckCircle(frame, xMin = 300, yMin = 135, xMax = 474, yMax = 265)
        } else {
            null
        }

        val confirmedGenuineLevelUp = bannerHit || ocrConfirmed
        if (!confirmedGenuineLevelUp && !levelUpOk.matched && greenCircle == null) {
            return null
        }

        val (tapX, tapY, sc) = when {
            levelUpOk.matched -> Triple(levelUpOk.centerX, levelUpOk.centerY, levelUpOk.score)
            greenCircle != null -> Triple(greenCircle.first, greenCircle.second, 0.96f)
            else -> Triple(434f, 196f, 0.90f)
        }

        // ONLY emit Level Up Discord notification & increment level when genuinely confirmed by banner or OCR!
        if (confirmedGenuineLevelUp && (lastActionId != "level_up_ok" || (now - lastTapAtMs) > 2500L)) {
            val recorded = xpTracker.recordLevelUpPopupDetected(parsedLv, parsedNextXp)
            if (recorded) {
                emittedEvents.add(RunnerEvent.LevelUp(xpTracker.currentLevelOrNull()))
            }
            if (config.stopAtTargetLevel && config.targetLevel > 0 && xpTracker.isLevelConfirmed()) {
                val curLv = xpTracker.currentLevelOrNull()
                if (curLv != null && curLv >= config.targetLevel) {
                    emittedEvents.add(RunnerEvent.TargetReached("Target Level ${config.targetLevel} tercapai (Lv $curLv)!"))
                }
            }
        }
        val lvLabel = parsedLv?.let { "Level Up! Lv $it OK" } ?: "Level Up! OK"
        return fireTap("level_up_ok", lvLabel, tapX, tapY, sc, 360L, RunnerPhase.GENERAL, true)
    }

    /**
     * Strictly separates Mission Success! vs Victory! vs Mission Confirm OK using their distinct upper banners
     * (and OCR cross-check fallback) so Battle 1/2 Victory or Mission Confirm NEVER falsely increment runs or Level Up!
     */
    private fun checkMissionSuccessOrVictoryPopup(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        emittedEvents: MutableList<RunnerEvent>,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
    ): RunnerStepResult? {
        val okRoi = Roi(100, 115, 376, 170)

        // 1. Mission Success! banner (distinct orange "Success!" title at top-center)
        val successBanner = find("mission_success_banner", gray, 0.62f, Roi(70, 10, 340, 125))
        if (successBanner.matched) {
            val okBtn = find("btn_mission_success_ok", gray, 0.58f, okRoi)
            val circle = if (!okBtn.matched) BattleAnalyzer.detectGreenCheckCircle(frame, 120, 130, 474, 272) else null
            val tx = when {
                okBtn.matched -> okBtn.centerX
                circle != null -> circle.first
                else -> 240f
            }
            val ty = when {
                okBtn.matched -> okBtn.centerY
                circle != null -> circle.second
                else -> 221f
            }
            onMissionCompleted(now, config, emittedEvents)
            return fireTap("mission_success_ok", "Misi Selesai (#$runsCompleted)!", tx, ty, successBanner.score, 450L, RunnerPhase.GENERAL, true)
        }

        // 2. Battle Victory! banner (distinct yellow "Victory!" ribbon at top-center)
        val victoryBanner = find("mission_victory_banner", gray, 0.62f, Roi(70, 10, 340, 130))
        if (victoryBanner.matched) {
            val okBtn = find("btn_mission_victory_ok", gray, 0.58f, okRoi)
            val circle = if (!okBtn.matched) BattleAnalyzer.detectGreenCheckCircle(frame, 120, 130, 474, 272) else null
            val tx = when {
                okBtn.matched -> okBtn.centerX
                circle != null -> circle.first
                else -> 240f
            }
            val ty = when {
                okBtn.matched -> okBtn.centerY
                circle != null -> circle.second
                else -> 215f
            }
            val isBossSingleBattle = config.missionMode in setOf(
                MissionMode.HUNTING_HOUSE,
                MissionMode.EUDEMON_GARDEN,
                MissionMode.EVENT_BOSS,
            )
            if (isBossSingleBattle) {
                onMissionCompleted(now, config, emittedEvents)
            } else {
                clearBattleState()
            }
            return fireTap(
                "victory_ok",
                if (isBossSingleBattle) "Boss Selesai (#$runsCompleted)!" else "Menang Battle! OK",
                tx,
                ty,
                victoryBanner.score,
                300L,
                RunnerPhase.GENERAL,
                true,
            )
        }

        // 3. Fallback when compressed VPS screen blurs the upper banner text:
        // If a genuine green circular checkmark is clearly present AND we're coming from battle, verify header via OCR!
        val checkBtn = find("btn_mission_victory_ok", gray, 0.68f, okRoi)
        if (!checkBtn.matched || !isGreenCheckButton(frame, checkBtn)) {
            return null
        }

        val headerLines = ocr.recognizeLines(fullScreen, vp, Roi(60, 10, 360, 125))
        val joined = headerLines.joinToString(" ") { MissionOcrParser.normalize(it.text) }
        return when {
            joined.contains("success") || joined.contains("mission complete") -> {
                onMissionCompleted(now, config, emittedEvents)
                fireTap("mission_success_ok", "Misi Selesai (#$runsCompleted)!", checkBtn.centerX, checkBtn.centerY, checkBtn.score, 450L, RunnerPhase.GENERAL, true)
            }
            joined.contains("victory") -> {
                val isBossSingleBattle = config.missionMode in setOf(
                    MissionMode.HUNTING_HOUSE,
                    MissionMode.EUDEMON_GARDEN,
                    MissionMode.EVENT_BOSS,
                )
                if (isBossSingleBattle) onMissionCompleted(now, config, emittedEvents) else clearBattleState()
                fireTap(
                    "victory_ok",
                    if (isBossSingleBattle) "Boss Selesai (#$runsCompleted)!" else "Menang Battle! OK",
                    checkBtn.centerX,
                    checkBtn.centerY,
                    checkBtn.score,
                    300L,
                    RunnerPhase.GENERAL,
                    true,
                )
            }
            joined.contains("grade") || joined.contains("mission") || joined.contains("requirement") -> {
                // This is a Mission Confirm dialog -> let checkMissionRoomNavigation handle it cleanly!
                null
            }
            inBattle || battleNumber > 0 -> {
                // Unknown post-battle result popup: click OK cleanly so we NEVER get stuck, without fake runs or Level Up!
                clearBattleState()
                fireTap("battle_result_ok", "Lanjut Hasil Battle (OK)", checkBtn.centerX, checkBtn.centerY, checkBtn.score, 350L, RunnerPhase.GENERAL, true)
            }
            else -> null
        }
    }

    private fun handleSpecialModeNavigation(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?, Boolean) -> RunnerStepResult,
        recovery: RecoveryActions?,
        emittedEvents: MutableList<RunnerEvent>,
    ): RunnerStepResult? {
        // 1. Inside Eudemon Garden modal -> pick monster / flip page / tap Battle
        if (config.missionMode == MissionMode.EUDEMON_GARDEN) {
            val header = find("eudemon_garden_header", gray, 0.62f, Roi(0, 0, 260, 90))
            if (header.matched) {
                val monster = config.eudemonMonster
                val mRow = find(monster.templateKey, gray, 0.58f, Roi(8, 30, 220, 225))
                if (mRow.matched) {
                    val battleBtn = find("btn_eudemon_battle", gray, 0.60f, Roi(250, 175, 225, 110))
                    if (battleBtn.matched && lastActionId == "eudemon_select_${monster.id}") {
                        eudemonPageFlips = 0
                        runStartedAtMs = now
                        return fireTap("eudemon_battle", "Eudemon: Battle ${monster.label}!", battleBtn.centerX, battleBtn.centerY, battleBtn.score, 600L, RunnerPhase.GENERAL, true)
                    }
                    return fireTap("eudemon_select_${monster.id}", "Eudemon: Pilih ${monster.label}", mRow.centerX, mRow.centerY, mRow.score, 450L, RunnerPhase.GENERAL, true)
                }
                val nextPg = find("btn_eudemon_page_next", gray, 0.60f, Roi(60, 180, 180, 105))
                if (nextPg.matched && eudemonPageFlips < 5) {
                    eudemonPageFlips++
                    return fireTap("eudemon_next_page", "Eudemon: Hal. Berikutnya", nextPg.centerX, nextPg.centerY, nextPg.score, 550L, RunnerPhase.GENERAL, true)
                }
                val battleFallback = find("btn_eudemon_battle", gray, 0.60f, Roi(250, 175, 225, 110))
                if (battleFallback.matched) {
                    eudemonPageFlips = 0
                    runStartedAtMs = now
                    return fireTap("eudemon_battle", "Eudemon: Battle!", battleFallback.centerX, battleFallback.centerY, battleFallback.score, 600L, RunnerPhase.GENERAL, true)
                }
            }
            val eudBtn = find("btn_eudemon_garden", gray, 0.60f, Roi(10, 40, 460, 230))
            if (eudBtn.matched) {
                return fireTap("open_eudemon_garden", "Buka Eudemon Garden", eudBtn.centerX, eudBtn.centerY, eudBtn.score, 550L, RunnerPhase.GENERAL, true)
            }
        }

        // 2. Hunting House / Event Boss battle button inside open boss modal
        val greenBattle = find("btn_battle_green", gray, 0.62f, Roi(40, 80, 420, 200))
        if (greenBattle.matched) {
            runStartedAtMs = now
            return fireTap("boss_battle_green", "Mulai Battle Boss!", greenBattle.centerX, greenBattle.centerY, greenBattle.score, 600L, RunnerPhase.GENERAL, true)
        }
        val orangeBattle = find("btn_battle_orange", gray, 0.62f, Roi(40, 80, 420, 200))
        if (orangeBattle.matched) {
            runStartedAtMs = now
            return fireTap("boss_battle_orange", "Mulai Battle!", orangeBattle.centerX, orangeBattle.centerY, orangeBattle.score, 600L, RunnerPhase.GENERAL, true)
        }

        // 3. Village entry -> sample XP + optional recruit + tap Hunting House or Event icon
        val onVillage = find("btn_mission_room", gray, 0.64f, Roi(28, 82, 135, 68)).matched
        if (onVillage) {
            clearBattleState()
            maybeSampleHudXp(fullScreen, vp, now, emittedEvents, config)
            val recruitHit = handleVillageRecruit(fullScreen, vp, frame, gray, config, now, fireTap, recovery, onVillage = true)
            if (recruitHit != null) return recruitHit

            if (config.missionMode == MissionMode.EVENT_BOSS) {
                val evBtn = find("btn_event_turkey", gray, 0.60f, Roi(0, 30, 150, 240))
                if (evBtn.matched) {
                    return fireTap("open_event_boss", "Buka Event Boss", evBtn.centerX, evBtn.centerY, evBtn.score, 550L, RunnerPhase.GENERAL, true)
                }
            }
            val hhBtn = find("btn_hunting_house", gray, 0.58f, Roi(80, 115, 200, 100))
            if (hhBtn.matched) {
                return fireTap("open_hunting_house", "Buka Hunting House", hhBtn.centerX, hhBtn.centerY, hhBtn.score, 550L, RunnerPhase.GENERAL, true)
            }
        }
        return null
    }

    private fun onMissionCompleted(
        nowMs: Long,
        config: BotConfig,
        emittedEvents: MutableList<RunnerEvent>,
    ) {
        if ((lastActionId == "mission_success_ok" || lastActionId == "victory_ok") && (nowMs - lastTapAtMs) < 3000L) {
            return
        }
        runsCompleted++
        runsOnCurrentFleetChar++
        var recordedDur: Double? = null
        if (runStartedAtMs > 0L) {
            val durSec = (nowMs - runStartedAtMs) / 1000.0
            if (durSec in 10.0..1800.0) {
                recordedDur = durSec
                runDurationsSec.addLast(durSec)
                while (runDurationsSec.size > 20) runDurationsSec.removeFirst()
                brain.recordRun(
                    missionLabel = config.missionMode.label,
                    presetLabel = config.combatPreset.label,
                    durationSeconds = durSec,
                    rewardXp = config.missionMode.rewardXp,
                    rewardGold = config.missionMode.rewardGold,
                )
            }
        }
        xpTracker.recordMissionRewardFallback(config.missionMode.rewardXp, nowMs)
        emittedEvents.add(RunnerEvent.MissionCompleted(runsCompleted, recordedDur))

        if (config.targetRuns > 0 && runsCompleted >= config.targetRuns) {
            emittedEvents.add(RunnerEvent.TargetReached("Target $runsCompleted misi selesai!"))
        }

        // Fleet Mode: auto-advance to next Character Slot after completing quota on current slot!
        if (config.fleetModeEnabled && config.fleetSlots.size >= 2 && runsOnCurrentFleetChar >= config.fleetRunsPerChar) {
            val slots = config.fleetSlots
            val curIdx = slots.indexOf(config.characterSlot).let { if (it < 0) 0 else it }
            val nextSlot = slots[(curIdx + 1) % slots.size]
            runsOnCurrentFleetChar = 0
            emittedEvents.add(
                RunnerEvent.SwitchCharacterRequested(
                    nextSlot = nextSlot,
                    reason = "Fleet Mode: ${config.fleetRunsPerChar} run selesai di Slot ${config.characterSlot} → pindah ke Slot $nextSlot",
                ),
            )
        }

        runStartedAtMs = 0L
        pageFlipCount = 0
        battleNumber = 0
        clearBattleState()
        resetRecruitRoundState()
        lastStoryContinueMs = 0L
        storyNudgeCount = 0
        missionCompletedCooldownUntilMs = nowMs + 2200L
    }

    private fun detectExplorationTarget(
        gray: FloatArray,
        mode: MissionMode,
    ): Triple<String, MatchResult, String>? {
        val candidates: List<Triple<String, Float, String>> = when (mode) {
            MissionMode.THE_LEGENDARY_WEAPON -> listOf(
                Triple("npc_toxic_loc1", 0.68f, "Jalan ke Toxic Chunin"),
                Triple("npc_toxic_cave_brown", 0.68f, "Jalan ke Cave Ninja"),
                Triple("npc_toxic_jounin", 0.68f, "Jalan ke Boss Jounin"),
                Triple("arrow_toxic_go", 0.70f, "Masuk Gua (Go!)"),
                Triple("arrow_go_right", 0.70f, "Jalan ke Kanan"),
            )
            MissionMode.SAVE_THE_TEMPLE -> listOf(
                Triple("npc_temple_scout", 0.68f, "Jalan ke Temple Scout"),
                Triple("npc_temple_black", 0.68f, "Jalan ke Temple Ninja"),
                Triple("npc_temple_white", 0.68f, "Jalan ke Temple Boss"),
                Triple("arrow_go_right", 0.70f, "Jalan ke Kanan"),
            )
            MissionMode.FIERCE_CATS -> listOf(
                Triple("npc_cat_blue", 0.68f, "Jalan ke Evil Cat"),
                Triple("npc_cat_orange", 0.68f, "Jalan ke Fierce Cat"),
                Triple("arrow_go_right", 0.70f, "Jalan ke Kanan"),
            )
            MissionMode.ASSASSINS_PLOT -> listOf(
                Triple("npc_assassin_leader_purple", 0.68f, "Jalan ke Assassin Leader"),
                Triple("npc_battle_dog", 0.68f, "Jalan ke Battle Dog"),
                Triple("arrow_go_right", 0.70f, "Jalan ke Kanan"),
            )
            MissionMode.ROCK_VILLAGE -> listOf(
                Triple("npc_rock_brown", 0.68f, "Jalan ke Rock Ninja"),
                Triple("npc_rock_red", 0.68f, "Jalan ke Rock Boss"),
                Triple("arrow_go_right", 0.70f, "Jalan ke Kanan"),
            )
            MissionMode.CUSTOM_MISSION -> listOf(
                Triple("arrow_toxic_go", 0.70f, "Masuk Pintu (Go!)"),
                Triple("arrow_go_right", 0.70f, "Jalan ke Kanan"),
            )
            else -> listOf(Triple("arrow_go_right", 0.70f, "Jalan ke Kanan"))
        }
        val playArea = Roi(30, 30, 445, 230)
        for ((key, thresh, label) in candidates) {
            val m = find(key, gray, thresh, playArea)
            if (m.matched) return Triple(key, m, label)
        }
        return null
    }

    private fun find(
        key: String,
        gray: FloatArray,
        threshold: Float,
        roi: Roi? = null,
    ): MatchResult {
        val list = templates.get(key)
        if (list.isEmpty()) return MatchResult(key, false, 0f, 0, 0, 0, 0)
        return matcher.matchMultiScale(
            grayFrame = gray,
            frameW = StageViewport.CANONICAL_W,
            frameH = StageViewport.CANONICAL_H,
            templates = list,
            threshold = threshold,
            roi = roi,
            integral = activeIntegral,
        )
    }
}

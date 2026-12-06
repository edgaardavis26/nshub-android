package com.nshub.mobile.engine

import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.MissionGrade
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.vision.AssetTemplateStore
import com.nshub.mobile.vision.BattleAnalyzer
import com.nshub.mobile.vision.MatchResult
import com.nshub.mobile.vision.MissionOcrParser
import com.nshub.mobile.vision.NoOpScreenTextOcr
import com.nshub.mobile.vision.RgbFrame
import com.nshub.mobile.vision.Roi
import com.nshub.mobile.vision.ScreenTextOcr
import com.nshub.mobile.vision.StageViewport
import com.nshub.mobile.vision.TemplateMatcher
import kotlin.math.abs

fun interface TapDispatcher {
    fun tap(screenX: Float, screenY: Float): Boolean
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
    val lastAction: String = "Siap",
    val viewportSummary: String = "--",
)

private enum class RunnerPhase {
    GENERAL,
    MISSION_ROOM,
    IN_BATTLE,
}

/**
 * PC-class responsive standalone Ninja Saga mission & battle engine for Android (480x288):
 * - Instant <5ms battle-turn fast path (checks btn_attack first during active combat)
 * - Strict Village guard: checks btn_mission_room BEFORE tooltip/dialog/NPC clicks so it NEVER taps Academy
 * - Offline ML Kit OCR for ALL missions (built-in + custom titles) and "This is the last page." recovery
 * - Auto-dismiss blocking white jutsu tooltips ONLY inside active battle
 */
class MissionRunner(
    private val templates: AssetTemplateStore,
    private val matcher: TemplateMatcher = TemplateMatcher(),
    private val ocr: ScreenTextOcr = NoOpScreenTextOcr,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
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

    private var inBattle: Boolean = false
    private var lastBattleSightMs: Long = 0L
    private var lastAttackButtonSeenMs: Long = 0L
    private var battleNumber: Int = 0
    private var turnNumber: Int = 0
    private var lastBattleDecisionId: String = ""
    private var sameBattleDecisionAttempts: Int = 0
    private val blockedTurnSlots = mutableSetOf<String>()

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
        inBattle = false
        lastBattleSightMs = 0L
        lastAttackButtonSeenMs = 0L
        battleNumber = 0
        turnNumber = 0
        lastBattleDecisionId = ""
        sameBattleDecisionAttempts = 0
        blockedTurnSlots.clear()
        runStartedAtMs = 0L
        runsCompleted = 0
        runDurationsSec.clear()
        lastHpPct = null
        lastCpPct = null
        lastStatus = "Siap"
        cachedViewport = null
        cachedAspectMode = null
        viewportRefreshCounter = 0
    }

    fun metrics(config: BotConfig): RunnerMetrics {
        val lastDur = runDurationsSec.lastOrNull()
        val avgDur = if (runDurationsSec.isNotEmpty()) runDurationsSec.average() else null
        val xph = if (avgDur != null && avgDur > 5.0 && config.missionMode.rewardXp > 0) {
            ((config.missionMode.rewardXp.toDouble() / avgDur) * 3600.0).toInt()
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
            lastAction = lastStatus,
            viewportSummary = lastViewportSummary,
        )
    }

    fun step(
        fullScreen: RgbFrame,
        config: BotConfig,
        tapper: TapDispatcher,
    ): RunnerStepResult {
        val now = clockMs()
        val vp = resolveViewport(fullScreen, config.aspectMode)
        lastViewportSummary = "${fullScreen.width}x${fullScreen.height} → ${vp.width}x${vp.height}@x${vp.left}"

        if (vp.isPortrait) {
            lastStatus = "Layar Portrait (${fullScreen.width}x${fullScreen.height}) · Buka Ninja Saga!"
            return RunnerStepResult("wait_landscape", lastStatus, tapped = false)
        }

        val (frame, gray) = vp.extractCanonicalWithGray(fullScreen)

        if (inBattle && lastBattleSightMs > 0L && (now - lastBattleSightMs) > 14_000L) {
            clearBattleState()
            if (phase == RunnerPhase.IN_BATTLE) phase = RunnerPhase.GENERAL
        }
        if (phase == RunnerPhase.MISSION_ROOM && (now - phaseUpdatedAtMs) > 9000L) {
            phase = RunnerPhase.GENERAL
        }

        fun fireTap(
            actionId: String,
            status: String,
            cx: Float,
            cy: Float,
            score: Float,
            minGapMs: Long,
            nextPhase: RunnerPhase? = null,
        ): RunnerStepResult {
            lastStatus = status
            idleTicksInPhase = 0
            if (nextPhase != null) {
                phase = nextPhase
                phaseUpdatedAtMs = now
            }
            if (actionId == lastActionId && (now - lastTapAtMs) < minGapMs) {
                return RunnerStepResult(actionId, status, tapped = false, score = score)
            }
            val (sx, sy) = vp.canonicalToScreen(cx, cy)
            val ok = tapper.tap(sx, sy)
            lastTapAtMs = now
            lastActionId = actionId
            return RunnerStepResult(
                action = actionId,
                statusText = status,
                tapped = ok,
                tapCanonicalX = cx,
                tapCanonicalY = cy,
                tapScreenX = sx,
                tapScreenY = sy,
                score = score,
            )
        }

        // === INSTANT VILLAGE RE-ENTRY POST-MISSION (<2ms! No waiting for battle/victory scans when back in Village!) ===
        if (now < missionCompletedCooldownUntilMs && config.missionMode != MissionMode.AUTO_BATTLE_ONLY) {
            val quickMr = find("btn_mission_room", gray, 0.56f, Roi(20, 70, 165, 90))
            if (quickMr.matched) {
                clearBattleState()
                missionCompletedCooldownUntilMs = 0L
                lastStoryContinueMs = 0L
                storyNudgeCount = 0
                lastToxicGoSeenMs = 0L
                pageFlipCount = 0
                lastPageSawCount = 0
                return fireTap(
                    "open_mission_room",
                    "Buka Mission Room",
                    quickMr.centerX,
                    quickMr.centerY,
                    quickMr.score,
                    400L,
                    nextPhase = RunnerPhase.MISSION_ROOM,
                )
            }
        }

        // === ULTRA-FAST PATH A: MISSION ROOM PHASE ===
        val doFullSweep = (phase == RunnerPhase.GENERAL) || (idleTicksInPhase >= 4)
        if (phase == RunnerPhase.MISSION_ROOM && !doFullSweep && config.missionMode != MissionMode.AUTO_BATTLE_ONLY) {
            val navHit = checkMissionRoomNavigation(fullScreen, vp, frame, gray, config, now, ::fireTap)
            if (navHit != null) return navHit
            idleTicksInPhase++
            return RunnerStepResult("idle_mr", lastStatus, tapped = false)
        }

        // === ULTRA-FAST PATH B: CHECK BATTLE TURN FIRST (<2ms!) ===
        val attackMatch = find("btn_attack", gray, 0.62f, Roi(155, 135, 160, 110))
        if (attackMatch.matched) {
            if (lastAttackButtonSeenMs > 0L && (now - lastAttackButtonSeenMs) >= 850L) {
                blockedTurnSlots.clear()
                lastBattleDecisionId = ""
                sameBattleDecisionAttempts = 0
            }
            lastAttackButtonSeenMs = now

            if (!inBattle) {
                inBattle = true
                battleNumber++
                turnNumber = 0
                blockedTurnSlots.clear()
                lastBattleDecisionId = ""
                sameBattleDecisionAttempts = 0
                if (runStartedAtMs == 0L) runStartedAtMs = now
            }
            lastBattleSightMs = now
            lastStoryContinueMs = 0L
            storyNudgeCount = 0
            lastToxicGoSeenMs = 0L

            val restriction = find("banner_restriction", gray, 0.66f, Roi(110, 40, 260, 90)).matched
            val snapshot = BattleAnalyzer.analyze(frame, attackMatch)
            snapshot.hpRatio?.let { lastHpPct = (it * 100f).toInt() }
            snapshot.cpRatio?.let { lastCpPct = (it * 100f).toInt() }

            val decision = BattleAnalyzer.chooseAction(
                snapshot = snapshot,
                config = config,
                battleNumber = battleNumber.coerceAtLeast(1),
                restrictionActive = restriction,
                blockedSlots = blockedTurnSlots,
            )
            val res = fireTap(
                actionId = "battle_${decision.actionId}",
                status = "C$battleNumber · ${decision.label}",
                cx = decision.tapX,
                cy = decision.tapY,
                score = attackMatch.score,
                minGapMs = 320L,
                nextPhase = RunnerPhase.IN_BATTLE,
            )
            if (res.tapped) {
                turnNumber++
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

        // === PRIORITY POPUPS: LEVEL UP / MISSION SUCCESS / VICTORY ===
        val levelUpOk = find("btn_level_up_ok", gray, 0.65f, Roi(100, 120, 360, 162))
        if (levelUpOk.matched) {
            return fireTap("level_up_ok", "Level Up! OK", levelUpOk.centerX, levelUpOk.centerY, levelUpOk.score, 450L)
        }

        val missionSuccessOk = find("btn_mission_success_ok", gray, 0.65f, Roi(100, 120, 360, 162))
        if (missionSuccessOk.matched) {
            onMissionCompleted(now)
            return fireTap(
                "mission_success_ok",
                "Misi Selesai (#$runsCompleted)!",
                missionSuccessOk.centerX,
                missionSuccessOk.centerY,
                missionSuccessOk.score,
                700L,
                nextPhase = RunnerPhase.GENERAL,
            )
        }

        val victoryOk = find("btn_mission_victory_ok", gray, 0.65f, Roi(100, 120, 360, 162))
        if (victoryOk.matched) {
            clearBattleState()
            return fireTap(
                "victory_ok",
                "Menang Battle! OK",
                victoryOk.centerX,
                victoryOk.centerY,
                victoryOk.score,
                500L,
                nextPhase = RunnerPhase.GENERAL,
            )
        }

        // === VILLAGE GUARD: Check Mission Room BEFORE tooltip / dialog / NPC clicks (snow/fade tolerant 0.56f!) ===
        if (config.missionMode != MissionMode.AUTO_BATTLE_ONLY) {
            val missionRoomFast = find("btn_mission_room", gray, 0.56f, Roi(20, 70, 165, 90))
            if (missionRoomFast.matched) {
                clearBattleState()
                missionCompletedCooldownUntilMs = 0L
                lastStoryContinueMs = 0L
                storyNudgeCount = 0
                lastToxicGoSeenMs = 0L
                pageFlipCount = 0
                lastPageSawCount = 0
                return fireTap(
                    "open_mission_room",
                    "Buka Mission Room",
                    missionRoomFast.centerX,
                    missionRoomFast.centerY,
                    missionRoomFast.score,
                    400L,
                    nextPhase = RunnerPhase.MISSION_ROOM,
                )
            }
        }

        // === WHITE JUTSU TOOLTIP RECOVERY (Strictly guarded: NEVER fires right after Mission Success or on Village!) ===
        if (now >= missionCompletedCooldownUntilMs && BattleAnalyzer.hasBlockingWhiteTooltip(frame)) {
            if (lastBattleDecisionId.startsWith("cast_")) {
                blacklistDecision(lastBattleDecisionId)
            }
            // Tap far upper-right empty rock/sky (430, 58) — safely away from Village buildings even during transitions!
            return fireTap(
                actionId = "dismiss_tooltip",
                status = "Tutup Deskripsi Jutsu",
                cx = 430f,
                cy = 58f,
                score = 1.0f,
                minGapMs = 240L,
                nextPhase = RunnerPhase.IN_BATTLE,
            )
        }

        if (phase == RunnerPhase.IN_BATTLE && !doFullSweep) {
            idleTicksInPhase++
            lastStatus = "Menunggu giliran (C$battleNumber)..."
            return RunnerStepResult("wait_turn", lastStatus, tapped = false)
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
                220L,
                nextPhase = RunnerPhase.GENERAL,
            )
        }

        if (now >= missionCompletedCooldownUntilMs &&
            lastStoryContinueMs > 0L &&
            (now - lastStoryContinueMs) in 260L..4200L &&
            storyNudgeCount < 6
        ) {
            if ((now - lastStoryNudgeMs) >= 260L) {
                lastStoryNudgeMs = now
                storyNudgeCount++
                return fireTap("story_dialog_advance", "Lanjut Dialog ($storyNudgeCount)", 240f, 235f, 1.0f, 240L)
            }
        }

        if (config.missionMode == MissionMode.AUTO_BATTLE_ONLY) {
            lastStatus = if (inBattle) "Menunggu giliran (C$battleNumber)..." else "Standby Battle (${fullScreen.width}x${fullScreen.height})"
            return RunnerStepResult("wait_battle", lastStatus, tapped = false)
        }

        // 4. Mission Room navigation (with offline ML Kit OCR for ALL missions!)
        val navHit = checkMissionRoomNavigation(fullScreen, vp, frame, gray, config, now, ::fireTap)
        if (navHit != null) return navHit

        // 5. Exploration / Walk to Mission NPCs & Arrows (blocked for 2.2s right after Mission Success so Village fades safely!)
        if (now >= missionCompletedCooldownUntilMs) {
            val walkStep = detectExplorationTarget(gray, config.missionMode)
            if (walkStep != null) {
                val (name, match, statusLabel) = walkStep
                clearBattleState()
                if (runStartedAtMs == 0L) runStartedAtMs = now
                val (tapX, tapY) = if (config.missionMode == MissionMode.THE_LEGENDARY_WEAPON &&
                    (name == "arrow_toxic_go" || name == "arrow_go_right")
                ) {
                    // Exact verified PC cave-doorway floor offset (below-left of blinking 'Go!' arrow, NOT onto right pillar!)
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
                    minGapMs = 75L,
                    nextPhase = RunnerPhase.GENERAL,
                )
            }
            // Blinking Go! arrow memory (4.5s): keep walking into the dark cave doorway even during blink-off frames!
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
                    minGapMs = 95L,
                    nextPhase = RunnerPhase.GENERAL,
                )
            }
        }

        // 6. Auto-Select Character 2-Step (works even before Slot 1 is clicked & handles Android Roboto "Play"!)
        val playChar = find("btn_play_character", gray, 0.60f, Roi(290, 185, 185, 100))
        if (playChar.matched) {
            return fireTap("play_character", "Masuk Karakter", playChar.centerX, playChar.centerY, playChar.score, 550L)
        }
        if ((now - lastCharOcrAtMs) >= 600L) {
            lastCharOcrAtMs = now
            val headerLines = ocr.recognizeLines(fullScreen, vp, Roi(60, 10, 210, 58))
            if (MissionOcrParser.isSelectCharacterScreen(headerLines)) {
                return if (hasGreenPlayButton(frame)) {
                    fireTap("play_character", "Masuk Karakter (Play)", 375f, 236f, 0.98f, 550L)
                } else {
                    fireTap("select_character_slot1", "Pilih Slot Karakter 1", 225f, 100f, 0.98f, 550L)
                }
            }
        }

        // 7. Mission Success banner fallback (high threshold 0.72f so it NEVER false-fires on Village!)
        val missionSuccessBanner = find("mission_success_banner", gray, 0.72f, Roi(70, 20, 340, 110))
        if (missionSuccessBanner.matched) {
            onMissionCompleted(now)
            return fireTap("mission_success_ok", "Misi Selesai (#$runsCompleted)!", 240f, 221f, missionSuccessBanner.score, 700L)
        }

        idleTicksInPhase++
        return RunnerStepResult("idle", lastStatus, tapped = false)
    }

    private fun checkMissionRoomNavigation(
        fullScreen: RgbFrame,
        vp: StageViewport,
        frame: RgbFrame,
        gray: FloatArray,
        config: BotConfig,
        now: Long,
        fireTap: (String, String, Float, Float, Float, Long, RunnerPhase?) -> RunnerStepResult,
    ): RunnerStepResult? {
        // 1. Confirm OK modal (accept & start mission)
        val confirmOk = find("btn_mission_confirm_ok", gray, 0.58f, Roi(110, 120, 368, 165))
        if (confirmOk.matched && isGreenCheckButton(frame, confirmOk)) {
            runStartedAtMs = now
            pageFlipCount = 0
            battleNumber = 0
            turnNumber = 0
            clearBattleState()
            return fireTap(
                "mission_confirm_ok",
                "Mulai Misi!",
                confirmOk.centerX,
                confirmOk.centerY,
                confirmOk.score,
                400L,
                RunnerPhase.GENERAL,
            )
        }

        // 2. Open Mission Scroll (Next Page arrow visible)
        val nextPage = find("btn_mission_next_page", gray, 0.58f, Roi(210, 170, 268, 115))
        val targetTitle = config.effectiveTitleQuery()

        if (nextPage.matched) {
            val ocrLines = ocr.recognizeLines(fullScreen, vp, Roi(160, 0, 315, 240))
            val pageRatio = MissionOcrParser.parsePageRatio(ocrLines)
            if (pageRatio != null) {
                lastSeenPageCur = pageRatio.first
                lastSeenPageTotal = pageRatio.second
            }

            if (targetTitle.isNotBlank() && ocrLines.isNotEmpty()) {
                val hitLine = MissionOcrParser.findMatchingMissionLine(ocrLines, targetTitle)
                if (hitLine != null) {
                    pageFlipCount = 0
                    lastPageSawCount = 0
                    return fireTap(
                        "select_mission_row",
                        "Pilih: ${hitLine.text.take(24)}",
                        hitLine.centerX.coerceIn(220f, 430f),
                        hitLine.centerY.coerceIn(60f, 200f),
                        0.99f,
                        360L,
                        RunnerPhase.MISSION_ROOM,
                    )
                }
            }

            // Skip slow template row scan on early pages when OCR already confirms we haven't reached target page yet
            val rowKey = config.missionMode.rowTemplate
            val earlySkip = (config.missionMode == MissionMode.THE_LEGENDARY_WEAPON &&
                pageRatio != null && pageRatio.first <= pageRatio.second - 2)
            if (rowKey != null && !earlySkip) {
                val rowMatch = matchMissionRow(rowKey, gray)
                if (rowMatch.matched) {
                    pageFlipCount = 0
                    lastPageSawCount = 0
                    return fireTap(
                        "select_mission_row",
                        "Pilih Misi Target",
                        rowMatch.centerX,
                        rowMatch.centerY,
                        rowMatch.score,
                        360L,
                        RunnerPhase.MISSION_ROOM,
                    )
                }
            }

            // NEVER click Next Page once OCR confirms we are already on the last page (e.g. 7/7 or "last page")!
            if (MissionOcrParser.isLastPage(ocrLines)) {
                lastPageSawCount++
                // Give 1 extra render tick in case Page 7's mission title was still fading in
                if (lastPageSawCount < 2) {
                    lastStatus = "Baca halaman akhir (${lastSeenPageCur}/${lastSeenPageTotal})..."
                    return RunnerStepResult("wait_last_page_render", lastStatus, tapped = false)
                }
                pageFlipCount = 0
                lastPageSawCount = 0
                return fireTap(
                    "scroll_back_last_page",
                    "Halaman Akhir · Kembali",
                    247f,
                    215f,
                    1.0f,
                    500L,
                    RunnerPhase.MISSION_ROOM,
                )
            }
            lastPageSawCount = 0

            if (pageFlipCount >= 9) {
                pageFlipCount = 0
                return fireTap(
                    "scroll_back_last_page",
                    "Reset Halaman Misi",
                    247f,
                    215f,
                    1.0f,
                    500L,
                    RunnerPhase.MISSION_ROOM,
                )
            }

            // Wait slightly longer (440ms) right after clicking from page (N-1) -> N so Page N renders
            // cleanly and never triggers an extra click onto "This is the last page."!
            val approachingLast = (lastSeenPageTotal >= 2 && lastSeenPageCur >= lastSeenPageTotal - 1) ||
                (config.missionMode == MissionMode.THE_LEGENDARY_WEAPON && pageFlipCount >= 5)
            val flipGapMs = if (approachingLast) 440L else 260L
            if (lastPageFlipAtMs > 0L && (now - lastPageFlipAtMs) < flipGapMs) {
                lastStatus = "Memuat hal. ${if (lastSeenPageCur > 0) lastSeenPageCur + 1 else pageFlipCount + 1}..."
                return RunnerStepResult("wait_page_flip", lastStatus, tapped = false)
            }

            val r = fireTap(
                "mission_next_page",
                "Hal. Berikutnya (${if (lastSeenPageCur > 0) "$lastSeenPageCur/$lastSeenPageTotal" else "${pageFlipCount + 1}"})",
                nextPage.centerX,
                nextPage.centerY,
                nextPage.score,
                flipGapMs,
                RunnerPhase.MISSION_ROOM,
            )
            if (r.tapped) {
                pageFlipCount++
                lastPageFlipAtMs = now
            }
            return r
        }

        // 3. Grade S/A/B/C Scroll selection in Mission Room
        val gradeA = find("btn_grade_a_mission", gray, 0.64f, Roi(195, 90, 260, 90))
        if (gradeA.matched) {
            pageFlipCount = 0
            return when (config.effectiveGrade()) {
                MissionGrade.GRADE_S -> fireTap("open_grade_s", "Buka Grade S", gradeA.centerX, gradeA.centerY - 47.5f, gradeA.score, 400L, RunnerPhase.MISSION_ROOM)
                MissionGrade.GRADE_A -> fireTap("open_grade_a", "Buka Grade A", gradeA.centerX, gradeA.centerY, gradeA.score, 400L, RunnerPhase.MISSION_ROOM)
                MissionGrade.GRADE_B -> fireTap("open_grade_b", "Buka Grade B", gradeA.centerX, gradeA.centerY + 47.5f, gradeA.score, 400L, RunnerPhase.MISSION_ROOM)
                MissionGrade.GRADE_C -> fireTap("open_grade_c", "Buka Grade C", gradeA.centerX, gradeA.centerY + 94f, gradeA.score, 400L, RunnerPhase.MISSION_ROOM)
                MissionGrade.NONE -> null
            }
        }

        // 4. Village -> Mission Room button
        val missionRoom = find("btn_mission_room", gray, 0.64f, Roi(20, 70, 165, 90))
        if (missionRoom.matched) {
            pageFlipCount = 0
            return fireTap(
                "open_mission_room",
                "Buka Mission Room",
                missionRoom.centerX,
                missionRoom.centerY,
                missionRoom.score,
                450L,
                RunnerPhase.MISSION_ROOM,
            )
        }

        lastStatus = "Scan · NP:${(nextPage.score * 100).toInt()} OK:${(confirmOk.score * 100).toInt()} GA:${(gradeA.score * 100).toInt()}"
        return null
    }

    private fun blacklistDecision(decisionId: String) {
        when {
            decisionId.startsWith("cast_") -> blockedTurnSlots.add(decisionId.removePrefix("cast_"))
            decisionId == "charge" -> blockedTurnSlots.add("CHARGE")
        }
    }

    private fun matchMissionRow(rowKey: String, gray: FloatArray): MatchResult {
        val roi = Roi(170, 30, 305, 235)
        val full = find(rowKey, gray, 0.56f, roi)
        if (full.matched) return full

        val halves = templates.getTitleHalves(rowKey) ?: return full
        val leftHit = matcher.matchMultiScale(
            gray,
            StageViewport.CANONICAL_W,
            StageViewport.CANONICAL_H,
            halves.first,
            0.58f,
            roi,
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
            0.58f,
            rightRoi,
        )
        if (rightHit.matched && abs(leftHit.y - rightHit.y) <= 6 && rightHit.x > leftHit.x) {
            val combinedW = (rightHit.x + rightHit.width) - leftHit.x
            val combinedScore = (leftHit.score + rightHit.score) * 0.5f
            return MatchResult(rowKey, true, combinedScore, leftHit.x, leftHit.y, combinedW, leftHit.height)
        }
        return full
    }

    private fun hasGreenPlayButton(frame: RgbFrame): Boolean {
        val x0 = 345.coerceIn(0, frame.width - 1)
        val x1 = 410.coerceIn(x0, frame.width - 1)
        val y0 = 220.coerceIn(0, frame.height - 1)
        val y1 = 255.coerceIn(y0, frame.height - 1)
        var greenPx = 0
        var total = 0
        for (y in y0..y1 step 2) {
            for (x in x0..x1 step 2) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (g > 100 && g > r + 25 && g > b + 25) greenPx++
                total++
            }
        }
        return total > 0 && (greenPx.toFloat() / total.toFloat()) >= 0.08f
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
                if (g > 90 && g > r + 25 && g > b + 25) greenPx++
                total++
            }
        }
        return total > 0 && (greenPx.toFloat() / total.toFloat()) >= 0.18f
    }

    private fun clearBattleState() {
        inBattle = false
        turnNumber = 0
        lastAttackButtonSeenMs = 0L
        lastBattleDecisionId = ""
        sameBattleDecisionAttempts = 0
        blockedTurnSlots.clear()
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

    private fun onMissionCompleted(nowMs: Long) {
        if (lastActionId == "mission_success_ok" && (nowMs - lastTapAtMs) < 3000L) {
            return
        }
        runsCompleted++
        if (runStartedAtMs > 0L) {
            val durSec = (nowMs - runStartedAtMs) / 1000.0
            if (durSec in 15.0..1800.0) {
                runDurationsSec.addLast(durSec)
                while (runDurationsSec.size > 20) runDurationsSec.removeFirst()
            }
        }
        runStartedAtMs = 0L
        pageFlipCount = 0
        battleNumber = 0
        clearBattleState()
        lastStoryContinueMs = 0L
        storyNudgeCount = 0
        // Suppress tooltip/dialog/NPC taps for 2.2s while Mission Success fades back to Village
        missionCompletedCooldownUntilMs = nowMs + 2200L
    }

    private fun detectExplorationTarget(
        gray: FloatArray,
        mode: MissionMode,
    ): Triple<String, MatchResult, String>? {
        val candidates: List<Triple<String, Float, String>> = when (mode) {
            MissionMode.THE_LEGENDARY_WEAPON -> listOf(
                Triple("npc_toxic_loc1", 0.63f, "Jalan ke Toxic Chunin"),
                Triple("npc_toxic_cave_brown", 0.63f, "Jalan ke Cave Ninja"),
                Triple("npc_toxic_jounin", 0.63f, "Jalan ke Boss Jounin"),
                Triple("arrow_toxic_go", 0.65f, "Masuk Gua (Go!)"),
                Triple("arrow_go_right", 0.65f, "Jalan ke Kanan"),
            )
            MissionMode.SAVE_THE_TEMPLE -> listOf(
                Triple("npc_temple_scout", 0.65f, "Jalan ke Temple Scout"),
                Triple("npc_temple_black", 0.65f, "Jalan ke Temple Ninja"),
                Triple("npc_temple_white", 0.65f, "Jalan ke Temple Boss"),
                Triple("arrow_go_right", 0.65f, "Jalan ke Kanan"),
            )
            MissionMode.FIERCE_CATS -> listOf(
                Triple("npc_cat_blue", 0.65f, "Jalan ke Evil Cat"),
                Triple("npc_cat_orange", 0.65f, "Jalan ke Fierce Cat"),
                Triple("arrow_go_right", 0.65f, "Jalan ke Kanan"),
            )
            MissionMode.ASSASSINS_PLOT -> listOf(
                Triple("npc_assassin_leader_purple", 0.65f, "Jalan ke Assassin Leader"),
                Triple("npc_battle_dog", 0.65f, "Jalan ke Battle Dog"),
                Triple("arrow_go_right", 0.65f, "Jalan ke Kanan"),
            )
            MissionMode.ROCK_VILLAGE -> listOf(
                Triple("npc_rock_brown", 0.65f, "Jalan ke Rock Ninja"),
                Triple("npc_rock_red", 0.65f, "Jalan ke Rock Boss"),
                Triple("arrow_go_right", 0.65f, "Jalan ke Kanan"),
            )
            MissionMode.CUSTOM_MISSION -> listOf(
                Triple("arrow_toxic_go", 0.66f, "Masuk Pintu (Go!)"),
                Triple("arrow_go_right", 0.65f, "Jalan ke Kanan"),
            )
            else -> listOf(Triple("arrow_go_right", 0.66f, "Jalan ke Kanan"))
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
        )
    }
}

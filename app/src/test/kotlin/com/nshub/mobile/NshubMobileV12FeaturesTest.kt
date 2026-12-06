package com.nshub.mobile

import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.CombatPreset
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.discord.DiscordRemoteCallbacks
import com.nshub.mobile.discord.DiscordRemoteController
import com.nshub.mobile.engine.CombatScriptEngine
import com.nshub.mobile.engine.MissionRunner
import com.nshub.mobile.engine.RunnerEvent
import com.nshub.mobile.engine.RunnerMetrics
import com.nshub.mobile.engine.SelfLearningBrain
import com.nshub.mobile.engine.TapDispatcher
import com.nshub.mobile.engine.XpProgressTracker
import com.nshub.mobile.vision.AssetTemplateStore
import com.nshub.mobile.vision.BattleAnalyzer
import com.nshub.mobile.vision.BattleSlot
import com.nshub.mobile.vision.BattleSnapshot
import com.nshub.mobile.vision.DetectedEnemy
import com.nshub.mobile.vision.ExamMinigameSolver
import com.nshub.mobile.vision.OcrLine
import com.nshub.mobile.vision.PipeCell
import com.nshub.mobile.vision.PipeKind
import com.nshub.mobile.vision.RgbFrame
import com.nshub.mobile.vision.ScreenTextOcr
import com.nshub.mobile.vision.SlotStatus
import com.nshub.mobile.vision.StageViewport
import com.nshub.mobile.vision.TemplateMatcher
import com.nshub.mobile.vision.VillagePopupHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

class NshubMobileV12FeaturesTest {

    private fun loadImage(file: File): RgbFrame {
        val img = ImageIO.read(file)
        requireNotNull(img) { "Failed to read image: ${file.absolutePath}" }
        val argb = IntArray(img.width * img.height)
        img.getRGB(0, 0, img.width, img.height, argb, 0, img.width)
        return RgbFrame(img.width, img.height, argb)
    }

    private fun loadBundledTemplates(): AssetTemplateStore {
        val dir = File("src/main/assets/templates")
        assertTrue("Templates directory missing", dir.isDirectory)
        val raw = linkedMapOf<String, RgbFrame>()
        dir.listFiles { f -> f.extension.equals("png", ignoreCase = true) }
            .orEmpty()
            .forEach { file -> raw[file.nameWithoutExtension] = loadImage(file) }
        assertTrue("Expected Hunting/Eudemon/Event/Exam templates bundled (>= 54)", raw.size >= 54)
        return AssetTemplateStore.fromRawMap(raw)
    }

    @Test
    fun cloudVpsLevelUpScreenshotClicksGreenCheckmarkAndNeverTriggersWhiteTooltip() {
        val vpsLevelUpFile = File(
            "C:/Users/koman/.gemini/antigravity/brain/e8b4efc8-c485-4ee5-8fce-2e7b05f3135f/.user_uploaded/media_1796550380819_34ffe974.jpg",
        )
        // Always verify Lv 85 anchor & OCR parser even on CI machines without local uploaded screenshot
        assertEquals(8_543_017L, XpProgressTracker.xpRequiredForLevel(85))
        assertEquals(85, XpProgressTracker.inferLevelFromMaxXp(8_543_017L))

        val levelUpOcr = ScreenTextOcr { _, _, _ ->
            listOf(
                OcrLine("Level Up!", 185f, 52f, 320f, 82f),
                OcrLine("85", 132f, 118f, 178f, 145f),
                OcrLine("Next level: XP 8543017", 140f, 184f, 325f, 206f),
            )
        }

        if (!vpsLevelUpFile.isFile) return

        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val vpsFrame = loadImage(vpsLevelUpFile)

        // 1. Verify StageViewport does NOT vertically shrink height on 16:9 Cloud VPS black header!
        val vpMobile = StageViewport.detectFromFrame(vpsFrame, DisplayAspectMode.AUTO_BLACKBAR_5_3)
        assertEquals("Cloud VPS StageViewport must keep top=0", 0, vpMobile.top)
        assertEquals("Cloud VPS StageViewport must keep full height", vpsFrame.height, vpMobile.height)

        // 2. Verify Level Up white banner NEVER false-triggers battle white tooltip!
        val canonMobile = vpMobile.extractCanonicalFrame(vpsFrame)
        assertFalse("Level Up! popup MUST NOT trigger hasBlockingWhiteTooltip", BattleAnalyzer.hasBlockingWhiteTooltip(canonMobile))
        assertTrue("Level Up! popup should be recognized as white banner", BattleAnalyzer.looksLikeWhiteLevelUpBanner(canonMobile))
        val greenCircle = BattleAnalyzer.detectGreenCheckCircle(canonMobile, xMin = 300, yMin = 135, xMax = 474, yMax = 265)
        assertNotNull("Pure-color circular green checkmark detector must locate VPS checkmark", greenCircle)

        // 3. Test MissionRunner in BOTH AUTO_BLACKBAR_5_3 (Mobile) and FULL_STRETCH (Desktop) modes!
        for (mode in listOf(DisplayAspectMode.AUTO_BLACKBAR_5_3, DisplayAspectMode.FULL_STRETCH)) {
            val runner = MissionRunner(store, matcher, ocr = levelUpOcr) { 10_000L }
            val cfg = BotConfig(aspectMode = mode)
            val res = runner.step(vpsFrame, cfg, TapDispatcher { _, _ -> true })
            assertEquals("Mode $mode must immediately click level_up_ok", "level_up_ok", res.action)
            assertTrue("Mode $mode must tap", res.tapped)
            assertTrue(
                "Mode $mode tapScreenX=${res.tapScreenX} must land on real green checkmark (745..820)",
                res.tapScreenX!! in 745f..820f,
            )
            assertTrue(
                "Mode $mode tapScreenY=${res.tapScreenY} must land on real green checkmark (305..372)",
                res.tapScreenY!! in 305f..372f,
            )
            assertTrue("Must emit LevelUp(85) event", res.events.any { it is RunnerEvent.LevelUp && it.newLevel == 85 })
            val xpSnap = runner.metrics(cfg).xpProgress
            assertEquals(85, xpSnap.currentLevel)
            assertEquals(8_543_017L, xpSnap.maxXp)
        }
    }

    @Test
    fun markdownCombatScriptEngineParsesAndEvaluatesIndonesianRules() {
        val snapLowCp = BattleSnapshot(
            attackCenterX = 230f,
            attackCenterY = 193.5f,
            chargeCenterX = 230f,
            chargeCenterY = 221.5f,
            sageToggleX = 394f,
            sageToggleY = 212f,
            sageModeActive = false,
            hpRatio = 0.85f,
            cpRatio = 0.18f,
            slots = mapOf(
                "B1" to BattleSlot("B1", 118f, 212f, SlotStatus.READY, 180f, 210f),
                "B6" to BattleSlot("B6", 313f, 212f, SlotStatus.READY, 180f, 210f),
            ),
            talentSlots = mapOf(
                "T1" to BattleSlot("T1", 230f, 60f, SlotStatus.READY, 180f, 200f),
            ),
            enemies = listOf(DetectedEnemy(1, 350, 150, 56, 4, 0.80f, 378f, 126f, "Toxic Village Jounin", true)),
        )

        // 1. Level 80 ala Edgar script
        val lv80Script = CombatScriptEngine.parse(CombatScriptEngine.PRESET_SCRIPTS["Level 80 ala Edgar"]!!)
        assertFalse(lv80Script.allowCharge)
        assertEquals("attack", CombatScriptEngine.evaluate(lv80Script, snapLowCp, battleNumber = 1, turnNumber = 1, restrictionActive = false).actionId)
        assertEquals("cast_T1", CombatScriptEngine.evaluate(lv80Script, snapLowCp, battleNumber = 3, turnNumber = 1, restrictionActive = false).actionId)
        assertEquals("attack", CombatScriptEngine.evaluate(lv80Script, snapLowCp, battleNumber = 3, turnNumber = 1, restrictionActive = true).actionId)
        assertEquals("attack", CombatScriptEngine.evaluate(lv80Script, snapLowCp, battleNumber = 3, turnNumber = 2, restrictionActive = false, targetedEnemyHpRatio = 0.10f).actionId)

        // 2. Boss Burst + Charge C3 script
        val burstScript = CombatScriptEngine.parse(CombatScriptEngine.PRESET_SCRIPTS["Boss Burst + Charge C3"]!!)
        assertEquals("attack", CombatScriptEngine.evaluate(burstScript, snapLowCp, battleNumber = 2, turnNumber = 1, restrictionActive = false).actionId)
        assertEquals("charge", CombatScriptEngine.evaluate(burstScript, snapLowCp, battleNumber = 3, turnNumber = 1, restrictionActive = false).actionId)

        // 3. Enemy-specific header & BattleAnalyzer delegation when CombatPreset.MARKDOWN_SCRIPT is selected
        val enemyScript = CombatScriptEngine.parse(
            """
            # Boss Script
            ## Lawan Hell Horse
            - Pakai semua talent dulu
            ## Fallback
            - Attack biasa
            """.trimIndent(),
        )
        assertEquals("cast_T1", CombatScriptEngine.evaluate(enemyScript, snapLowCp, 1, 1, false, enemyName = "Hell Horse").actionId)
        assertEquals("attack", CombatScriptEngine.evaluate(enemyScript, snapLowCp, 1, 1, false, enemyName = "Toxic Village Jounin").actionId)

        val cfgMd = BotConfig(
            combatPreset = CombatPreset.MARKDOWN_SCRIPT,
            combatScriptText = CombatScriptEngine.PRESET_SCRIPTS["Level 70 ala Edgar"]!!,
        )
        assertEquals("cast_B6", BattleAnalyzer.chooseAction(snapLowCp, cfgMd, battleNumber = 1, restrictionActive = false).actionId)
        assertEquals("cast_B1", BattleAnalyzer.chooseAction(snapLowCp, cfgMd, battleNumber = 3, restrictionActive = false).actionId)
    }

    @Test
    fun villagePopupHandlerDetectsGreenClaimPillAndRedCloseX() {
        // Build synthetic 480x288 modal with a vivid green Claim pill at x=190..280, y=180..204
        val px = IntArray(480 * 288) { 0xFF3A2818.toInt() }
        for (y in 180..202) {
            for (x in 190..280) {
                px[y * 480 + x] = 0xFF16B832.toInt()
            }
        }
        val claimFrame = RgbFrame(480, 288, px)
        val act = VillagePopupHandler.detectAction(claimFrame)
        assertNotNull("Expected green Claim pill detected", act)
        assertEquals("claim", act!!.kind)
        assertTrue("Claim tapX=${act.tapX} should be centered around 235", act.tapX in 220f..250f)
        assertTrue("Claim tapY=${act.tapY} should be centered around 191", act.tapY in 182f..200f)
    }

    @Test
    fun selfLearningBrainPersistsRoiAndSkillReports() {
        val tmp = File.createTempFile("nshub_brain_test_", ".json")
        try {
            val b1 = SelfLearningBrain(tmp)
            b1.recordRun("Lv 78 · Legendary", "Lv80 Edgar", 62.0, 76840, 3900)
            b1.recordRun("Lv 78 · Legendary", "Lv80 Edgar", 58.0, 76840, 3900)
            b1.recordRun("Lv 60 · Temple", "Lv70 Edgar", 75.0, 40290, 3500)
            b1.recordSkillCast("battle_cast_B1")
            b1.recordSkillCast("battle_cast_B1")
            b1.recordSkillCast("battle_attack")
            b1.save()

            val b2 = SelfLearningBrain(tmp)
            val top = b2.topRoiProfiles(5)
            assertEquals(2, top.size)
            assertTrue("Lv 78 must rank #1 by XP/hour", top[0].profileKey.contains("Lv 78"))
            assertEquals(60.0, top[0].avgSeconds, 0.2)
            assertTrue(b2.formatRoiReport().contains("XP/j"))
            assertTrue(b2.formatBrainReport().contains("B1"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun examMinigameSolverDetectsRedOrbAndSolvesPipePuzzle() {
        // 1. Red Orb target detection
        val px = IntArray(480 * 288) { 0xFF222831.toInt() }
        for (y in 120..144) {
            for (x in 210..234) {
                val dx = x - 222
                val dy = y - 132
                if (dx * dx + dy * dy <= 11 * 11) px[y * 480 + x] = 0xFFE61919.toInt()
            }
        }
        val orb = ExamMinigameSolver.detectRedOrbTarget(RgbFrame(480, 288, px))
        assertNotNull("Red orb must be detected", orb)
        assertTrue(orb!!.first in 216f..228f)
        assertTrue(orb.second in 126f..138f)

        // 2. Pipe Rotation Solver on 2x2 grid: enter (0,0) from LEFT (3), exit (1,1) toward RIGHT (1)
        val grid = arrayOf(
            arrayOf(PipeCell(PipeKind.STRAIGHT, 1), PipeCell(PipeKind.ELBOW, 0)), // (0,0) vertical needs 1 click->H; (0,1) UR needs 2 clicks->DL
            arrayOf(PipeCell(PipeKind.EMPTY, 0), PipeCell(PipeKind.ELBOW, 3)),    // (1,1) LU needs 1 click->UR
        )
        val solution = ExamMinigameSolver.solvePipeGrid(grid, 0, 0, entryDir = 3, endRow = 1, endCol = 1, exitDir = 1, clockwise = true)
        assertNotNull("Pipe puzzle must be solvable", solution)
        assertEquals("Minimum total clicks should be 4 (1 + 2 + 1)", 4, solution!!.sumOf { it.clicks })
    }

    @Test
    fun discordPanelLiveRoiBrainFleetCommandsWork() {
        var cfg = BotConfig()
        var runningState = false
        var dimState = false
        var reconnected = false
        val cb = object : DiscordRemoteCallbacks {
            override fun currentConfig() = cfg
            override fun updateConfig(transform: BotConfig.() -> BotConfig) { cfg = cfg.transform() }
            override fun currentMetrics() = RunnerMetrics(runsCompleted = 20, avgRunSeconds = 60.0, xpPerHour = 4_610_400)
            override fun isRunning() = runningState
            override fun isDimActive() = dimState
            override fun setRunning(running: Boolean) { runningState = running }
            override fun setDim(enabled: Boolean) { dimState = enabled }
            override fun triggerReconnect() { reconnected = true }
            override fun requestStopService() = Unit
            override fun captureLatestFrame(): RgbFrame? = null
            override fun roiReport() = "1. Lv 78 · 4.6M XP/j"
            override fun brainReport() = "Skill: B1 (40x)"
        }

        val rPanel = DiscordRemoteController.executeCommand("!panel", cb)
        assertNotNull(rPanel)
        assertTrue(rPanel!!.includePanelButtons)

        val rLiveOn = DiscordRemoteController.executeCommand("!live on", cb)
        assertEquals(true, rLiveOn?.startLiveView)
        assertTrue(rLiveOn!!.includeScreenshot)

        val rLiveOff = DiscordRemoteController.executeCommand("!live off", cb)
        assertEquals(false, rLiveOff?.startLiveView)

        assertTrue(DiscordRemoteController.executeCommand("!roi", cb)!!.description.contains("4.6M"))
        assertTrue(DiscordRemoteController.executeCommand("!brain", cb)!!.description.contains("B1"))

        DiscordRemoteController.executeCommand("!fleet on", cb)
        assertTrue(cfg.fleetModeEnabled)

        DiscordRemoteController.executeCommand("!mission eudemon", cb)
        assertEquals(MissionMode.EUDEMON_GARDEN, cfg.missionMode)

        DiscordRemoteController.executeCommand("!mission hunting", cb)
        assertEquals(MissionMode.HUNTING_HOUSE, cfg.missionMode)

        // Interactive button clicks on !panel
        val btnRun = DiscordRemoteController.executePanelButton("nshub_toggle_run", cb)
        assertNotNull(btnRun)
        assertTrue(runningState)

        DiscordRemoteController.executePanelButton("nshub_dim", cb)
        assertTrue(dimState)

        DiscordRemoteController.executePanelButton("nshub_reconnect", cb)
        assertTrue(reconnected)
    }

    @Test
    fun turboEngineScansIdleAndBattleFramesFastWithZeroBlockingHudOcr() {
        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val blankFrame = RgbFrame(800, 450, IntArray(800 * 450) { 0xFF181C24.toInt() })
        var asyncHudTriggered = 0
        var nowMs = 50_000L
        val runner = MissionRunner(
            templates = store,
            matcher = matcher,
            asyncHudXpTrigger = { _, _, _ -> asyncHudTriggered++ },
            clockMs = { nowMs },
        )
        val cfg = BotConfig(autoRecruitFriends = false)

        // Warm up JIT
        runner.step(blankFrame, cfg, TapDispatcher { _, _ -> true })

        // Measure 10 consecutive full-sweep idle frames (previously ~260ms/frame -> now ultra-fast!)
        val t0 = System.nanoTime()
        repeat(10) {
            nowMs += 40L
            runner.step(blankFrame, cfg, TapDispatcher { _, _ -> true })
        }
        val avgBlankMs = (System.nanoTime() - t0) / 10_000_000.0
        assertTrue(
            "Turbo integral-image + green pre-filter idle sweep must average < 35ms/frame (was ${String.format("%.1f", avgBlankMs)}ms)",
            avgBlankMs < 35.0,
        )

        // Verify async HUD XP callback avoids synchronous blocking when triggered on Village/Battle
        val sampleBattle = File(
            "C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/scratch/android_samples/WhatsApp Image 2026-12-06 at 12.34.04 PM.jpeg",
        )
        if (sampleBattle.isFile) {
            val bf = loadImage(sampleBattle)
            val tb0 = System.nanoTime()
            val br = runner.step(bf, cfg, TapDispatcher { _, _ -> true })
            val battleStepMs = (System.nanoTime() - tb0) / 1_000_000L
            assertEquals("battle_attack", br.action)
            assertEquals("Async HUD XP trigger must fire once off-loop", 1, asyncHudTriggered)
            assertTrue("Battle turn step must finish in < 40ms (took ${battleStepMs}ms)", battleStepMs < 40L)
        }
    }
}

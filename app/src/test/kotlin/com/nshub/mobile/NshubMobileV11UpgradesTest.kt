package com.nshub.mobile

import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.ChargeCombatScope
import com.nshub.mobile.config.CombatPreset
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.EnemyTargetPriority
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.config.RecruitMode
import com.nshub.mobile.discord.DiscordNotifier
import com.nshub.mobile.discord.DiscordRemoteCallbacks
import com.nshub.mobile.discord.DiscordRemoteController
import com.nshub.mobile.engine.HudXpReading
import com.nshub.mobile.engine.MissionRunner
import com.nshub.mobile.engine.RecoveryActions
import com.nshub.mobile.engine.RunnerEvent
import com.nshub.mobile.engine.RunnerMetrics
import com.nshub.mobile.engine.TapDispatcher
import com.nshub.mobile.engine.XpProgressTracker
import com.nshub.mobile.vision.AssetTemplateStore
import com.nshub.mobile.vision.BattleAnalyzer
import com.nshub.mobile.vision.BattleSlot
import com.nshub.mobile.vision.BattleSnapshot
import com.nshub.mobile.vision.DetectedEnemy
import com.nshub.mobile.vision.MissionOcrParser
import com.nshub.mobile.vision.OcrLine
import com.nshub.mobile.vision.RgbFrame
import com.nshub.mobile.vision.Roi
import com.nshub.mobile.vision.ScreenTextOcr
import com.nshub.mobile.vision.SlotStatus
import com.nshub.mobile.vision.StageViewport
import com.nshub.mobile.vision.TemplateMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

class NshubMobileV11UpgradesTest {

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
        assertTrue("Expected recruit & team templates bundled (>= 40)", raw.size >= 40)
        return AssetTemplateStore.fromRawMap(raw)
    }

    // -------------------------------------------------------------------------
    // 1. Live Level, XP Curve (Lv 1..100) & Target-Level ETA
    // -------------------------------------------------------------------------

    @Test
    fun xpCurveMatchesVerifiedAnchorsAndCalculatesTargetEta() {
        assertEquals(5_437_326L, XpProgressTracker.xpRequiredForLevel(80))
        assertEquals(7_807_145L, XpProgressTracker.xpRequiredForLevel(84))
        assertEquals(178_850L, XpProgressTracker.xpRequiredForLevel(44))

        // Monotonic curve across Lv 80..99
        var prev = XpProgressTracker.xpRequiredForLevel(80)
        for (lv in 81..99) {
            val cur = XpProgressTracker.xpRequiredForLevel(lv)
            assertTrue("Expected Lv $lv XP ($cur) > Lv ${lv - 1} ($prev)", cur > prev)
            prev = cur
        }

        // Inferring level from maxXp works even when Floating HUD covers the top-left Lv badge!
        assertEquals(84, XpProgressTracker.inferLevelFromMaxXp(7_807_145L))
        assertEquals(80, XpProgressTracker.inferLevelFromMaxXp(5_437_326L))

        // OCR parsing of real Ninja Saga top-left HUD lines (ignores HP/CP/SP, extracts XP & Lv!)
        val hudLines = listOf(
            OcrLine("84", 24f, 2f, 38f, 14f),
            OcrLine("3810 / 3810", 70f, 17f, 118f, 22f),
            OcrLine("3630 / 3630", 70f, 24f, 118f, 28f),
            OcrLine("5011484 / 7807145", 62f, 31f, 128f, 37f),
            OcrLine("0 / 1160", 76f, 39f, 114f, 44f),
        )
        val parsed = MissionOcrParser.parseHudXpAndLevel(hudLines)
        assertNotNull(parsed)
        assertEquals(84, parsed!!.level)
        assertEquals(5_011_484L, parsed.currentXp)
        assertEquals(7_807_145L, parsed.maxXp)

        // Tracker ETA calculation & Level Up detection
        val tracker = XpProgressTracker()
        assertFalse(tracker.recordHudReading(parsed, 10_000L))
        val snap = tracker.snapshot(
            configuredTargetLevel = 0, // auto next level (Lv 85)
            missionRewardXp = 76_840,
            avgRunSeconds = 60.0,
            runsCompleted = 5,
            nowMs = 310_000L,
        )
        assertEquals(84, snap.currentLevel)
        assertEquals(85, snap.targetLevel)
        assertEquals(2_795_661L, snap.xpRemainingToTarget)
        assertEquals(37, snap.runsRemainingToTarget) // ceil(2,795,661 / 76,840)
        assertTrue("Expected XP% ~64.2%, got ${snap.xpPercent}", (snap.xpPercent ?: 0f) in 64.0f..64.4f)
        assertTrue("Expected ETA ~2183s, got ${snap.etaSeconds}", (snap.etaSeconds ?: 0.0) in 2100.0..2300.0)

        // Genuine Level Up 84 -> 85 via HUD OCR requires 3 consecutive agreeing readings (zero single-frame glitch spam!)
        val lv85Reading = HudXpReading(85, 12_000L, XpProgressTracker.xpRequiredForLevel(85))
        assertFalse("1st HUD frame must not fire premature LevelUp", tracker.recordHudReading(lv85Reading, 400_000L))
        assertFalse("2nd HUD frame must not fire premature LevelUp", tracker.recordHudReading(lv85Reading, 405_000L))
        assertTrue("3rd consecutive agreeing HUD frame confirms real LevelUp", tracker.recordHudReading(lv85Reading, 410_000L))
        val afterUp = tracker.snapshot(85, 76_840, 60.0, 42, 410_000L)
        assertTrue(afterUp.reachedTargetLevel)
        assertEquals(1, afterUp.levelUps)
    }

    // -------------------------------------------------------------------------
    // 2. Auto-Recruit 2 Friends (0/2 -> 2/2) Smart & Manual Modes
    // -------------------------------------------------------------------------

    @Test
    fun autoRecruitDetectsMultipleOrangeButtonsSmartLevelFilterManualNameAndPopups() {
        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val btnRecruitFile = File("src/main/assets/templates/btn_recruit.png")
        val btnRaw = loadImage(btnRecruitFile)
        val scaledW = (btnRaw.width * 0.495f).toInt().coerceAtLeast(10)
        val scaledH = (btnRaw.height * 0.495f).toInt().coerceAtLeast(6)
        val btnSmall = btnRaw.cropAndResize(0, 0, btnRaw.width, btnRaw.height, scaledW, scaledH)

        // Compose a synthetic 480x288 Desktop-like canvas with 2 orange 'Recruit' buttons at x=100 & x=220, y=250
        val canvas = IntArray(480 * 288) { 0xFF2B2218.toInt() }
        fun blit(src: RgbFrame, ox: Int, oy: Int) {
            for (y in 0 until src.height) {
                for (x in 0 until src.width) {
                    val dx = ox + x
                    val dy = oy + y
                    if (dx in 0 until 480 && dy in 0 until 288) {
                        canvas[dy * 480 + dx] = src.pixel(x, y)
                    }
                }
            }
        }
        // Also blit btn_mission_room so runner knows we are on Village!
        val mrRaw = loadImage(File("src/main/assets/templates/btn_mission_room.png"))
        val mrSmall = mrRaw.cropAndResize(0, 0, mrRaw.width, mrRaw.height, (mrRaw.width * 0.495f).toInt(), (mrRaw.height * 0.495f).toInt())
        blit(mrSmall, 55, 102)
        blit(btnSmall, 95, 250)
        blit(btnSmall, 220, 250)
        val desktopVillage = RgbFrame(480, 288, canvas)

        // Verify matchAll finds BOTH orange Recruit buttons
        val allBtns = matcher.matchAll(
            desktopVillage.toGrayscale(),
            480,
            288,
            store.get("btn_recruit"),
            0.60f,
            Roi(0, 65, 480, 223),
        ).filter { BattleAnalyzer.isOrangeRecruitButton(desktopVillage, it) }
        assertEquals("Expected 2 orange Recruit buttons", 2, allBtns.size)

        // Smart Recruit: Player is Lv 84; Card 1 (x≈95) is Lv 90 (too high!), Card 2 (x≈220) is Lv 82 (eligible!)
        val smartOcr = ScreenTextOcr { _, _, roi ->
            when {
                roi.x < 50 && roi.y < 20 -> listOf(
                    OcrLine("84", 24f, 2f, 38f, 14f),
                    OcrLine("5011484 / 7807145", 62f, 31f, 128f, 37f),
                )
                roi.x in 120..190 && roi.y < 40 -> listOf(OcrLine("0/2", 146f, 18f, 164f, 30f))
                roi.x < 160 && roi.y > 150 -> listOf(OcrLine("Lv 90", 98f, 220f, 130f, 232f))
                roi.x >= 160 && roi.y > 150 -> listOf(OcrLine("Lv 82", 224f, 220f, 256f, 232f))
                else -> emptyList()
            }
        }

        val runner = MissionRunner(store, matcher, ocr = smartOcr) { 20_000L }
        val cfgSmart = BotConfig(
            aspectMode = DisplayAspectMode.FULL_STRETCH,
            autoRecruitFriends = true,
            recruitMode = RecruitMode.SMART,
            recruitTargetCount = 2,
        )
        val rRecruit = runner.step(desktopVillage, cfgSmart, TapDispatcher { _, _ -> true })
        assertEquals("recruit_friend_1", rRecruit.action)
        assertTrue(rRecruit.tapped)
        assertTrue(
            "Smart Recruit must choose Card 2 (Lv 82 <= 84, x≈235) instead of Card 1 (Lv 90), tapped x=${rRecruit.tapCanonicalX}",
            (rRecruit.tapCanonicalX ?: 0f) > 190f,
        )

        // Team 2/2 immediately skips recruit and opens Mission Room!
        val fullTeamOcr = ScreenTextOcr { _, _, roi ->
            if (roi.x in 120..190 && roi.y < 40) listOf(OcrLine("2/2", 146f, 18f, 164f, 30f)) else emptyList()
        }
        val runnerFull = MissionRunner(store, matcher, ocr = fullTeamOcr) { 30_000L }
        val rSkip = runnerFull.step(desktopVillage, cfgSmart, TapDispatcher { _, _ -> true })
        assertEquals("open_mission_room", rSkip.action)
        assertEquals(2, runnerFull.metrics(cfgSmart).teamCount)

        // Manual Recruit name matching & popup OCR parser
        assertEquals(
            "emdiphi",
            MissionOcrParser.matchFriendName(listOf(OcrLine("emdlphi", 220f, 232f, 260f, 244f)), listOf("Wyz", "emdiphi")),
        )
        val (isErr, isMax) = MissionOcrParser.detectRecruitErrorPopup(
            listOf(OcrLine("You cannot recruit more than 2 friends at the same time.", 100f, 110f, 380f, 130f)),
        )
        assertTrue(isErr)
        assertTrue(isMax)
    }

    // -------------------------------------------------------------------------
    // 3. Enemy Priority Targeting, Talent Ring & Smart Combat Presets
    // -------------------------------------------------------------------------

    @Test
    fun enemyTargetingBossJouninFinisherAndPerWaveChargeWorkCleanly() {
        val boss = DetectedEnemy(1, 370, 95, 68, 4, hpRatio = 0.85f, tapX = 404f, tapY = 71f, name = "Lv84 Toxic Village Jounin", isBoss = true)
        val minionHigh = DetectedEnemy(2, 360, 145, 58, 4, hpRatio = 0.70f, tapX = 389f, tapY = 121f, name = "Lv84 Toxic Village Chunin", isBoss = false)
        val minionLow = DetectedEnemy(3, 355, 190, 58, 4, hpRatio = 0.12f, tapX = 384f, tapY = 166f, name = "Lv78 Toxic Village Genin", isBoss = false)

        // AUTO_SMART in Combat 3 focuses Boss Jounin first (even when all 3 enemies are full HP)!
        val bossFull = boss.copy(hpRatio = 1.0f)
        val c3Target = BattleAnalyzer.chooseTargetEnemy(listOf(bossFull, minionHigh.copy(hpRatio = 1.0f), minionLow.copy(hpRatio = 1.0f)), EnemyTargetPriority.AUTO_SMART, battleNumber = 3)
        assertEquals(1, c3Target?.index)

        // Once Boss is dead in Combat 3, AUTO_SMART switches to Lowest-HP wounded minion!
        val c3PostBoss = BattleAnalyzer.chooseTargetEnemy(listOf(minionHigh, minionLow), EnemyTargetPriority.AUTO_SMART, battleNumber = 3)
        assertEquals(3, c3PostBoss?.index)

        // AUTO_SMART in Combat 1 skips redundant tap when all minions are full HP, but focuses wounded minion immediately!
        assertNull(BattleAnalyzer.chooseTargetEnemy(listOf(minionHigh.copy(hpRatio = 1.0f), minionLow.copy(hpRatio = 1.0f)), EnemyTargetPriority.AUTO_SMART, battleNumber = 1))
        val c1Target = BattleAnalyzer.chooseTargetEnemy(listOf(minionHigh, minionLow), EnemyTargetPriority.AUTO_SMART, battleNumber = 1)
        assertEquals(3, c1Target?.index)

        // Synthetic BattleSnapshot with Ready Talent T1, Ready Basic B1, Low CP (15%)
        val snap = BattleSnapshot(
            attackCenterX = 230f,
            attackCenterY = 193.5f,
            chargeCenterX = 230f,
            chargeCenterY = 221.5f,
            sageToggleX = 394f,
            sageToggleY = 212f,
            sageModeActive = false,
            hpRatio = 0.90f,
            cpRatio = 0.15f,
            slots = mapOf(
                "B1" to BattleSlot("B1", 118f, 212f, SlotStatus.READY, 180f, 210f),
                "B6" to BattleSlot("B6", 313.5f, 212f, SlotStatus.READY, 180f, 210f),
            ),
            talentSlots = mapOf(
                "T1" to BattleSlot("T1", 230f, 60f, SlotStatus.READY, 170f, 190f),
            ),
            enemies = listOf(minionLow),
        )

        // 1. Finisher Attack triggers when enemy HP (12%) <= finisherAttackHpPercent (15%)
        val cfgFinisher = BotConfig(
            combatPreset = CombatPreset.DEFAULT_FAST,
            allowCharge = false,
            finisherAttackHpPercent = 15,
        )
        val decFin = BattleAnalyzer.chooseAction(snap, cfgFinisher, battleNumber = 3, restrictionActive = false, targetedEnemyHpRatio = 0.12f)
        assertEquals("attack", decFin.actionId)
        assertTrue(decFin.label.contains("Finisher"))

        // 2. Per-Combat Charge Scope: COMBAT_3_ONLY does NOT charge in Combat 1, DOES charge in Combat 3!
        val cfgC3Charge = BotConfig(
            combatPreset = CombatPreset.BOSS_BURST_SMART,
            allowCharge = true,
            chargeBelowCpPercent = 25,
            chargeCombatScope = ChargeCombatScope.COMBAT_3_ONLY,
            finisherAttackHpPercent = 0,
        )
        assertEquals("attack", BattleAnalyzer.chooseAction(snap, cfgC3Charge, battleNumber = 1, restrictionActive = false).actionId)
        assertEquals("charge", BattleAnalyzer.chooseAction(snap, cfgC3Charge, battleNumber = 3, restrictionActive = false).actionId)

        // 3. BOSS_BURST_SMART with high CP casts Ready Talent T1 first in Combat 3!
        val snapHighCp = snap.copy(cpRatio = 0.85f)
        assertEquals("cast_T1", BattleAnalyzer.chooseAction(snapHighCp, cfgC3Charge, battleNumber = 3, restrictionActive = false).actionId)

        // 4. Dual-wave CUSTOM_ORDER uses customWave12Order in C1-2 and customSlotOrder in C3+
        val cfgDual = BotConfig(
            combatPreset = CombatPreset.CUSTOM_ORDER,
            customWave12Order = listOf("B6", "ATTACK"),
            customSlotOrder = listOf("TALENT", "B1", "ATTACK"),
            allowCharge = false,
            finisherAttackHpPercent = 0,
        )
        assertEquals("cast_B6", BattleAnalyzer.chooseAction(snapHighCp, cfgDual, battleNumber = 2, restrictionActive = false).actionId)
        assertEquals("cast_T1", BattleAnalyzer.chooseAction(snapHighCp, cfgDual, battleNumber = 3, restrictionActive = false).actionId)
    }

    @Test
    fun realAndroidBattleScreenshotDetectsEnemyHpBarAndTalentRing() {
        val battleFile = File(
            "C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/scratch/android_samples/WhatsApp Image 2026-12-06 at 12.34.04 PM.jpeg",
        )
        if (!battleFile.isFile) return

        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val full = loadImage(battleFile)
        val vp = StageViewport.detectFromFrame(full, DisplayAspectMode.AUTO_BLACKBAR_5_3)
        val canon = vp.extractCanonicalFrame(full)
        val atk = matcher.matchMultiScale(canon.toGrayscale(), 480, 288, store.get("btn_attack"), 0.62f, Roi(155, 135, 160, 110))
        assertTrue(atk.matched)

        val snap = BattleAnalyzer.analyze(canon, atk)
        assertEquals("Expected exact 1 unobstructed enemy HP bar (Lv84 Chunin) on 12.34.04 screenshot", 1, snap.enemies.size)
        val firstEnemy = snap.enemies.first()
        assertTrue("Expected Chunin HP bar around y=185..198, got ${firstEnemy.barTop}", firstEnemy.barTop in 185..198)
        assertTrue("Enemy tapY (${firstEnemy.tapY}) must be ABOVE HP bar (${firstEnemy.barTop})", firstEnemy.tapY < firstEnemy.barTop)
        assertEquals("T1 purple talent must be READY", SlotStatus.READY, snap.talentSlots["T1"]?.status)
        assertEquals("T3 purple talent must be READY", SlotStatus.READY, snap.talentSlots["T3"]?.status)
        assertEquals("T2 metal slot must be EMPTY", SlotStatus.EMPTY, snap.talentSlots["T2"]?.status)
        assertEquals("T4 metal slot must be EMPTY", SlotStatus.EMPTY, snap.talentSlots["T4"]?.status)

        // Also verify unobstructed upper-right Lv78 Toxic Village Genin HP bar on tooltip battle screenshot
        val tooltipBattle = File(
            "C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/.user_uploaded/media_1796542127617_9e48af0a.jpg",
        )
        if (tooltipBattle.isFile) {
            val tf = loadImage(tooltipBattle)
            val tvp = StageViewport.detectFromFrame(tf, DisplayAspectMode.AUTO_BLACKBAR_5_3)
            val tEnemies = BattleAnalyzer.detectBattleEnemies(tvp.extractCanonicalFrame(tf))
            assertEquals("Expected exact 1 alive enemy (Lv78 Genin) on tooltip battle screenshot", 1, tEnemies.size)
            assertTrue("Expected Genin HP bar around y=140..158, got ${tEnemies[0].barTop}", tEnemies[0].barTop in 140..158)
        }
    }

    // -------------------------------------------------------------------------
    // 4. Auto-Reconnect & 3-Level Anti-Stuck Watchdog
    // -------------------------------------------------------------------------

    @Test
    fun autoReconnectAndThreeLevelWatchdogRecoverDisconnectAndFreeze() {
        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val blankFrame = RgbFrame(800, 480, IntArray(800 * 480) { 0xFF101010.toInt() })
        val cfg = BotConfig(
            autoReconnectEnabled = true,
            stuckTimeoutSeconds = 30,
            autoRelaunchOnFreeze = true,
            autoRecruitFriends = false,
        )

        // 1. Disconnect popup OCR triggers immediate Reconnect tap + ReconnectTriggered event
        val disconnectOcr = ScreenTextOcr { _, _, _ ->
            listOf(
                OcrLine("Connection lost. Session expired.", 120f, 110f, 360f, 130f),
                OcrLine("Reconnect", 205f, 165f, 275f, 185f),
            )
        }
        var nowMs = 10_000L
        val recRunner = MissionRunner(store, matcher, ocr = disconnectOcr) { nowMs }
        recRunner.step(blankFrame, cfg, TapDispatcher { _, _ -> true })
        nowMs += 4_000L
        val rRec = recRunner.step(blankFrame, cfg, TapDispatcher { _, _ -> true })
        assertEquals("ocr_reconnect_play", rRec.action)
        assertTrue(rRec.tapped)
        assertTrue(rRec.events.any { it is RunnerEvent.ReconnectTriggered })

        // 2. Frozen unknown screen escalates cleanly through Watchdog Lv1 -> Lv2 (Back) -> Lv3 (Relaunch)
        var tFreeze = 100_000L
        val freezeRunner = MissionRunner(store, matcher) { tFreeze }
        var backPressed = false
        val recovery = object : RecoveryActions {
            override fun pressBack(): Boolean {
                backPressed = true
                return true
            }
        }
        freezeRunner.step(blankFrame, cfg, TapDispatcher { _, _ -> true }, recovery)

        tFreeze += 31_000L // Level 1 (>= 30s)
        val rLv1 = freezeRunner.step(blankFrame, cfg, TapDispatcher { _, _ -> true }, recovery)
        assertEquals("watchdog_nudge", rLv1.action)
        assertTrue(rLv1.events.any { it is RunnerEvent.StuckAlert && it.recoveryLevel == 1 })

        tFreeze += 21_000L // Level 2 (>= 50s)
        val rLv2 = freezeRunner.step(blankFrame, cfg, TapDispatcher { _, _ -> true }, recovery)
        assertEquals("watchdog_back_reset", rLv2.action)
        assertTrue("Expected Watchdog Lv2 to call pressBack()", backPressed)
        assertTrue(rLv2.events.any { it is RunnerEvent.StuckAlert && it.recoveryLevel == 2 })

        tFreeze += 26_000L // Level 3 (>= 75s)
        val rLv3 = freezeRunner.step(blankFrame, cfg, TapDispatcher { _, _ -> true }, recovery)
        assertEquals("watchdog_relaunch", rLv3.action)
        assertTrue(rLv3.events.any { it is RunnerEvent.RelaunchGameRequested })
    }

    // -------------------------------------------------------------------------
    // 5. Discord Remote Commands & Status Formatting
    // -------------------------------------------------------------------------

    @Test
    fun discordRemoteCommandsControlBotConfigStateAndScreenshots() {
        var cfg = BotConfig()
        var runningState = false
        var dimState = false
        var reconnected = false
        var stopped = false

        val cb = object : DiscordRemoteCallbacks {
            override fun currentConfig() = cfg
            override fun updateConfig(transform: BotConfig.() -> BotConfig) { cfg = cfg.transform() }
            override fun currentMetrics() = RunnerMetrics(runsCompleted = 12, avgRunSeconds = 64.0, xpPerHour = 4_322_000, teamCount = 2)
            override fun isRunning() = runningState
            override fun isDimActive() = dimState
            override fun setRunning(running: Boolean) { runningState = running }
            override fun setDim(enabled: Boolean) { dimState = enabled }
            override fun triggerReconnect() { reconnected = true }
            override fun requestStopService() { stopped = true }
            override fun captureLatestFrame(): RgbFrame? = null
        }

        assertNull(DiscordRemoteController.executeCommand("halo biasa", cb))

        val rOn = DiscordRemoteController.executeCommand("!on", cb)
        assertNotNull(rOn)
        assertTrue(runningState)

        val rSs = DiscordRemoteController.executeCommand("!ss", cb)
        assertNotNull(rSs)
        assertTrue(rSs!!.includeScreenshot)
        assertTrue(rSs.description.contains("12x"))
        assertTrue(rSs.description.contains("2/2"))

        DiscordRemoteController.executeCommand("!mission temple", cb)
        assertEquals(MissionMode.SAVE_THE_TEMPLE, cfg.missionMode)

        DiscordRemoteController.executeCommand("!recruit manual", cb)
        assertTrue(cfg.autoRecruitFriends)
        assertEquals(RecruitMode.MANUAL, cfg.recruitMode)

        DiscordRemoteController.executeCommand("!target 90", cb)
        assertEquals(90, cfg.targetLevel)
        assertTrue(cfg.stopAtTargetLevel)

        DiscordRemoteController.executeCommand("!dim on", cb)
        assertTrue(dimState)

        DiscordRemoteController.executeCommand("!reconnect", cb)
        assertTrue(reconnected)

        DiscordRemoteController.executeCommand("!off", cb)
        assertFalse(runningState)

        DiscordRemoteController.executeCommand("!stop", cb)
        assertTrue(stopped)

        val formatted = DiscordNotifier.formatStatusDescription(cfg, cb.currentMetrics(), running = true)
        assertTrue(formatted.contains("Save the Temple"))
    }
}

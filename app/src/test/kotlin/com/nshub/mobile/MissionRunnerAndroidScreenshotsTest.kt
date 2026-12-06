package com.nshub.mobile

import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.CombatPreset
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.engine.MissionRunner
import com.nshub.mobile.engine.TapDispatcher
import com.nshub.mobile.updater.AppUpdater
import com.nshub.mobile.vision.AssetTemplateStore
import com.nshub.mobile.vision.BattleAnalyzer
import com.nshub.mobile.vision.MatchResult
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

class MissionRunnerAndroidScreenshotsTest {

    private fun loadImage(file: File): RgbFrame {
        val img = ImageIO.read(file)
        requireNotNull(img) { "Failed to read image: ${file.absolutePath}" }
        val w = img.width
        val h = img.height
        val argb = IntArray(w * h)
        img.getRGB(0, 0, w, h, argb, 0, w)
        return RgbFrame(w, h, argb)
    }

    private fun loadBundledTemplates(): AssetTemplateStore {
        val dir = File("src/main/assets/templates")
        assertTrue("Templates directory missing: ${dir.absolutePath}", dir.isDirectory)
        val raw = linkedMapOf<String, RgbFrame>()
        dir.listFiles { f -> f.extension.equals("png", ignoreCase = true) }
            .orEmpty()
            .forEach { file ->
                raw[file.nameWithoutExtension] = loadImage(file)
            }
        assertTrue("Expected at least 30 bundled templates, got ${raw.size}", raw.size >= 30)
        return AssetTemplateStore.fromRawMap(raw)
    }

    @Test
    fun stageViewportDetectsExactCentered5x3FlashStageWithBlackbars() {
        val vp = StageViewport.detect(1600, 746, DisplayAspectMode.AUTO_BLACKBAR_5_3)
        assertEquals(1243, vp.width)
        assertEquals(746, vp.height)
        assertEquals(178, vp.left)
        assertEquals(0, vp.top)

        val (cx, cy) = vp.canonicalToScreen(240f, 144f)
        assertEquals(799.5f, cx, 1.5f)
        assertEquals(373f, cy, 1.5f)

        // Portrait frame is explicitly flagged instead of blindly scanning garbage
        val portrait = StageViewport.detect(746, 1600, DisplayAspectMode.AUTO_BLACKBAR_5_3)
        assertTrue(portrait.isPortrait)
    }

    @Test
    fun missionRunnerDetectsVillageMissionRoomExplorationAndBattleOnRealAndroidScreenshots() {
        val sampleDir = File(
            "C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/scratch/android_samples",
        )
        if (!sampleDir.isDirectory) {
            // Skip external sample assertion on machines without local sample dir
            return
        }

        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        var nowMs = 10_000L
        val runner = MissionRunner(store, matcher) { nowMs }
        val cfgEdgar = BotConfig(
            missionMode = MissionMode.THE_LEGENDARY_WEAPON,
            combatPreset = CombatPreset.LV80_ALA_EDGAR,
            aspectMode = DisplayAspectMode.AUTO_BLACKBAR_5_3,
        )
        val taps = mutableListOf<Pair<Float, Float>>()
        val tapper = TapDispatcher { x, y ->
            taps.add(x to y)
            true
        }

        // 1. Village -> clicks Mission Room
        val villageFrame = loadImage(File(sampleDir, "WhatsApp Image 2026-12-06 at 12.32.50 PM.jpeg"))
        val roomFrame = loadImage(File(sampleDir, "WhatsApp Image 2026-12-06 at 12.32.51 PM.jpeg"))
        val exploreFrame = loadImage(File(sampleDir, "WhatsApp Image 2026-12-06 at 12.34.03 PM.jpeg"))
        val battleFrame = loadImage(File(sampleDir, "WhatsApp Image 2026-12-06 at 12.34.04 PM.jpeg"))

        val t0 = System.nanoTime()
        val rVillage = runner.step(villageFrame, cfgEdgar, tapper)
        assertEquals("open_mission_room", rVillage.action)
        assertTrue("Expected tap on Mission Room", rVillage.tapped)
        assertTrue("Mission Room screenX=${rVillage.tapScreenX}", rVillage.tapScreenX!! in 280f..520f)
        assertTrue("Mission Room screenY=${rVillage.tapScreenY}", rVillage.tapScreenY!! in 260f..360f)

        // 2. Mission Room -> clicks Grade A Mission scroll
        nowMs += 1_500L
        val rRoom = runner.step(roomFrame, cfgEdgar, tapper)
        assertEquals("open_grade_a", rRoom.action)
        assertTrue("Expected tap on Grade A scroll", rRoom.tapped)
        assertTrue("Grade A screenX=${rRoom.tapScreenX}", rRoom.tapScreenX!! in 800f..1250f)
        assertTrue("Grade A screenY=${rRoom.tapScreenY}", rRoom.tapScreenY!! in 310f..430f)

        // 3. Lv 78 Exploration -> walks to Toxic Village Chunin NPC (simulate mission started after 10s so phase resets)
        nowMs += 10_000L
        val rExplore = runner.step(exploreFrame, cfgEdgar, tapper)
        assertEquals("walk_npc_toxic_loc1", rExplore.action)
        assertTrue("Expected tap on Toxic Chunin NPC", rExplore.tapped)
        assertTrue("NPC screenX=${rExplore.tapScreenX}", rExplore.tapScreenX!! in 650f..900f)
        assertTrue("NPC screenY=${rExplore.tapScreenY}", rExplore.tapScreenY!! in 240f..440f)

        // 4. Lv 78 Battle Turn (Combat 1 under Level 80 ala Edgar) -> normal Attack
        nowMs += 1_500L
        val rBattleC1 = runner.step(battleFrame, cfgEdgar, tapper)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals("battle_attack", rBattleC1.action)
        assertTrue("Expected tap on Attack button", rBattleC1.tapped)
        assertTrue("Attack screenX=${rBattleC1.tapScreenX}", rBattleC1.tapScreenX!! in 730f..820f)
        assertTrue("Attack screenY=${rBattleC1.tapScreenY}", rBattleC1.tapScreenY!! in 460f..540f)
        assertTrue("4-frame scan must be ultra-fast (< 1500ms), took ${elapsedMs}ms", elapsedMs < 1500L)

        // 5. Verify BattleAnalyzer directly: HP/CP full, not Sage Mode, B1..B8 ready, Combat 3 casts B1!
        val vp = StageViewport.detect(battleFrame.width, battleFrame.height, DisplayAspectMode.AUTO_BLACKBAR_5_3)
        val canonBattle = vp.extractCanonicalFrame(battleFrame)
        val atkMatch = matcher.matchMultiScale(
            canonBattle.toGrayscale(),
            StageViewport.CANONICAL_W,
            StageViewport.CANONICAL_H,
            store.get("btn_attack"),
            0.68f,
            Roi(160, 140, 145, 100),
        )
        assertTrue("btn_attack must match on Android battle screenshot (score=${atkMatch.score})", atkMatch.matched)
        val snap = BattleAnalyzer.analyze(canonBattle, atkMatch)
        assertFalse("Should not misdetect normal bar as Sage Mode", snap.sageModeActive)
        assertNotNull("HP ratio should be detected", snap.hpRatio)
        assertNotNull("CP ratio should be detected", snap.cpRatio)
        assertTrue("HP ratio expected > 0.85, got ${snap.hpRatio}", (snap.hpRatio ?: 0f) > 0.85f)
        assertTrue("CP ratio expected > 0.85, got ${snap.cpRatio}", (snap.cpRatio ?: 0f) > 0.85f)
        assertEquals(SlotStatus.READY, snap.slots["B1"]?.status)
        assertEquals(SlotStatus.READY, snap.slots["B4"]?.status)

        val c3Decision = BattleAnalyzer.chooseAction(snap, cfgEdgar, battleNumber = 3, restrictionActive = false)
        assertEquals("cast_B1", c3Decision.actionId)

        val defaultDecision = BattleAnalyzer.chooseAction(
            snap,
            cfgEdgar.copy(combatPreset = CombatPreset.DEFAULT_FAST),
            battleNumber = 1,
            restrictionActive = false,
        )
        assertEquals("cast_B1", defaultDecision.actionId)

        // 6. Anti-stuck combat fallback: if tapping B1 twice still shows btn_attack, runner skips B1 -> casts B2!
        var tStuck = 100_000L
        val stuckRunner = MissionRunner(store, matcher) { tStuck }
        val cfgDefault = cfgEdgar.copy(combatPreset = CombatPreset.DEFAULT_FAST)
        val r1 = stuckRunner.step(battleFrame, cfgDefault, tapper)
        assertEquals("battle_cast_B1", r1.action)
        tStuck += 600L
        val r2 = stuckRunner.step(battleFrame, cfgDefault, tapper)
        assertEquals("battle_cast_B1", r2.action)
        tStuck += 600L
        val r3 = stuckRunner.step(battleFrame, cfgDefault, tapper)
        assertEquals("battle_cast_B2", r3.action)
    }

    @Test
    fun whiteTooltipAutoDismissDisabledSlotRejectedAndOcrSelectsOrBacksOutOfLastPage() {
        val tooltipFile = File(
            "C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/.user_uploaded/media_1796542127617_9e48af0a.jpg",
        )
        val scrollFile = File(
            "C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/.user_uploaded/media_1796542132046_eba0a3fd.jpg",
        )
        if (!tooltipFile.isFile || !scrollFile.isFile) return

        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val tapper = TapDispatcher { _, _ -> true }
        val cfg = BotConfig(
            missionMode = MissionMode.THE_LEGENDARY_WEAPON,
            combatPreset = CombatPreset.LV80_ALA_EDGAR,
            aspectMode = DisplayAspectMode.AUTO_BLACKBAR_5_3,
        )

        // 1. White jutsu description tooltip covering Attack -> immediately dismisses tooltip!
        val tooltipFrame = loadImage(tooltipFile)
        val vp1 = StageViewport.detectFromFrame(tooltipFrame, DisplayAspectMode.AUTO_BLACKBAR_5_3)
        val canonTooltip = vp1.extractCanonicalFrame(tooltipFrame)
        assertTrue("Expected white tooltip box detected", BattleAnalyzer.hasBlockingWhiteTooltip(canonTooltip))

        // Disabled low-CP greyscale B1 must NOT be classified as READY (while B5..B8 are READY!)
        val syntheticAtkAnchor = MatchResult("btn_attack", true, 0.9f, 220, 184, 19, 19)
        val snapLowCp = BattleAnalyzer.analyze(canonTooltip, syntheticAtkAnchor)
        assertTrue("Greyscale disabled B1 must not be READY", snapLowCp.slots["B1"]?.status != SlotStatus.READY)
        assertEquals(SlotStatus.READY, snapLowCp.slots["B5"]?.status)
        assertEquals(SlotStatus.READY, snapLowCp.slots["B8"]?.status)

        val tooltipRunner = MissionRunner(store, matcher) { 50_000L }
        val rDismiss = tooltipRunner.step(tooltipFrame, cfg, tapper)
        assertEquals("dismiss_tooltip", rDismiss.action)
        assertTrue(rDismiss.tapped)

        // 2. Grade A page 7/7 with "The Legendary Weapon" + "This is the last page."
        val scrollFrame = loadImage(scrollFile)
        val vp2 = StageViewport.detectFromFrame(scrollFrame, DisplayAspectMode.AUTO_BLACKBAR_5_3)
        assertFalse("Normal scroll must NOT trigger white tooltip detector", BattleAnalyzer.hasBlockingWhiteTooltip(vp2.extractCanonicalFrame(scrollFrame)))

        val fakeOcr = ScreenTextOcr { _, _, _ ->
            listOf(
                OcrLine("This is the last page.", 200f, 8f, 380f, 28f),
                OcrLine("Grade A Mission", 250f, 36f, 400f, 54f),
                OcrLine("The Legendary Weapon", 232f, 80f, 360f, 94f),
                OcrLine("7/7", 386f, 210f, 412f, 224f),
            )
        }

        // 2a. Target IS on Page 7/7 -> OCR selects Row 1 immediately!
        val ocrRunner = MissionRunner(store, matcher, ocr = fakeOcr) { 60_000L }
        val rSelect = ocrRunner.step(scrollFrame, cfg, tapper)
        assertEquals("select_mission_row", rSelect.action)
        assertTrue(rSelect.tapped)
        assertTrue("Expected tap on Row 1 Y (got ${rSelect.tapCanonicalY})", (rSelect.tapCanonicalY ?: 0f) in 70f..105f)

        // 2b. Target is NOT on Page 7/7 -> waits 1 render tick (never double-clicks Next!), then clicks Back!
        var tBack = 70_000L
        val ocrRunnerOther = MissionRunner(store, matcher, ocr = fakeOcr) { tBack }
        val rWait = ocrRunnerOther.step(scrollFrame, cfg.copy(missionMode = MissionMode.SAVE_THE_TEMPLE), tapper)
        assertEquals("wait_last_page_render", rWait.action)
        assertFalse(rWait.tapped)
        tBack += 150L
        val rBack = ocrRunnerOther.step(scrollFrame, cfg.copy(missionMode = MissionMode.SAVE_THE_TEMPLE), tapper)
        assertEquals("scroll_back_last_page", rBack.action)
        assertTrue(rBack.tapped)

        // 2c. 2-step Auto-Select Character on real Android Character Select screenshots
        val sampleDir = File(
            "C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/scratch/android_samples",
        )
        val charUnselected = File(sampleDir, "WhatsApp Image 2026-12-06 at 12.32.51 PM (2).jpeg")
        val charSelected = File(sampleDir, "WhatsApp Image 2026-12-06 at 12.32.51 PM (1).jpeg")
        if (charUnselected.isFile && charSelected.isFile) {
            val charOcr = ScreenTextOcr { _, _, _ -> listOf(OcrLine("Select Character", 90f, 20f, 210f, 42f)) }
            var tChar = 80_000L
            val charRunner = MissionRunner(store, matcher, ocr = charOcr) { tChar }
            val cfgStretch = cfg.copy(aspectMode = DisplayAspectMode.FULL_STRETCH)
            val rSlot = charRunner.step(loadImage(charUnselected), cfgStretch, tapper)
            assertEquals("select_character_slot1", rSlot.action)
            assertTrue(rSlot.tapped)
            tChar += 700L
            val rPlay = charRunner.step(loadImage(charSelected), cfgStretch, tapper)
            assertEquals("play_character", rPlay.action)
            assertTrue(rPlay.tapped)
        }

        // 2c. Custom mission fuzzy OCR works for ANY mission title
        val customLines = listOf(OcrLine("Another TP Scroll", 232f, 128f, 355f, 144f))
        assertNotNull(MissionOcrParser.findMatchingMissionLine(customLines, "another tp scroll"))
        assertTrue(MissionOcrParser.isLastPage(listOf(OcrLine("7/7", 386f, 210f, 412f, 224f))))

        // 3. In-app GitHub semver comparison
        assertTrue(AppUpdater.isNewerVersion("v1.0.2", "1.0.1"))
        assertTrue(AppUpdater.isNewerVersion("v1.1.0", "1.0.9"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.1", "1.0.1"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.0", "1.0.1"))
    }
}

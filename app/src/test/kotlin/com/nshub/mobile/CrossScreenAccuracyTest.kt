package com.nshub.mobile

import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.engine.HudXpReading
import com.nshub.mobile.engine.MissionRunner
import com.nshub.mobile.engine.RunnerEvent
import com.nshub.mobile.engine.TapDispatcher
import com.nshub.mobile.engine.XpProgressTracker
import com.nshub.mobile.vision.AssetTemplateStore
import com.nshub.mobile.vision.MissionOcrParser
import com.nshub.mobile.vision.NoOpScreenTextOcr
import com.nshub.mobile.vision.OcrLine
import com.nshub.mobile.vision.OutlinedTextPreprocessor
import com.nshub.mobile.vision.RgbFrame
import com.nshub.mobile.vision.ScreenTextOcr
import com.nshub.mobile.vision.StageViewport
import com.nshub.mobile.vision.TemplateMatcher
import com.nshub.mobile.vision.VillagePopupHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/**
 * Strict end-to-end accuracy & anti-false-positive regression suite covering all real-world Cloud VPS
 * and Android bugs reported by the user:
 * 1. Green checkmark separation: Victory / Mission Success / Mission Confirm NEVER trigger fake Level Up!
 * 2. Multi-frame HUD XP/Level consensus: HP/CP/SP/Floating HUD/noisy OCR NEVER cause fake Level Up or fake Auto-Stop!
 * 3. Auto-Select Character 2-step (Slot 1..6 + exact Play center) works in BOTH 5:3 Blackbar and Full Stretch
 *    and NEVER clicks green "Create" buttons!
 * 4. Grade A Mission Room & Village/Exploration strict thresholds prevent phantom clicks on missing missions!
 */
class CrossScreenAccuracyTest {

    private fun loadImage(file: File): RgbFrame {
        val img = ImageIO.read(file)
        requireNotNull(img) { "Failed to read image: ${file.absolutePath}" }
        val argb = IntArray(img.width * img.height)
        img.getRGB(0, 0, img.width, img.height, argb, 0, img.width)
        return RgbFrame(img.width, img.height, argb)
    }

    private fun loadBundledTemplates(): AssetTemplateStore {
        val dir = File("src/main/assets/templates")
        assertTrue(dir.isDirectory)
        val raw = linkedMapOf<String, RgbFrame>()
        dir.listFiles { f -> f.extension.equals("png", ignoreCase = true) }
            .orEmpty()
            .forEach { raw[it.nameWithoutExtension] = loadImage(it) }
        return AssetTemplateStore.fromRawMap(raw)
    }

    private fun blitScaled(canvas: IntArray, cw: Int, ch: Int, src: RgbFrame, ox: Int, oy: Int, scale: Float = 0.495f) {
        val sw = (src.width * scale).toInt().coerceAtLeast(4)
        val sh = (src.height * scale).toInt().coerceAtLeast(4)
        val resized = src.cropAndResize(0, 0, src.width, src.height, sw, sh)
        for (y in 0 until sh) {
            val dy = oy + y
            if (dy !in 0 until ch) continue
            for (x in 0 until sw) {
                val dx = ox + x
                if (dx !in 0 until cw) continue
                canvas[dy * cw + dx] = resized.pixel(x, y)
            }
        }
    }

    @Test
    fun greenCheckmarkPopupsNeverTriggerFakeLevelUpOrFakeMissionComplete() {
        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val cfg = BotConfig(
            aspectMode = DisplayAspectMode.FULL_STRETCH,
            missionMode = MissionMode.THE_LEGENDARY_WEAPON,
            targetLevel = 86,
            stopAtTargetLevel = true,
        )
        val tapper = TapDispatcher { _, _ -> true }

        val checkImg = loadImage(File("src/main/assets/templates/btn_mission_victory_ok.png"))
        val victoryBannerImg = loadImage(File("src/main/assets/templates/mission_victory_banner.png"))
        val successBannerImg = loadImage(File("src/main/assets/templates/mission_success_banner.png"))

        // 1. Battle Victory screen (dark parchment + Victory! banner + green checkmark)
        // MUST click victory_ok, MUST NOT emit LevelUp, MUST NOT increment runsCompleted!
        val victoryCanvas = IntArray(480 * 288) { 0xFF3E3024.toInt() }
        blitScaled(victoryCanvas, 480, 288, victoryBannerImg, 165, 36)
        blitScaled(victoryCanvas, 480, 288, checkImg, 224, 198)
        val victoryFrame = RgbFrame(480, 288, victoryCanvas)

        val r1 = MissionRunner(store, matcher) { 10_000L }
        val resVic = r1.step(victoryFrame, cfg, tapper)
        assertEquals("Victory popup must be victory_ok, NEVER level_up_ok!", "victory_ok", resVic.action)
        assertTrue(resVic.tapped)
        assertFalse("Victory popup MUST NEVER emit fake LevelUp!", resVic.events.any { it is RunnerEvent.LevelUp })
        assertEquals("Battle 1/2 Victory MUST NOT increment mission runsCompleted!", 0, r1.metrics(cfg).runsCompleted)

        // 2. Mission Success screen (parchment + Success! banner + green checkmark)
        // MUST click mission_success_ok, increment runsCompleted == 1, and MUST NOT emit fake LevelUp!
        val successCanvas = IntArray(480 * 288) { 0xFF423225.toInt() }
        blitScaled(successCanvas, 480, 288, successBannerImg, 165, 34)
        blitScaled(successCanvas, 480, 288, checkImg, 224, 204)
        val successFrame = RgbFrame(480, 288, successCanvas)

        val r2 = MissionRunner(store, matcher) { 20_000L }
        val resSuc = r2.step(successFrame, cfg, tapper)
        assertEquals("Mission Success popup must be mission_success_ok, NEVER level_up_ok!", "mission_success_ok", resSuc.action)
        assertTrue(resSuc.tapped)
        assertFalse("Mission Success MUST NEVER emit fake LevelUp!", resSuc.events.any { it is RunnerEvent.LevelUp })
        assertEquals(1, r2.metrics(cfg).runsCompleted)

        // 3. Mission Confirm OK dialog (brown scroll + green checkmark, NO Victory/Success/LevelUp banner!)
        // MUST click mission_confirm_ok, ZERO LevelUp, ZERO runsCompleted!
        val confirmCanvas = IntArray(480 * 288) { 0xFF5A4330.toInt() }
        blitScaled(confirmCanvas, 480, 288, checkImg, 224, 202)
        val confirmFrame = RgbFrame(480, 288, confirmCanvas)

        val confirmOcr = ScreenTextOcr { _, _, _ ->
            listOf(OcrLine("Grade A Mission", 190f, 40f, 310f, 56f))
        }
        val r3 = MissionRunner(store, matcher, ocr = confirmOcr) { 30_000L }
        val resConf = r3.step(confirmFrame, cfg, tapper)
        assertEquals("Mission Confirm modal must be mission_confirm_ok!", "mission_confirm_ok", resConf.action)
        assertTrue(resConf.tapped)
        assertFalse("Mission Confirm MUST NEVER emit fake LevelUp!", resConf.events.any { it is RunnerEvent.LevelUp })
        assertEquals("Mission Confirm MUST NOT count as completed run!", 0, r3.metrics(cfg).runsCompleted)
    }

    @Test
    fun hudXpParserAndConsensusRejectHpCpSpFloatingHudAndSingleFrameGlitches() {
        // 1. HP (3810/3810), CP (3630/3630), SP (0/1160) WITHOUT XP line -> MUST return null!
        val onlyHpCpSp = listOf(
            OcrLine("85", 24f, 4f, 38f, 14f),
            OcrLine("3810 / 3810", 70f, 17f, 118f, 22f),
            OcrLine("3630 / 3630", 70f, 24f, 118f, 28f),
            OcrLine("0 / 1160", 76f, 39f, 114f, 44f),
        )
        assertNull("HP/CP/SP without XP bar must NEVER be parsed as HUD XP!", MissionOcrParser.parseHudXpAndLevel(onlyHpCpSp))

        // 2. Floating HUD overlay text covering top-left corner -> MUST return null!
        val floatingHudNoise = listOf(
            OcrLine("NSHUB ON", 16f, 4f, 80f, 14f),
            OcrLine("88", 22f, 8f, 38f, 15f),
            OcrLine("Run 9 · Avg 58s", 16f, 28f, 110f, 36f),
        )
        assertNull("Floating HUD noise must NEVER produce a level reading!", MissionOcrParser.parseHudXpAndLevel(floatingHudNoise))

        // 3. Corrupted maxXp digit (8,543,017 misread as 9,999,999 -> off curve) -> MUST return null!
        val badCurveLines = listOf(
            OcrLine("85", 24f, 4f, 38f, 14f),
            OcrLine("5011484 / 9999999", 60f, 31f, 130f, 37f),
        )
        assertNull("Off-curve garbled maxXp must be discarded!", MissionOcrParser.parseHudXpAndLevel(badCurveLines))

        // 4. Multi-frame consensus: lock at Lv 85, then feed noisy Lv 86 / Lv 90 frames -> ZERO fake LevelUp & ZERO fake Auto-Stop!
        val tracker = XpProgressTracker()
        val lv85Max = XpProgressTracker.xpRequiredForLevel(85)
        val lv86Max = XpProgressTracker.xpRequiredForLevel(86)
        val lv90Max = XpProgressTracker.xpRequiredForLevel(90)

        assertFalse(tracker.recordHudReading(HudXpReading(85, 2_000_000L, lv85Max), 10_000L))
        assertTrue("Exact Lv 85 anchor locks immediately", tracker.isLevelConfirmed())
        assertEquals(85, tracker.currentLevelOrNull())

        // Glitch frame claiming Lv 90 (jump +5) -> rejected completely!
        assertFalse(tracker.recordHudReading(HudXpReading(90, 500_000L, lv90Max), 15_000L))
        assertEquals(85, tracker.currentLevelOrNull())
        assertFalse(tracker.snapshot(86, 76_840, 60.0, 1, 15_000L).reachedTargetLevel)

        // Two stray noisy Lv 86 frames interrupted by a real Lv 85 frame -> MUST NOT fire Level Up or TargetReached!
        assertFalse(tracker.recordHudReading(HudXpReading(86, 100_000L, lv86Max), 20_000L))
        assertFalse(tracker.recordHudReading(HudXpReading(86, 100_000L, lv86Max), 25_000L))
        assertEquals("Still Lv 85 before 3-frame consensus", 85, tracker.currentLevelOrNull())
        assertFalse("Must NOT trigger fake auto-stop at target 86!", tracker.snapshot(86, 76_840, 60.0, 2, 25_000L).reachedTargetLevel)

        // Real Lv 85 reading resets pending vote count cleanly
        assertFalse(tracker.recordHudReading(HudXpReading(85, 2_100_000L, lv85Max), 30_000L))
        assertFalse(tracker.recordHudReading(HudXpReading(86, 50_000L, lv86Max), 35_000L))
        assertEquals(85, tracker.currentLevelOrNull())

        // 3 consecutive real Lv 86 readings -> NOW confirms genuine Level Up & TargetReached!
        assertFalse(tracker.recordHudReading(HudXpReading(86, 50_000L, lv86Max), 40_000L))
        assertTrue(tracker.recordHudReading(HudXpReading(86, 50_000L, lv86Max), 45_000L))
        assertEquals(86, tracker.currentLevelOrNull())
        assertTrue(tracker.snapshot(86, 76_840, 60.0, 5, 45_000L).reachedTargetLevel)
    }

    @Test
    fun autoSelectCharacterWorksInBothAspectModesWithoutOcrAndNeverClicksCreate() {
        val sampleDir = File("C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/scratch/android_samples")
        val charUnselectedFile = File(sampleDir, "WhatsApp Image 2026-12-06 at 12.32.51 PM (2).jpeg")
        val charSelectedFile = File(sampleDir, "WhatsApp Image 2026-12-06 at 12.32.51 PM (1).jpeg")
        if (!charUnselectedFile.isFile || !charSelectedFile.isFile) return

        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val unselected = loadImage(charUnselectedFile)
        val selected = loadImage(charSelectedFile)

        for (mode in listOf(DisplayAspectMode.AUTO_BLACKBAR_5_3, DisplayAspectMode.FULL_STRETCH)) {
            val vp = StageViewport.detectFromFrame(unselected, mode)
            // 1. VillagePopupHandler MUST NOT mistake green "Create" buttons for a Daily Claim pill!
            assertNull(
                "VillagePopupHandler must NOT click green Create buttons in mode $mode",
                VillagePopupHandler.detectClaimOrSpinPill(vp.extractCanonicalFrame(unselected)),
            )
            assertNull(
                "VillagePopupHandler must NOT click green Create buttons on selected char in mode $mode",
                VillagePopupHandler.detectClaimOrSpinPill(vp.extractCanonicalFrame(selected)),
            )

            // 2. MissionRunner selects Slot 1 & then clicks dead-center on green Play button EVEN WITH NoOp OCR!
            var nowMs = 50_000L
            val runner = MissionRunner(store, matcher, ocr = NoOpScreenTextOcr) { nowMs }
            val cfg = BotConfig(aspectMode = mode, characterSlot = 1, autoClaimVillagePopups = true)
            val tapper = TapDispatcher { _, _ -> true }

            val rSlot = runner.step(unselected, cfg, tapper)
            assertEquals("Mode $mode must select Slot 1 via popup_select_character template", "select_character_slot1", rSlot.action)
            assertTrue(rSlot.tapped)
            // Slot 1 ("edgaar") sits at screenX ≈ 560..930, screenY ≈ 194..313 on 1600x746
            assertTrue("Mode $mode Slot 1 tapScreenX=${rSlot.tapScreenX} must land inside Slot 1 box (560..930)", rSlot.tapScreenX!! in 560f..930f)
            assertTrue("Mode $mode Slot 1 tapScreenY=${rSlot.tapScreenY} must land inside Slot 1 box (194..313)", rSlot.tapScreenY!! in 194f..313f)

            nowMs += 600L
            val rPlay = runner.step(selected, cfg, tapper)
            assertEquals("Mode $mode must tap green Play button", "play_character", rPlay.action)
            assertTrue(rPlay.tapped)
            // Green Play button sits at screenX ≈ 1170..1315, screenY ≈ 588..636 on 1600x746
            assertTrue("Mode $mode Play tapScreenX=${rPlay.tapScreenX} must land ON Play button (1165..1320)", rPlay.tapScreenX!! in 1165f..1320f)
            assertTrue("Mode $mode Play tapScreenY=${rPlay.tapScreenY} must land ON Play button (585..640)", rPlay.tapScreenY!! in 585f..640f)
        }
    }

    @Test
    fun gradeAMissionScannerRejectsAbsentMissionsAndStrictOcrPreventsFalseMatches() {
        // 1. Strict MissionOcrParser token matching prevents partial-word false hits on Grade A!
        val fakePageLines = listOf(
            OcrLine("Grade A Mission", 250f, 36f, 400f, 54f),
            OcrLine("Save the Village", 225f, 80f, 360f, 94f),
            OcrLine("Dark Village Patrol", 225f, 118f, 370f, 132f),
            OcrLine("edgaar (YOU)", 45f, 130f, 120f, 145f), // Left Ninja Team panel!
            OcrLine("Save the temple", 45f, 160f, 140f, 175f), // Left panel (must be ignored!)
            OcrLine("The Legendary Guard", 225f, 155f, 370f, 169f),
        )
        assertNull("Save the Village must NOT match Save the temple!", MissionOcrParser.findMatchingMissionLine(fakePageLines, "Save the temple"))
        assertNull("Dark Village Patrol must NOT match Rock Village!", MissionOcrParser.findMatchingMissionLine(fakePageLines, "Rock Village"))
        assertNull("The Legendary Guard must NOT match The Legendary Weapon!", MissionOcrParser.findMatchingMissionLine(fakePageLines, "The Legendary Weapon"))

        // 2. Real Grade A 7/7 screenshot (contains ONLY "The Legendary Weapon")
        val scrollFile = File("C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/.user_uploaded/media_1796542132046_eba0a3fd.jpg")
        if (!scrollFile.isFile) return

        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val scrollFrame = loadImage(scrollFile)
        val ocr7of7 = ScreenTextOcr { _, _, _ ->
            listOf(
                OcrLine("This is the last page.", 200f, 8f, 380f, 28f),
                OcrLine("Grade A Mission", 250f, 36f, 400f, 54f),
                OcrLine("The Legendary Weapon", 232f, 80f, 360f, 94f),
                OcrLine("7/7", 386f, 210f, 412f, 224f),
            )
        }

        // Absent missions MUST NEVER falsely click Row 1 or trigger Village / Explore / Level Up!
        for (absentMode in listOf(MissionMode.SAVE_THE_TEMPLE, MissionMode.FIERCE_CATS, MissionMode.ASSASSINS_PLOT)) {
            val runner = MissionRunner(store, matcher, ocr = ocr7of7) { 10_000L }
            val res = runner.step(scrollFrame, BotConfig(missionMode = absentMode), TapDispatcher { _, _ -> true })
            assertEquals("Absent mission $absentMode on 7/7 must wait_last_page_render, NOT false-match!", "wait_last_page_render", res.action)
            assertFalse(res.tapped)
            assertTrue("Must emit ZERO events", res.events.isEmpty())
        }
    }

    @Test
    fun lv78LegendaryWeaponClicksRow1EvenWhenCloudVpsOcrOnlySeesLastPageBanner() {
        // 1. Unique Reward XP fallback matches Row 1 even when title text is completely missed
        val onlyXpLines = listOf(
            OcrLine("This is the last page.", 200f, 8f, 380f, 28f),
            OcrLine("XP 76840", 268f, 92f, 326f, 104f),
        )
        val xpHit = MissionOcrParser.findMatchingMissionLine(onlyXpLines, "The Legendary Weapon", expectedRewardXp = 76840)
        assertNotNull("Expected unique XP 76840 fallback to locate Row 1", xpHit)
        assertTrue("Expected tap Y right on Row 1 title bar (72..94), got ${xpHit!!.centerY}", xpHit.centerY in 72f..94f)

        val scrollFile = File("C:/Users/koman/.gemini/antigravity/brain/6200784d-bf42-48dc-ae50-5545bbb31ebd/.user_uploaded/media_1796542132046_eba0a3fd.jpg")
        if (!scrollFile.isFile) return

        val store = loadBundledTemplates()
        val matcher = TemplateMatcher()
        val scrollFrame = loadImage(scrollFile)

        // 2. OutlinedTextPreprocessor turns white-outlined "The Legendary Weapon" into crisp black text on white,
        // while keeping empty Row 2 light-grey parchment pure white (zero background noise!)
        val vp53 = StageViewport.detectFromFrame(scrollFrame, DisplayAspectMode.AUTO_BLACKBAR_5_3)
        val canon53 = vp53.extractCanonicalFrame(scrollFrame)
        val row1Crop = canon53.cropAndResize(230, 74, 150, 18, 150, 18)
        val row1Bin = OutlinedTextPreprocessor.convertWhiteOutlinedToBlackOnWhite(row1Crop.argb, row1Crop.width, row1Crop.height)
        val row1BlackFrac = row1Bin.count { (it and 0xFF) == 0 }.toFloat() / row1Bin.size.toFloat()
        assertTrue("Row 1 white-outlined title must yield crisp black text pixels (got $row1BlackFrac)", row1BlackFrac in 0.03f..0.45f)

        val row2Crop = canon53.cropAndResize(230, 126, 150, 18, 150, 18)
        val row2Bin = OutlinedTextPreprocessor.convertWhiteOutlinedToBlackOnWhite(row2Crop.argb, row2Crop.width, row2Crop.height)
        val row2BlackFrac = row2Bin.count { (it and 0xFF) == 0 }.toFloat() / row2Bin.size.toFloat()
        assertTrue("Empty Row 2 parchment must stay clean white (blackFrac=$row2BlackFrac)", row2BlackFrac < 0.02f)

        // 3. Worst-case Cloud VPS OCR: ONLY reads "This is the last page." (misses BOTH title AND XP 76840!)
        // In BOTH AUTO_BLACKBAR_5_3 and FULL_STRETCH, Lv 78 MUST click Row 1 immediately (NEVER back out!)
        val onlyLastPageOcr = ScreenTextOcr { _, _, _ ->
            listOf(OcrLine("This is the last page.", 200f, 8f, 380f, 28f))
        }
        for (mode in listOf(DisplayAspectMode.AUTO_BLACKBAR_5_3, DisplayAspectMode.FULL_STRETCH)) {
            val runner = MissionRunner(store, matcher, ocr = onlyLastPageOcr) { 10_000L }
            val vp = StageViewport.detectFromFrame(scrollFrame, mode)
            assertTrue("Mode $mode must detect single Row 1 on Grade A 7/7", runner.hasSingleMissionRowOnLastPage(vp.extractCanonicalFrame(scrollFrame)))

            val res = runner.step(
                scrollFrame,
                BotConfig(missionMode = MissionMode.THE_LEGENDARY_WEAPON, aspectMode = mode),
                TapDispatcher { _, _ -> true },
            )
            assertEquals("Mode $mode Lv78 must click select_mission_row on 7/7 even if OCR only saw 'This is the last page.'!", "select_mission_row", res.action)
            assertTrue(res.tapped)
            assertTrue("Mode $mode tapCanonicalY=${res.tapCanonicalY} must land on Row 1 (74..96)", res.tapCanonicalY!! in 74f..96f)
        }
    }
}

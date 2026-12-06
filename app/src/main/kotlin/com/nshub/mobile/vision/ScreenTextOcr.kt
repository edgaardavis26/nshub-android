package com.nshub.mobile.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.nshub.mobile.config.MissionGrade
import com.nshub.mobile.engine.HudXpReading
import java.util.concurrent.TimeUnit

/**
 * Recognized text line with bounding box in canonical 480x288 stage coordinates.
 */
data class OcrLine(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

data class OcrRecoveryAction(
    val kind: String,
    val label: String,
    val tapX: Float,
    val tapY: Float,
)

fun interface ScreenTextOcr {
    fun recognizeLines(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
    ): List<OcrLine>

    /**
     * Specialized OCR pass for Ninja Saga white-outlined text on colored bars (Mission Scroll titles,
     * `7/7` page counters, and HUD XP `cur / max`), converting bright white pixels adjacent to dark
     * outlines into crisp solid black text on pure white background before ML Kit recognition.
     */
    fun recognizeOutlinedTextLines(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
    ): List<OcrLine> = recognizeLines(fullScreen, viewport, canonicalRoi)
}

object NoOpScreenTextOcr : ScreenTextOcr {
    override fun recognizeLines(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
    ): List<OcrLine> = emptyList()
}

/**
 * Pure-Kotlin pixel preprocessor ported from PC `bot/mission_ocr.py` (`preprocess_outlined_title_crop`).
 * Turns Ninja Saga's white-outlined letters on brown/grey/green bars into crisp solid black text
 * on a pure white background while leaving empty light-grey parchment pure white (zero background noise!).
 */
object OutlinedTextPreprocessor {
    fun convertWhiteOutlinedToBlackOnWhite(
        srcArgb: IntArray,
        width: Int,
        height: Int,
    ): IntArray {
        val total = width * height
        val isWhite = BooleanArray(total)
        val isDark = BooleanArray(total)
        for (i in 0 until total) {
            val px = srcArgb[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val mx = maxOf(r, maxOf(g, b))
            val mn = minOf(r, minOf(g, b))
            if (mx >= 176 && (mx - mn) <= 58) {
                isWhite[i] = true
            }
            if (mx <= 105) {
                isDark[i] = true
            }
        }

        // Only turn a white pixel black if a dark black outline pixel sits within 3px (ignores empty grey parchment!)
        val out = IntArray(total) { 0xFFFFFFFF.toInt() }
        val radius = 3
        for (y in 0 until height) {
            val row = y * width
            val y0 = (y - radius).coerceAtLeast(0)
            val y1 = (y + radius).coerceAtMost(height - 1)
            for (x in 0 until width) {
                if (!isWhite[row + x]) continue
                val x0 = (x - radius).coerceAtLeast(0)
                val x1 = (x + radius).coerceAtMost(width - 1)
                var nearOutline = false
                var ny = y0
                while (ny <= y1 && !nearOutline) {
                    val nRow = ny * width
                    var nx = x0
                    while (nx <= x1) {
                        if (isDark[nRow + nx]) {
                            nearOutline = true
                            break
                        }
                        nx++
                    }
                    ny++
                }
                if (nearOutline) {
                    out[row + x] = 0xFF000000.toInt()
                }
            }
        }
        return out
    }
}

/**
 * Offline on-device Google ML Kit OCR for reading Ninja Saga mission titles, page counters,
 * HUD Level/XP bars, Team 0/2..2/2 badges, Friend card names/levels, Boss names, and
 * Disconnect/Login recovery dialogs at full capture clarity.
 */
class MlKitScreenTextOcr : ScreenTextOcr {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    override fun recognizeLines(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
    ): List<OcrLine> = runMlKit(fullScreen, viewport, canonicalRoi, preprocessWhiteOutlined = false)

    override fun recognizeOutlinedTextLines(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
    ): List<OcrLine> {
        val raw = runMlKit(fullScreen, viewport, canonicalRoi, preprocessWhiteOutlined = false)
        val outlined = runMlKit(fullScreen, viewport, canonicalRoi, preprocessWhiteOutlined = true)
        if (raw.isEmpty()) return outlined
        if (outlined.isEmpty()) return raw
        return raw + outlined
    }

    private fun runMlKit(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
        preprocessWhiteOutlined: Boolean,
    ): List<OcrLine> {
        val (sx0f, sy0f) = viewport.canonicalToScreen(canonicalRoi.x.toFloat(), canonicalRoi.y.toFloat())
        val (sx1f, sy1f) = viewport.canonicalToScreen(
            (canonicalRoi.x + canonicalRoi.w).toFloat(),
            (canonicalRoi.y + canonicalRoi.h).toFloat(),
        )
        val sx0 = sx0f.toInt().coerceIn(0, fullScreen.width - 2)
        val sy0 = sy0f.toInt().coerceIn(0, fullScreen.height - 2)
        val cw = (sx1f.toInt() - sx0).coerceIn(16, fullScreen.width - sx0)
        val ch = (sy1f.toInt() - sy0).coerceIn(16, fullScreen.height - sy0)

        val pixels = IntArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(fullScreen.argb, (sy0 + y) * fullScreen.width + sx0, pixels, y * cw, cw)
        }
        val basePixels = if (preprocessWhiteOutlined) {
            OutlinedTextPreprocessor.convertWhiteOutlinedToBlackOnWhite(pixels, cw, ch)
        } else {
            pixels
        }
        val rawBmp = Bitmap.createBitmap(basePixels, cw, ch, Bitmap.Config.ARGB_8888)
        // Always upscale <=600px crops by 2x-3x so 8px Cloud VPS font glyphs become crisp 18-24px for ML Kit!
        val scaleFactor = when {
            ch < 85 || cw < 200 -> 3
            ch < 420 || cw < 620 -> 2
            else -> 1
        }
        val scaledBmp = if (scaleFactor > 1) {
            Bitmap.createScaledBitmap(rawBmp, cw * scaleFactor, ch * scaleFactor, true).also {
                rawBmp.recycle()
            }
        } else {
            rawBmp
        }
        val pad = if (preprocessWhiteOutlined) 12 else 0
        val bmp = if (pad > 0) {
            Bitmap.createBitmap(scaledBmp.width + pad * 2, scaledBmp.height + pad * 2, Bitmap.Config.ARGB_8888).also { padded ->
                val canvas = Canvas(padded)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(scaledBmp, pad.toFloat(), pad.toFloat(), null)
                scaledBmp.recycle()
            }
        } else {
            scaledBmp
        }
        val contentW = (bmp.width - pad * 2).coerceAtLeast(1).toFloat()
        val contentH = (bmp.height - pad * 2).coerceAtLeast(1).toFloat()
        return try {
            val image = InputImage.fromBitmap(bmp, 0)
            val result = Tasks.await(recognizer.process(image), 900L, TimeUnit.MILLISECONDS)
            val out = mutableListOf<OcrLine>()
            val scaleX = canonicalRoi.w.toFloat() / contentW
            val scaleY = canonicalRoi.h.toFloat() / contentH
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val txt = line.text.trim()
                    if (txt.isEmpty()) continue
                    out.add(
                        OcrLine(
                            text = txt,
                            left = canonicalRoi.x + (box.left - pad) * scaleX,
                            top = canonicalRoi.y + (box.top - pad) * scaleY,
                            right = canonicalRoi.x + (box.right - pad) * scaleX,
                            bottom = canonicalRoi.y + (box.bottom - pad) * scaleY,
                        ),
                    )
                }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        } finally {
            bmp.recycle()
        }
    }

    fun close() {
        try {
            recognizer.close()
        } catch (_: Throwable) {
        }
    }
}

/**
 * Font-agnostic fuzzy parser for Ninja Saga mission titles, HUD Level/XP, Team counter,
 * Friend cards, Boss enemy names, and Disconnect/Reconnect popups.
 */
object MissionOcrParser {
    private val NON_ALNUM = Regex("[^a-z0-9\\s]")
    private val SPACES = Regex("\\s+")
    private val PAGE_RATIO = Regex("\\b(\\d{1,2})\\s*/\\s*(\\d{1,2})\\b")
    private val TEAM_RATIO = Regex("\\b([0-2])\\s*/\\s*([1-4])\\b")
    private val XP_RATIO = Regex("(\\d[\\d,.\\s]{0,11}?)\\s*[/|\\\\]\\s*(\\d[\\d,.\\s]{2,11})")
    private val LEVEL_TAG = Regex("(?:lv\\.?|level)\\s*(\\d{1,3})", RegexOption.IGNORE_CASE)
    private val PURE_LEVEL = Regex("^(\\d{1,3})$")
    private val NON_DIGITS = Regex("\\D")
    private val STOP_WORDS = setOf("the", "of", "in", "on", "to", "a", "an", "from", "for", "mission", "grade")

    private val DISCONNECT_KEYWORDS = listOf(
        "connection",
        "disconnect",
        "reconnect",
        "server error",
        "session expired",
        "timed out",
        "timeout",
        "logged in",
        "another location",
        "login failed",
        "network error",
        "unable to connect",
        "server busy",
        "maintenance",
        "reload",
        "please login",
    )

    private val LOGIN_BUTTON_LABELS = listOf(
        "reconnect",
        "retry",
        "reload",
        "play now",
        "start game",
        "enter game",
        "login",
        "ok",
        "confirm",
    )

    fun normalize(raw: String): String = raw
        .lowercase()
        .replace('\'', ' ')
        .replace('’', ' ')
        .replace(NON_ALNUM, " ")
        .replace(SPACES, " ")
        .trim()

    fun findMatchingMissionLine(
        lines: List<OcrLine>,
        targetTitle: String,
        expectedRewardXp: Int = 0,
    ): OcrLine? {
        val normTarget = normalize(targetTitle)
        if (normTarget.length < 3) return null
        val targetTokens = normTarget.split(" ").filter { it.length >= 2 }
        val keyTokens = targetTokens.filter { it.length >= 3 && it !in STOP_WORDS }.ifEmpty { targetTokens }
        if (keyTokens.isEmpty()) return null

        var bestLine: OcrLine? = null
        var bestScore = 0f

        for (line in lines) {
            // Strictly inside the right-hand Mission Scroll panel (never match left "Your Ninja Team" panel!)
            if (line.centerY < 48f || line.centerY > 205f) continue
            if (line.left < 175f || line.centerX < 205f) continue
            val normLine = normalize(line.text)
            if (normLine.length < 4) continue
            if (normLine.contains("last page") ||
                normLine.contains("grade a") ||
                normLine.contains("grade b") ||
                normLine.contains("grade c") ||
                normLine.contains("grade s") ||
                normLine.contains("recruit") ||
                normLine.contains("friend list") ||
                normLine.contains("ninja team")
            ) {
                continue
            }

            if (normLine == normTarget ||
                (normLine.contains(normTarget) && normTarget.length >= 6) ||
                (normTarget.contains(normLine) && normLine.length >= normTarget.length * 0.80)
            ) {
                return line
            }

            val lineTokens = normLine.split(" ").filter { it.length >= 2 }
            if (lineTokens.isEmpty()) continue
            var matchedKeys = 0
            for (kt in keyTokens) {
                val hit = lineTokens.any { lt ->
                    lt == kt ||
                        (kt.length >= 4 && lt.contains(kt)) ||
                        (kt.length >= 4 && tokenSimilarity(lt, kt) >= 0.78f)
                }
                if (hit) matchedKeys++
            }
            val ratio = matchedKeys.toFloat() / keyTokens.size.toFloat()
            // Strict token consensus: 100% required for 1-2 key words (e.g. "Save Temple", "Rock Village"),
            // >= 80% for 3+ key words (e.g. "Fierce Cats Gone Wild")!
            val minRatio = if (keyTokens.size <= 2) 1.0f else 0.80f
            if (ratio >= minRatio && ratio > bestScore) {
                bestScore = ratio
                bestLine = line
            }
        }
        if (bestLine != null) return bestLine

        // Secondary exact-reward fallback: every built-in Ninja Saga mission has a 100% unique XP reward
        // (e.g. "XP 76840" right below "The Legendary Weapon", "XP 40290" below "Save the temple!").
        // If blurry white-on-brown title text failed OCR, matching the crisp green XP reward clicks the exact row!
        if (expectedRewardXp >= 5000) {
            val xpStr = expectedRewardXp.toString()
            for (line in lines) {
                if (line.centerY < 68f || line.centerY > 212f) continue
                if (line.left < 180f) continue
                val digits = NON_DIGITS.replace(
                    line.text.replace('O', '0').replace('o', '0').replace('S', '5').replace('I', '1').replace('l', '1'),
                    "",
                )
                if (digits.contains(xpStr)) {
                    // Tap cleanly on the brown mission title bar directly above the XP reward line
                    val rowY = (line.centerY - 12f).coerceIn(72f, 196f)
                    return OcrLine(
                        text = "$targetTitle (XP $xpStr)",
                        left = 235f,
                        top = rowY - 8f,
                        right = 385f,
                        bottom = rowY + 8f,
                    )
                }
            }
        }
        return null
    }

    /**
     * Parses page ratio `cur/total` (e.g. `6/7` or `7/7`) from OCR lines.
     */
    fun parsePageRatio(lines: List<OcrLine>): Pair<Int, Int>? =
        findPageRatioLine(lines)?.let { it.first to it.second }

    /**
     * Returns `(cur, total, line)` for the scroll page indicator (e.g. `7/7`), or null.
     */
    fun findPageRatioLine(lines: List<OcrLine>): Triple<Int, Int, OcrLine>? {
        for (line in lines) {
            val m = PAGE_RATIO.find(line.text) ?: continue
            val cur = m.groupValues[1].toIntOrNull() ?: continue
            val total = m.groupValues[2].toIntOrNull() ?: continue
            if (cur in 1..30 && total in 2..30 && cur <= total) {
                return Triple(cur, total, line)
            }
        }
        return null
    }

    /**
     * Locates the target Grade scroll (`Grade S/A/B/C Mission`) via OCR inside the Mission Room right panel
     * (`y >= 68`, strictly below open-scroll headers) so blurry/scaled Cloud VPS frames NEVER get stuck!
     */
    fun findGradeScrollTapTarget(lines: List<OcrLine>, targetGrade: MissionGrade): Pair<Float, Float>? {
        if (targetGrade == MissionGrade.NONE || lines.isEmpty()) return null
        val gradeIndexMap = mapOf(
            MissionGrade.GRADE_S to 0,
            MissionGrade.GRADE_A to 1,
            MissionGrade.GRADE_B to 2,
            MissionGrade.GRADE_C to 3,
        )
        val targetIdx = gradeIndexMap[targetGrade] ?: return null

        val hits = mutableListOf<Triple<MissionGrade, OcrLine, Boolean>>()
        for (line in lines) {
            if (line.centerX < 200f || line.centerY !in 68f..262f) continue
            val n = normalize(line.text)
            val hasMissionWord = n.contains("mission") || n.contains("misslon")
            val grade = when {
                Regex("\\bgrade\\s+s\\b").containsMatchIn(n) -> MissionGrade.GRADE_S
                Regex("\\bgrade\\s+a\\b").containsMatchIn(n) -> MissionGrade.GRADE_A
                Regex("\\bgrade\\s+b\\b").containsMatchIn(n) -> MissionGrade.GRADE_B
                Regex("\\bgrade\\s+c\\b").containsMatchIn(n) -> MissionGrade.GRADE_C
                else -> null
            } ?: continue
            hits.add(Triple(grade, line, hasMissionWord))
        }
        if (hits.isEmpty()) return null
        // Require either explicit "Mission" word OR >= 2 Grade rows stacked so random text cannot false-match
        val distinctGrades = hits.map { it.first }.distinct().size
        if (distinctGrades < 2 && hits.none { it.third }) return null

        val direct = hits.firstOrNull { it.first == targetGrade }
        if (direct != null) {
            return direct.second.centerX.coerceIn(250f, 395f) to direct.second.centerY.coerceIn(82f, 250f)
        }
        val anchor = hits.first()
        val anchorIdx = gradeIndexMap[anchor.first] ?: return null
        val computedY = (anchor.second.centerY + (targetIdx - anchorIdx) * 45.5f).coerceIn(82f, 250f)
        return anchor.second.centerX.coerceIn(250f, 395f) to computedY
    }

    /**
     * Detects when Mission Room accidentally landed on the `Special` tab (showing `Story` + `Special` tabs
     * without `Grade S/A/B/C Mission` scrolls) and returns the exact tap point on the `Story` tab!
     */
    fun findStoryTabToRecoverFromSpecial(lines: List<OcrLine>): Pair<Float, Float>? {
        if (lines.isEmpty()) return null
        val storyLine = lines.firstOrNull { line ->
            val n = normalize(line.text)
            (n == "story" || n.startsWith("story ")) && line.centerY in 18f..66f && line.centerX in 185f..325f
        } ?: return null
        val hasAnyGradeScroll = lines.any { line ->
            if (line.centerY < 66f) return@any false
            val n = normalize(line.text)
            Regex("\\bgrade\\s+[sabc]\\b").containsMatchIn(n)
        }
        if (hasAnyGradeScroll) return null
        val joined = lines.joinToString(" ") { normalize(it.text) }
        val looksLikeSpecialTab = joined.contains("special") ||
            joined.contains("daily") ||
            joined.contains("tp") ||
            joined.contains("exam") ||
            joined.contains("ninja team")
        if (!looksLikeSpecialTab) return null
        return storyLine.centerX.coerceIn(210f, 310f) to storyLine.centerY.coerceIn(26f, 56f)
    }

    /**
     * Identifies an open Mission Scroll's grade header (`Grade S/A/B/C Mission`) in the upper scroll band (`y < 68`).
     */
    fun detectOpenScrollGradeFromOcr(lines: List<OcrLine>): MissionGrade {
        for (line in lines) {
            if (line.centerX < 195f || line.centerY !in 14f..68f) continue
            val n = normalize(line.text)
            when {
                Regex("\\bgrade\\s+s\\b").containsMatchIn(n) -> return MissionGrade.GRADE_S
                Regex("\\bgrade\\s+a\\b").containsMatchIn(n) -> return MissionGrade.GRADE_A
                Regex("\\bgrade\\s+b\\b").containsMatchIn(n) -> return MissionGrade.GRADE_B
                Regex("\\bgrade\\s+c\\b").containsMatchIn(n) -> return MissionGrade.GRADE_C
            }
        }
        return MissionGrade.NONE
    }

    /**
     * Returns true ONLY when OCR on the Mission Detail / Confirm modal clearly proves it is the WRONG mission
     * (e.g., Lv 44 "Request from the Rock Village" opened while targeting Lv 78 "The Legendary Weapon")!
     * Never rejects when OCR is empty, blurry, or matches the target mission.
     */
    fun isWrongMissionConfirmModal(
        lines: List<OcrLine>,
        targetTitle: String,
        expectedLevel: Int = 0,
        expectedRewardXp: Int = 0,
    ): Boolean {
        if (lines.isEmpty() || targetTitle.isBlank()) return false
        if (findMatchingMissionLine(lines, targetTitle, expectedRewardXp) != null) return false

        val normTarget = normalize(targetTitle)
        val joined = lines.joinToString(" ") { normalize(it.text) }
        if (normTarget.length >= 6 && joined.contains(normTarget)) return false
        if (expectedRewardXp >= 5000) {
            val digits = NON_DIGITS.replace(lines.joinToString(" ") { it.text }, "")
            if (digits.contains(expectedRewardXp.toString())) return false
        }

        // 1. Explicit Level mismatch inside the confirm scroll (e.g. "Lv 44" when expecting Lv 78!)
        if (expectedLevel > 0) {
            for (line in lines) {
                if (line.centerX < 165f || line.centerY !in 30f..185f) continue
                val m = LEVEL_TAG.find(line.text) ?: continue
                val seenLv = m.groupValues[1].toIntOrNull() ?: continue
                if (seenLv == expectedLevel) return false
                if (seenLv in 1..100 && kotlin.math.abs(seenLv - expectedLevel) >= 3) {
                    return true
                }
            }
        }

        // 2. Known conflicting mission title clearly visible on the confirm scroll
        val knownOtherTitles = listOf(
            "rock village",
            "blacksmith",
            "fierce cats",
            "assassins plot",
            "save the temple",
            "legendary weapon",
        )
        for (other in knownOtherTitles) {
            if (!normTarget.contains(other) && joined.contains(other)) {
                return true
            }
        }
        return false
    }

    /**
     * Verifies OCR lines on the right/center Mission Detail modal look genuinely like a Mission Confirm
     * dialog (never Battle Victory, Mission Success, Level Up, or Select Character!).
     */
    fun looksLikeMissionConfirmModal(lines: List<OcrLine>, targetTitle: String): Boolean {
        if (lines.isEmpty()) return false
        val joined = lines.joinToString(" ") { normalize(it.text) }
        if (joined.contains("victory") ||
            joined.contains("success") ||
            joined.contains("level up") ||
            joined.contains("next level") ||
            joined.contains("select character")
        ) {
            return false
        }
        if (targetTitle.isNotBlank() && findMatchingMissionLine(lines, targetTitle) != null) {
            return true
        }
        return joined.contains("requirement") ||
            joined.contains("reward") ||
            joined.contains("objective") ||
            joined.contains("accept") ||
            joined.contains("grade a") ||
            joined.contains("grade b") ||
            joined.contains("grade c") ||
            joined.contains("grade s") ||
            (joined.contains("xp") && (joined.contains("gold") || joined.contains("lv") || joined.contains("level")))
    }

    /**
     * Detects Ninja Saga's 3-button Village Battle/Mission submenu popup
     * (`Mission Room` / `Challenge Friends` / `Live PvP`) via OCR and returns the `Mission Room` button center!
     */
    fun findMissionRoomSubmenuButton(lines: List<OcrLine>): Pair<Float, Float>? {
        if (lines.isEmpty()) return null
        val mrLine = lines.firstOrNull { line ->
            val n = normalize(line.text)
            n.contains("mission room") && line.centerX in 150f..340f && line.centerY in 65f..150f
        } ?: return null
        val hasSiblingOption = lines.any { line ->
            val n = normalize(line.text)
            n.contains("challenge") || n.contains("live pvp") || n.contains("pvp")
        }
        if (!hasSiblingOption) return null
        return mrLine.centerX.coerceIn(170f, 320f) to mrLine.centerY.coerceIn(72f, 145f)
    }

    /**
     * Returns true if OCR detected `"This is the last page."` OR page counter `X/X` (e.g. `7/7`).
     */
    fun isLastPage(lines: List<OcrLine>): Boolean {
        for (line in lines) {
            val norm = normalize(line.text)
            if (norm.contains("last page")) return true
        }
        val ratio = parsePageRatio(lines)
        return ratio != null && ratio.first >= ratio.second
    }

    /**
     * Returns true if OCR detected the Ninja Saga "Select Character" screen banner.
     */
    fun isSelectCharacterScreen(lines: List<OcrLine>): Boolean =
        lines.any { line ->
            val n = normalize(line.text)
            n.contains("select character") || (n.contains("select") && n.contains("char"))
        }

    /**
     * Parses Ninja Saga top-left HUD Level & XP bar (`Lv 84`, `5011484 / 7807145`).
     * Hardened against HP (`3810/3810`), CP (`3630/3630`), SP (`0/1160`), and Floating HUD noise:
     * - NEVER trusts an isolated standalone number without a valid XP ratio `cur / max`.
     * - REJECTS `cur >= max` (HP/CP are full at `cur == max`, whereas XP resets on level-up!).
     * - Strictly prefers the XP vertical band (`y in 27..39`) and verifies `maxXp` against the XP curve!
     */
    fun parseHudXpAndLevel(lines: List<OcrLine>): HudXpReading? {
        if (lines.isEmpty()) return null
        var parsedLevel: Int? = null
        var bestCurXp: Long? = null
        var bestMaxXp: Long? = null
        var bestInXpBand = false

        for (line in lines) {
            val raw = line.text.trim()
            if (raw.isEmpty()) continue

            // Ignore anything coming from our own Floating HUD overlay text
            val normLow = raw.lowercase()
            if (normLow.contains("nshub") || normLow.contains("run") || normLow.contains("avg") || normLow.contains("ms")) {
                continue
            }

            // 1. Check yellow Lv badge (upper-left corner x < 46, y < 18) or explicit "Lv XX"
            val lvTag = LEVEL_TAG.find(raw)
            if (lvTag != null) {
                val lv = lvTag.groupValues[1].toIntOrNull()
                if (lv != null && lv in 1..100) parsedLevel = lv
            } else if (line.centerX < 46f && line.centerY < 18f) {
                val num = PURE_LEVEL.find(raw.replace("O", "0").replace("o", "0"))?.groupValues?.get(1)?.toIntOrNull()
                if (num != null && num in 1..100) parsedLevel = num
            }

            // 2. Check XP ratio `cur / max` inside the XP bar vertical band (y ≈ 28..38 in 480x288)
            val cleaned = raw
                .replace('O', '0')
                .replace('o', '0')
                .replace('S', '5')
                .replace('s', '5')
                .replace('I', '1')
                .replace('l', '1')
            val m = XP_RATIO.find(cleaned)
            if (m != null) {
                val left = NON_DIGITS.replace(m.groupValues[1], "")
                val right = NON_DIGITS.replace(m.groupValues[2], "")
                val cur = left.toLongOrNull()
                val mx = right.toLongOrNull()
                // Reject HP/CP full bars (`cur == max`) and tiny SP bars (`y >= 39` or `cur == 0 && mx <= 2500`)!
                if (cur != null && mx != null && mx >= 100L && cur < mx) {
                    val inXpBand = line.centerY in 27f..38.5f
                    if (!inXpBand && line.centerY < 26.5f) continue // HP / CP rows sit above y=26.5
                    if (!inXpBand && line.centerY > 40.5f) continue // Below SP row
                    if (cur == 0L && mx <= 3000L && line.centerY > 36.5f) continue // SP bar `0 / 1160`

                    val prevBest = bestMaxXp ?: 0L
                    if ((inXpBand && !bestInXpBand) || (inXpBand == bestInXpBand && mx > prevBest)) {
                        bestCurXp = cur
                        bestMaxXp = mx
                        bestInXpBand = inXpBand
                    }
                }
            }
        }

        // Strict anti-noise rule: NEVER return a bare standalone level guess without a verified XP bar!
        if (bestMaxXp == null || bestCurXp == null) return null

        // Cross-check maxXp against the verified Ninja Saga XP curve (±1.5%)
        val inferred = com.nshub.mobile.engine.XpProgressTracker.inferLevelFromMaxXp(bestMaxXp)
        if (inferred == null) return null

        // If the small yellow Lv badge disagrees with exact maxXp curve, trust exact maxXp (not blurry 6px badge!)
        val finalLevel = if (parsedLevel != null && parsedLevel == inferred) parsedLevel else inferred
        return HudXpReading(level = finalLevel, currentXp = bestCurXp, maxXp = bestMaxXp)
    }

    /**
     * Parses Ninja Saga top HUD `Team 0/2`, `Team 1/2`, `Team 2/2` badge.
     */
    fun parseTeamCount(lines: List<OcrLine>): Pair<Int, Int>? {
        for (line in lines) {
            val cleaned = line.text
                .replace('O', '0')
                .replace('o', '0')
                .replace('I', '1')
                .replace('l', '1')
                .replace('Z', '2')
            val m = TEAM_RATIO.find(cleaned) ?: continue
            val cur = m.groupValues[1].toIntOrNull() ?: continue
            val max = m.groupValues[2].toIntOrNull() ?: continue
            if (cur in 0..max && max in 1..4) {
                return cur to max
            }
        }
        return null
    }

    /**
     * Parses a friend's level (`Lv 84`, `Lv.46`) from OCR lines above a Recruit card button.
     */
    fun parseFriendLevel(lines: List<OcrLine>): Int? {
        for (line in lines) {
            val m = LEVEL_TAG.find(line.text) ?: continue
            val lv = m.groupValues[1].toIntOrNull()
            if (lv != null && lv in 1..100) return lv
        }
        return null
    }

    /**
     * Checks whether any OCR line on a friend card matches one of the configured manual friend names.
     */
    fun matchFriendName(lines: List<OcrLine>, desiredNames: List<String>): String? {
        if (desiredNames.isEmpty() || lines.isEmpty()) return null
        for (desired in desiredNames) {
            val normTarget = normalize(desired).replace(" ", "")
            if (normTarget.length < 2) continue
            for (line in lines) {
                val normLine = normalize(line.text).replace(" ", "")
                if (normLine.length < 2) continue
                if (normLine.contains(normTarget) || normTarget.contains(normLine) && normLine.length >= 3) {
                    return desired
                }
                if (tokenSimilarity(normLine, normTarget) >= 0.72f) {
                    return desired
                }
            }
        }
        return null
    }

    /**
     * Detects Ninja Saga recruit limit / already-in-team popup text via OCR.
     * Returns `(isRecruitPopup, isMaxFriends)`.
     */
    fun detectRecruitErrorPopup(lines: List<OcrLine>): Pair<Boolean, Boolean> {
        var isPopup = false
        var isMax = false
        for (line in lines) {
            val n = normalize(line.text)
            if (n.contains("more than 2") || n.contains("max friend") || n.contains("party is full")) {
                isPopup = true
                isMax = true
            } else if (n.contains("cannot recruit") || n.contains("in team with") || n.contains("already in")) {
                isPopup = true
            }
        }
        return isPopup to isMax
    }

    /**
     * Detects disconnect / session expired / login / Play Now screens and returns the best tap target.
     */
    fun detectDisconnectOrLoginAction(lines: List<OcrLine>): OcrRecoveryAction? {
        if (lines.isEmpty()) return null
        val joined = lines.joinToString(" ") { normalize(it.text) }
        val hasDisconnectSignal = DISCONNECT_KEYWORDS.any { joined.contains(it) }
        val playNowLine = lines.firstOrNull { line ->
            val n = normalize(line.text)
            n == "play now" || n == "start game" || n == "enter game" || n == "reconnect" || n == "retry"
        }

        if (playNowLine != null) {
            return OcrRecoveryAction(
                kind = "ocr_reconnect_play",
                label = "Auto-Reconnect (${playNowLine.text.take(18)})",
                tapX = playNowLine.centerX.coerceIn(20f, 460f),
                tapY = playNowLine.centerY.coerceIn(20f, 268f),
            )
        }

        if (!hasDisconnectSignal) return null

        // Look for an explicit OK / Retry / Reconnect / Login button line inside the modal
        for (btnLabel in LOGIN_BUTTON_LABELS) {
            val hit = lines.firstOrNull { line ->
                val n = normalize(line.text)
                n == btnLabel || (btnLabel.length >= 4 && n.contains(btnLabel))
            }
            if (hit != null) {
                return OcrRecoveryAction(
                    kind = "ocr_disconnect_ok",
                    label = "Reconnect: ${hit.text.take(18)}",
                    tapX = hit.centerX.coerceIn(20f, 460f),
                    tapY = hit.centerY.coerceIn(20f, 268f),
                )
            }
        }

        // Standard Ninja Saga center modal green OK button fallback
        return OcrRecoveryAction(
            kind = "ocr_disconnect_center_ok",
            label = "Reconnect Popup OK",
            tapX = 240f,
            tapY = 178f,
        )
    }

    /**
     * Parses Ninja Saga's white "Level Up!" popup (`Level Up!`, scroll badge `85`, `Next level: XP 8543017`).
     * Returns `(newLevel, nextLevelXp)` if the Level Up screen is present, or null otherwise.
     */
    fun parseLevelUpScreen(lines: List<OcrLine>): Pair<Int?, Long?>? {
        if (lines.isEmpty()) return null
        val isLevelUp = lines.any { line ->
            val n = normalize(line.text)
            n.contains("level up") || n.contains("next level")
        }
        if (!isLevelUp) return null

        var newLevel: Int? = null
        var nextXp: Long? = null
        val nextXpRegex = Regex("(?:xp|next\\s*level[^\\d]*)\\s*([\\d,.\\s]{3,12})", RegexOption.IGNORE_CASE)

        for (line in lines) {
            val raw = line.text.trim()
            val norm = normalize(raw)
            // Level badge sits inside the left scroll (x ≈ 100..210, y ≈ 100..165)
            val cleaned = raw.replace('O', '0').replace('o', '0').replace('S', '5')
            if (line.centerX in 80f..225f && line.centerY in 85f..185f) {
                val lv = PURE_LEVEL.find(cleaned)?.groupValues?.get(1)?.toIntOrNull()
                if (lv != null && lv in 2..100) newLevel = lv
            }
            // "Next level: XP 8543017"
            if (norm.contains("xp") || norm.contains("next level")) {
                val m = nextXpRegex.find(cleaned)
                val digits = m?.groupValues?.get(1)?.let { NON_DIGITS.replace(it, "") }
                val parsedXp = digits?.toLongOrNull()
                if (parsedXp != null && parsedXp >= 500L) {
                    nextXp = parsedXp
                }
            }
        }
        return newLevel to nextXp
    }

    /**
     * Checks if OCR text indicates a Boss / Jounin / Leader enemy name.
     */
    fun isBossEnemyName(raw: String): Boolean {
        val n = normalize(raw)
        return n.contains("jounin") ||
            n.contains("jonin") ||
            n.contains("boss") ||
            n.contains("leader") ||
            n.contains("chief") ||
            n.contains("king") ||
            n.contains("lord") ||
            n.contains("master") ||
            n.contains("kage")
    }

    private fun tokenSimilarity(a: String, b: String): Float {
        if (a == b) return 1f
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1f
        val dist = levenshtein(a, b)
        return (1f - dist.toFloat() / maxLen.toFloat()).coerceAtLeast(0f)
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }
}

package com.nshub.mobile.vision

import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.ChargeCombatScope
import com.nshub.mobile.config.CombatPreset
import com.nshub.mobile.config.EnemyTargetPriority
import com.nshub.mobile.engine.CombatScriptEngine
import com.nshub.mobile.engine.ParsedCombatScript
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class SlotStatus { READY, COOLDOWN, EMPTY }

data class BattleSlot(
    val id: String,
    val centerX: Float,
    val centerY: Float,
    val status: SlotStatus,
    val satMean: Float,
    val valMean: Float,
)

data class BattleDecision(
    val actionId: String,
    val label: String,
    val tapX: Float,
    val tapY: Float,
)

data class DetectedEnemy(
    val index: Int,
    val barLeft: Int,
    val barTop: Int,
    val barWidth: Int,
    val barHeight: Int,
    val hpRatio: Float,
    val tapX: Float,
    val tapY: Float,
    val name: String = "",
    val isBoss: Boolean = false,
) {
    fun nameOcrRoi(): Roi {
        val x0 = (barLeft - 14).coerceIn(230, StageViewport.CANONICAL_W - 24)
        val y0 = (barTop - 16).coerceIn(24, StageViewport.CANONICAL_H - 20)
        val w = (barWidth + 28).coerceAtMost(StageViewport.CANONICAL_W - x0)
        val h = 17.coerceAtMost(StageViewport.CANONICAL_H - y0)
        return Roi(x0, y0, w, h)
    }
}

data class BattleSnapshot(
    val attackCenterX: Float,
    val attackCenterY: Float,
    val chargeCenterX: Float,
    val chargeCenterY: Float,
    val sageToggleX: Float,
    val sageToggleY: Float,
    val sageModeActive: Boolean,
    val hpRatio: Float?,
    val cpRatio: Float?,
    val slots: Map<String, BattleSlot>,
    val talentSlots: Map<String, BattleSlot> = emptyMap(),
    val enemies: List<DetectedEnemy> = emptyList(),
)

/**
 * Structural Ninja Saga battle HUD analyzer in fast canonical 480x288 space:
 * - Basic 8-slot bar (B1..B8) + Talent 8-slot ring (T1..T8) + Sage Mode detection
 * - Player HP/CP ratio reader & multi-enemy HP bar / torso detector (1..3 enemies)
 * - Smart Boss Jounin / Lowest-HP / Highest-HP targeting + per-wave Charge & Finisher logic
 */
object BattleAnalyzer {

    // Verified on real Android battle screenshots scaled to 480x288 (center of btn_attack ≈ (230, 193.5))
    private val BASIC_SLOT_OFFSETS: List<Pair<String, Float>> = listOf(
        "B1" to -112f,
        "B2" to -84.5f,
        "B3" to -57f,
        "B4" to -29.5f,
        "B5" to 56f,
        "B6" to 83.5f,
        "B7" to 111f,
        "B8" to 138.5f,
    )

    // Verified from Ninja Saga 960x576 Talent ring offsets scaled 0.5x to canonical 480x288
    private val TALENT_RING_OFFSETS: List<Triple<String, Float, Float>> = listOf(
        Triple("T1", -0.25f, -133.5f),
        Triple("T2", 27.75f, -133.5f),
        Triple("T3", -23.75f, -110.0f),
        Triple("T4", 51.25f, -110.0f),
        Triple("T5", -23.75f, -82.0f),
        Triple("T6", 51.25f, -82.0f),
        Triple("T7", -0.25f, -58.5f),
        Triple("T8", 28.25f, -58.5f),
    )

    private const val SLOT_DY = 18.5f
    private const val CHARGE_DY = 28f
    private const val SAGE_TOGGLE_DX = 164f

    fun analyze(frame: RgbFrame, attackMatch: MatchResult): BattleSnapshot {
        val ax = attackMatch.centerX
        val ay = attackMatch.centerY
        val chargeX = ax
        val chargeY = ay + CHARGE_DY
        val sageX = ax + SAGE_TOGGLE_DX
        val sageY = ay + SLOT_DY

        val slots = linkedMapOf<String, BattleSlot>()
        var emptyGreyCount = 0
        for ((id, dx) in BASIC_SLOT_OFFSETS) {
            val cx = (ax + dx).coerceIn(8f, (frame.width - 9).toFloat())
            val cy = (ay + SLOT_DY).coerceIn(8f, (frame.height - 9).toFloat())
            val slot = classifySlot(frame, id, cx, cy)
            if (slot.status == SlotStatus.EMPTY) emptyGreyCount++
            slots[id] = slot
        }

        val talents = linkedMapOf<String, BattleSlot>()
        for ((id, dx, dy) in TALENT_RING_OFFSETS) {
            val cx = (ax + dx).coerceIn(8f, (frame.width - 9).toFloat())
            val cy = (ay + dy).coerceIn(8f, (frame.height - 9).toFloat())
            talents[id] = classifySlot(frame, id, cx, cy)
        }

        val sageModeActive = emptyGreyCount >= 6 &&
            (slots["B5"]?.status == SlotStatus.EMPTY) &&
            (slots["B6"]?.status == SlotStatus.EMPTY) &&
            (slots["B7"]?.status == SlotStatus.EMPTY) &&
            (slots["B8"]?.status == SlotStatus.EMPTY)

        val (hpRatio, cpRatio) = measureHpCpRatios(frame)
        val enemies = detectBattleEnemies(frame, ax, ay)

        return BattleSnapshot(
            attackCenterX = ax,
            attackCenterY = ay,
            chargeCenterX = chargeX,
            chargeCenterY = chargeY,
            sageToggleX = sageX,
            sageToggleY = sageY,
            sageModeActive = sageModeActive,
            hpRatio = hpRatio,
            cpRatio = cpRatio,
            slots = slots,
            talentSlots = talents,
            enemies = enemies,
        )
    }

    private fun classifySlot(frame: RgbFrame, id: String, cx: Float, cy: Float): BattleSlot {
        val stats = samplePatchHsv(frame, cx.roundToInt(), cy.roundToInt(), 6)
        val status = when {
            // Empty grey metal slot (flat low saturation + low contrast)
            stats.satMean < 24f && stats.colorFrac < 0.08f && stats.valStd < 28f -> SlotStatus.EMPTY
            // Ready jutsu/talent MUST be bright AND colorful (disabled/low-CP slots turn greyscale)
            stats.valMean >= 115f && (stats.satMean >= 32f || stats.colorFrac >= 0.14f) -> SlotStatus.READY
            else -> SlotStatus.COOLDOWN
        }
        return BattleSlot(id, cx, cy, status, stats.satMean, stats.valMean)
    }

    /**
     * Detects 1..3 active enemy HP bars in the right battle zone of canonical 480x288 space.
     * In Ninja Saga, the red HP bar sits directly BELOW the enemy's sprite & name, so the safe
     * clickable torso target is centered above the HP bar (`barTop - 24px`).
     */
    fun detectBattleEnemies(
        frame: RgbFrame,
        attackCenterX: Float = 230f,
        attackCenterY: Float = 193.5f,
        maxEnemies: Int = 3,
    ): List<DetectedEnemy> {
        val w = frame.width
        val h = frame.height
        val x0 = max(275, (attackCenterX + 50f).roundToInt()).coerceIn(0, w - 2)
        val x1 = (w - 8).coerceIn(x0 + 1, w - 1)
        val y0 = 46.coerceIn(0, h - 2)
        val y1 = min(202, (attackCenterY + 5f).roundToInt()).coerceIn(y0 + 1, h - 1)
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1
        if (rw < 30 || rh < 24) return emptyList()

        val redMask = BooleanArray(rw * rh)
        val darkMask = BooleanArray(rw * rh)
        for (ry in 0 until rh) {
            val fy = y0 + ry
            val rowOff = ry * rw
            for (rx in 0 until rw) {
                val px = frame.pixel(x0 + rx, fy)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r >= 125 && g <= 68 && b <= 68 && (r - g) >= 78 && (r - b) >= 78) {
                    redMask[rowOff + rx] = true
                }
                if (r <= 62 && g <= 62 && b <= 62) {
                    darkMask[rowOff + rx] = true
                }
            }
        }

        val hits = mutableListOf<DetectedEnemy>()
        val suppressPad = 18

        for (iter in 0 until maxEnemies * 4) {
            if (hits.size >= maxEnemies) break
            var bestBandY = -1
            var bestRedCount = 0
            for (ry in 0 until max(1, rh - 3)) {
                var cnt = 0
                for (dy in 0 until min(3, rh - ry)) {
                    val off = (ry + dy) * rw
                    for (rx in 0 until rw) {
                        if (redMask[off + rx]) cnt++
                    }
                }
                if (cnt > bestRedCount) {
                    bestRedCount = cnt
                    bestBandY = ry
                }
            }
            if (bestBandY < 0 || bestRedCount < 14) break

            val bandHasRed = BooleanArray(rw)
            for (rx in 0 until rw) {
                for (dy in 0 until min(3, rh - bestBandY)) {
                    if (redMask[(bestBandY + dy) * rw + rx]) {
                        bandHasRed[rx] = true
                        break
                    }
                }
            }
            // Pick the longest contiguous horizontal red run (with <= 2px gap) so isolated red sword blades don't merge!
            var bestRunL = -1
            var bestRunR = -1
            var curL = -1
            var curR = -1
            var redGap = 0
            for (rx in 0 until rw) {
                if (bandHasRed[rx]) {
                    if (curL < 0) curL = rx
                    curR = rx
                    redGap = 0
                    if ((curR - curL) > (bestRunR - bestRunL)) {
                        bestRunL = curL
                        bestRunR = curR
                    }
                } else if (curL >= 0) {
                    redGap++
                    if (redGap > 2) {
                        curL = -1
                        curR = -1
                        redGap = 0
                    }
                }
            }
            if (bestRunL < 0 || bestRunR < bestRunL) break
            val leftX = bestRunL
            val rightRedX = bestRunR
            val filledSpan = rightRedX - leftX + 1

            // Expand vertically to find true HP bar thickness
            val rowThresh = max(4, (filledSpan * 2) / 5)
            var barTop = bestBandY
            while (barTop > 0) {
                var c = 0
                val off = (barTop - 1) * rw
                for (rx in leftX..rightRedX) if (redMask[off + rx]) c++
                if (c >= rowThresh) barTop-- else break
            }
            var barBot = min(rh - 1, bestBandY + 2)
            while (barBot + 1 < rh) {
                var c = 0
                val off = (barBot + 1) * rw
                for (rx in leftX..rightRedX) if (redMask[off + rx]) c++
                if (c >= rowThresh) barBot++ else break
            }
            val barH = barBot - barTop + 1

            // Measure rectangular fill solidity inside [barTop..barBot, leftX..rightRedX] (rejects diagonal blades!)
            var rectRedCount = 0
            for (ry in barTop..barBot) {
                val off = ry * rw
                for (rx in leftX..rightRedX) if (redMask[off + rx]) rectRedCount++
            }
            val rectFill = rectRedCount.toFloat() / max(1, filledSpan * barH).toFloat()

            // Measure full bar track (red filled + dark empty remainder to the right)
            val maxScanX = min(rw - 1, leftX + 86)
            var maxTrackSpan = filledSpan
            var gap = 0
            for (rx in leftX..maxScanX) {
                var isTrack = bandHasRed[rx]
                if (!isTrack) {
                    var darkRows = 0
                    for (ry in barTop..barBot) {
                        if (darkMask[ry * rw + rx]) darkRows++
                    }
                    if (darkRows >= max(1, (barH + 1) / 2)) isTrack = true
                }
                if (isTrack) {
                    maxTrackSpan = rx - leftX + 1
                    gap = 0
                } else {
                    gap++
                    if (gap > 2) break
                }
            }

            // Suppress vertical neighborhood so we don't double-detect the same enemy HP bar
            val supTop = max(0, barTop - suppressPad)
            val supBot = min(rh - 1, barBot + suppressPad)
            for (ry in supTop..supBot) {
                val off = ry * rw
                for (rx in max(0, leftX - 8)..min(rw - 1, leftX + maxTrackSpan + 8)) redMask[off + rx] = false
            }

            // Strict geometric validation for genuine Ninja Saga HP bars (thin horizontal solid bar, >= 28px total track)
            if (filledSpan < 8 ||
                filledSpan > 96 ||
                maxTrackSpan < 28 ||
                barH !in 2..6 ||
                rectFill < 0.62f ||
                (maxTrackSpan.toFloat() / max(1, barH)) < 5.0f
            ) {
                continue
            }

            val totalW = max(filledSpan, max(maxTrackSpan, 46))
            val hpRatio = (filledSpan.toFloat() / totalW.toFloat()).coerceIn(0.01f, 1f)
            val absX = x0 + leftX
            val absY = y0 + barTop
            val tapX = (absX + totalW * 0.5f).coerceIn(285f, (w - 18).toFloat())
            // Enemy sprite body sits directly ABOVE its name & HP bar
            val tapY = (absY - 24f).coerceIn(48f, min(182f, attackCenterY - 12f))

            hits.add(
                DetectedEnemy(
                    index = 0,
                    barLeft = absX,
                    barTop = absY,
                    barWidth = totalW,
                    barHeight = barH,
                    hpRatio = hpRatio,
                    tapX = tapX,
                    tapY = tapY,
                ),
            )
        }

        return hits
            .sortedWith(compareBy<DetectedEnemy> { it.barTop }.thenBy { it.barLeft })
            .mapIndexed { idx, e -> e.copy(index = idx + 1) }
    }

    /**
     * Picks the optimal enemy to focus based on user's [EnemyTargetPriority], battle wave,
     * OCR boss identification, and HP ratios. Returns null if targeting is OFF or <= 1 enemy.
     */
    fun chooseTargetEnemy(
        enemies: List<DetectedEnemy>,
        priority: EnemyTargetPriority,
        battleNumber: Int,
    ): DetectedEnemy? {
        if (priority == EnemyTargetPriority.OFF || enemies.size <= 1) return null

        val namedBoss = enemies.firstOrNull { it.isBoss || MissionOcrParser.isBossEnemyName(it.name) }
        return when (priority) {
            EnemyTargetPriority.BOSS_FIRST -> {
                namedBoss ?: enemies.maxWithOrNull(
                    compareBy<DetectedEnemy> { it.barWidth }
                        .thenBy { it.hpRatio }
                        .thenByDescending { -it.barTop },
                )
            }
            EnemyTargetPriority.LOWEST_HP -> {
                enemies.minWithOrNull(compareBy<DetectedEnemy> { it.hpRatio }.thenBy { it.index })
            }
            EnemyTargetPriority.HIGHEST_HP -> {
                enemies.maxWithOrNull(compareBy<DetectedEnemy> { it.hpRatio }.thenBy { it.barWidth })
            }
            EnemyTargetPriority.AUTO_SMART -> {
                if (battleNumber >= 3) {
                    // Combat 3+ (Boss wave, e.g. Lv 78 Toxic Village Jounin):
                    // Focus Boss first from Turn 1! Once only minions remain, focus wounded lowest-HP minion.
                    if (namedBoss != null) {
                        namedBoss
                    } else if (enemies.size >= 3) {
                        enemies.maxWithOrNull(
                            compareBy<DetectedEnemy> { it.barWidth }
                                .thenBy { it.hpRatio }
                                .thenBy { -it.barTop },
                        )
                    } else {
                        val minE = enemies.minWithOrNull(compareBy<DetectedEnemy> { it.hpRatio }.thenBy { it.index })
                        val maxHp = enemies.maxOf { it.hpRatio }
                        if (minE != null && (maxHp - minE.hpRatio >= 0.10f || minE.hpRatio <= 0.75f)) minE else null
                    }
                } else {
                    // Combat 1 & 2 minions: skip redundant targeting tap when all minions are still full HP;
                    // as soon as one minion is wounded, focus lowest HP to finish it off and save enemy turns!
                    val minE = enemies.minWithOrNull(compareBy<DetectedEnemy> { it.hpRatio }.thenBy { it.index })
                    val maxHp = enemies.maxOf { it.hpRatio }
                    if (minE != null && (maxHp - minE.hpRatio >= 0.10f || minE.hpRatio <= 0.75f)) minE else null
                }
            }
            EnemyTargetPriority.OFF -> null
        }
    }

    /**
     * Detects a giant white Ninja Saga jutsu description tooltip box (e.g. from tapping a disabled/cooldown
     * jutsu on touchscreen) that covers the Attack/Charge/Jutsu buttons in canonical 480x288 space.
     * Explicitly EXCLUDES full-width white "Level Up!" popups (which are bright white in the upper half too!).
     */
    fun hasBlockingWhiteTooltip(frame: RgbFrame): Boolean {
        // Guard: "Level Up!" popup has >35% pure white across the upper band (y=45..118),
        // whereas a battle jutsu tooltip sits strictly in the lower half over dark battle sky/ground.
        if (measureWhiteFraction(frame, 80, 45, 400, 118) >= 0.22f) {
            return false
        }

        val x0 = 95.coerceIn(0, frame.width - 1)
        val x1 = 385.coerceIn(x0, frame.width - 1)
        val y0 = 145.coerceIn(0, frame.height - 1)
        val y1 = 268.coerceIn(y0, frame.height - 1)
        var pureWhite = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r > 245 && g > 245 && b > 245) {
                    pureWhite++
                }
                x += 2
            }
            y += 2
        }
        return pureWhite >= 1250
    }

    /**
     * Returns true when the frame looks like Ninja Saga's full-width white "Level Up!" banner
     * (bright white across both upper & lower central regions).
     */
    fun looksLikeWhiteLevelUpBanner(frame: RgbFrame): Boolean {
        val upper = measureWhiteFraction(frame, 60, 46, 420, 128)
        val lower = measureWhiteFraction(frame, 60, 138, 420, 224)
        return upper >= 0.26f && lower >= 0.35f
    }

    /**
     * Pure-color circular Green Checkmark OK detector (works at ANY resolution — phone or low-res Cloud VPS!).
     * Locates Ninja Saga's circular green check button (Level Up!, Mission Success, Victory, Confirm)
     * inside lower/right popup region (`x = 120..474, y = 130..272`).
     */
    fun detectGreenCheckCircle(
        frame: RgbFrame,
        xMin: Int = 120,
        yMin: Int = 130,
        xMax: Int = 474,
        yMax: Int = 272,
    ): Pair<Float, Float>? {
        val x0 = xMin.coerceIn(10, frame.width - 12)
        val x1 = xMax.coerceIn(x0 + 1, frame.width - 11)
        val y0 = yMin.coerceIn(10, frame.height - 12)
        val y1 = yMax.coerceIn(y0 + 1, frame.height - 11)

        var bestScore = 0f
        var bestX = -1f
        var bestY = -1f
        val half = 12 // 25x25 sampling window matches 24..38px green checkmark circles across scales

        var cy = y0 + half
        while (cy <= y1 - half) {
            var cx = x0 + half
            while (cx <= x1 - half) {
                var greenCnt = 0
                var whiteCnt = 0
                var total = 0
                for (dy in -half..half step 2) {
                    for (dx in -half..half step 2) {
                        if (dx * dx + dy * dy > half * half) continue
                        val px = frame.pixel(cx + dx, cy + dy)
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        if (g >= 95 && (g - r) >= 38 && (g - b) >= 38) {
                            greenCnt++
                        } else if (r >= 210 && g >= 210 && b >= 210) {
                            whiteCnt++
                        }
                        total++
                    }
                }
                val greenFrac = greenCnt.toFloat() / max(1, total).toFloat()
                val whiteFrac = whiteCnt.toFloat() / max(1, total).toFloat()
                if (greenFrac >= 0.42f && whiteFrac in 0.08f..0.46f) {
                    val score = greenFrac + whiteFrac * 0.8f
                    if (score > bestScore) {
                        bestScore = score
                        bestX = cx.toFloat()
                        bestY = cy.toFloat()
                    }
                }
                cx += 4
            }
            cy += 4
        }
        return if (bestX > 0f) bestX to bestY else null
    }

    private fun measureWhiteFraction(frame: RgbFrame, xMin: Int, yMin: Int, xMax: Int, yMax: Int): Float {
        val x0 = xMin.coerceIn(0, frame.width - 1)
        val x1 = xMax.coerceIn(x0, frame.width - 1)
        val y0 = yMin.coerceIn(0, frame.height - 1)
        val y1 = yMax.coerceIn(y0, frame.height - 1)
        var white = 0
        var total = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r > 240 && g > 240 && b > 240) white++
                total++
                x += 4
            }
            y += 4
        }
        return if (total > 0) white.toFloat() / total.toFloat() else 0f
    }

    /**
     * Verifies a candidate `btn_recruit` match actually has Ninja Saga's vivid orange button background.
     */
    fun isOrangeRecruitButton(frame: RgbFrame, match: MatchResult): Boolean {
        val x0 = match.x.coerceIn(0, frame.width - 1)
        val x1 = (match.x + match.width - 1).coerceIn(x0, frame.width - 1)
        val y0 = match.y.coerceIn(0, frame.height - 1)
        val y1 = (match.y + match.height - 1).coerceIn(y0, frame.height - 1)
        var orangePx = 0
        var total = 0
        for (y in y0..y1) {
            for (x in x0..x1) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r >= 175 && g in 50..165 && b <= 65 && (r - b) >= 120) orangePx++
                total++
            }
        }
        return total > 0 && (orangePx.toFloat() / total.toFloat()) >= 0.25f
    }

    /**
     * Detects Ninja Saga's circular red 'X' modal close button in upper-right modal area (480x288).
     * Used by Anti-Stuck Watchdog & Auto-Reconnect to dismiss Daily Login / Kage's Gift / Announcement modals.
     */
    fun detectRedModalCloseX(frame: RgbFrame): Pair<Float, Float>? {
        val x0 = 250.coerceIn(0, frame.width - 1)
        val x1 = 468.coerceIn(x0, frame.width - 1)
        val y0 = 6.coerceIn(0, frame.height - 1)
        val y1 = 138.coerceIn(y0, frame.height - 1)
        var bestScore = 0f
        var bestX = -1f
        var bestY = -1f

        // Slide a 16x16 circle-X detector over the upper-right modal region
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
                        val px = frame.pixel(cx + dx, cy + dy)
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        if (r >= 150 && g <= 85 && b <= 85 && (r - g) >= 85) redCnt++
                        else if (r >= 205 && g >= 205 && b >= 205) whiteCnt++
                        total++
                    }
                }
                val redFrac = redCnt.toFloat() / max(1, total)
                val whiteFrac = whiteCnt.toFloat() / max(1, total)
                if (redFrac >= 0.36f && whiteFrac in 0.08f..0.42f) {
                    val score = redFrac + whiteFrac
                    if (score > bestScore) {
                        bestScore = score
                        bestX = cx.toFloat()
                        bestY = cy.toFloat()
                    }
                }
                cx += 4
            }
            cy += 4
        }
        return if (bestX > 0f) bestX to bestY else null
    }

    /**
     * Computes a compact 16x10 grayscale frame signature (<0.05ms) for Watchdog freeze detection.
     */
    fun computeFrameSignature(frame: RgbFrame): IntArray {
        val cols = 16
        val rows = 10
        val sig = IntArray(cols * rows)
        val stepX = max(1, frame.width / cols)
        val stepY = max(1, frame.height / rows)
        var idx = 0
        for (r in 0 until rows) {
            val y = (r * stepY + stepY / 2).coerceIn(0, frame.height - 1)
            for (c in 0 until cols) {
                val x = (c * stepX + stepX / 2).coerceIn(0, frame.width - 1)
                val px = frame.pixel(x, y)
                val lum = (((px ushr 16) and 0xFF) * 77 + ((px ushr 8) and 0xFF) * 150 + (px and 0xFF) * 29) ushr 8
                sig[idx++] = lum
            }
        }
        return sig
    }

    fun signatureDiff(a: IntArray, b: IntArray): Float {
        if (a.size != b.size || a.isEmpty()) return 255f
        var sum = 0L
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum.toFloat() / a.size.toFloat()
    }

    @Volatile
    private var cachedScriptHash: Int = 0

    @Volatile
    private var cachedParsedScript: ParsedCombatScript? = null

    fun chooseAction(
        snapshot: BattleSnapshot,
        config: BotConfig,
        battleNumber: Int,
        restrictionActive: Boolean,
        blockedSlots: Set<String> = emptySet(),
        targetedEnemyHpRatio: Float? = null,
        turnNumber: Int = 1,
        enemyName: String = "",
    ): BattleDecision {
        if (snapshot.sageModeActive) {
            return BattleDecision(
                actionId = "exit_sage_mode",
                label = "Keluar Sage Mode",
                tapX = snapshot.sageToggleX,
                tapY = snapshot.sageToggleY,
            )
        }

        if (config.combatPreset == CombatPreset.MARKDOWN_SCRIPT) {
            val raw = config.combatScriptText
            val hash = raw.hashCode()
            val parsed = if (cachedScriptHash == hash && cachedParsedScript != null) {
                cachedParsedScript!!
            } else {
                CombatScriptEngine.parse(raw).also {
                    cachedScriptHash = hash
                    cachedParsedScript = it
                }
            }
            return CombatScriptEngine.evaluate(
                script = parsed,
                snapshot = snapshot,
                battleNumber = battleNumber,
                turnNumber = turnNumber.coerceAtLeast(1),
                restrictionActive = restrictionActive,
                blockedSlots = blockedSlots,
                targetedEnemyHpRatio = targetedEnemyHpRatio,
                enemyName = enemyName,
            )
        }

        if (restrictionActive) {
            return BattleDecision("attack", "Attack (Restriction)", snapshot.attackCenterX, snapshot.attackCenterY)
        }

        val cpPct = snapshot.cpRatio?.let { (it * 100f).roundToInt() }
        val enemyHpPct = targetedEnemyHpRatio?.let { (it * 100f).roundToInt() }
            ?: snapshot.enemies.minOfOrNull { (it.hpRatio * 100f).roundToInt() }

        // Smart Finisher: save CP & animation time when target enemy is nearly dead!
        val useFinisher = config.finisherAttackHpPercent > 0 &&
            enemyHpPct != null &&
            enemyHpPct <= config.finisherAttackHpPercent &&
            snapshot.enemies.size <= 2

        val canChargeHere = shouldChargeNow(config, battleNumber, cpPct, blockedSlots)

        return when (config.combatPreset) {
            CombatPreset.LV80_ALA_EDGAR -> {
                if (battleNumber <= 2) {
                    BattleDecision("attack", "Attack (C$battleNumber)", snapshot.attackCenterX, snapshot.attackCenterY)
                } else if (useFinisher) {
                    BattleDecision("attack", "Attack (Finisher $enemyHpPct%)", snapshot.attackCenterX, snapshot.attackCenterY)
                } else if (canChargeHere && config.chargeCombatScope == ChargeCombatScope.COMBAT_3_ONLY) {
                    BattleDecision("charge", "Charge (C3 CP $cpPct%)", snapshot.chargeCenterX, snapshot.chargeCenterY)
                } else {
                    pickFirstReady(snapshot, listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8"), blockedSlots)
                        ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
                }
            }

            CombatPreset.BOSS_BURST_SMART -> {
                if (battleNumber <= 2) {
                    if (canChargeHere && config.chargeCombatScope == ChargeCombatScope.COMBAT_1_2_ONLY) {
                        BattleDecision("charge", "Charge (C$battleNumber CP $cpPct%)", snapshot.chargeCenterX, snapshot.chargeCenterY)
                    } else {
                        BattleDecision("attack", "Attack Hemat (C$battleNumber)", snapshot.attackCenterX, snapshot.attackCenterY)
                    }
                } else {
                    if (useFinisher) {
                        BattleDecision("attack", "Attack (Finisher $enemyHpPct%)", snapshot.attackCenterX, snapshot.attackCenterY)
                    } else if (canChargeHere) {
                        BattleDecision("charge", "Charge Boss (CP $cpPct%)", snapshot.chargeCenterX, snapshot.chargeCenterY)
                    } else {
                        pickFirstReady(
                            snapshot,
                            listOf("T1", "T2", "T3", "T4", "B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8"),
                            blockedSlots,
                        ) ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
                    }
                }
            }

            CombatPreset.LV70_ALA_EDGAR -> {
                if (useFinisher) {
                    BattleDecision("attack", "Attack (Finisher $enemyHpPct%)", snapshot.attackCenterX, snapshot.attackCenterY)
                } else {
                    val order = if (battleNumber <= 2) {
                        listOf("B6", "B7", "B8")
                    } else {
                        listOf("B1", "B2", "B3", "B4", "B5")
                    }
                    pickFirstReady(snapshot, order, blockedSlots)
                        ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
                }
            }

            CombatPreset.LV60_ALA_EDGAR -> {
                if (useFinisher) {
                    BattleDecision("attack", "Attack (Finisher $enemyHpPct%)", snapshot.attackCenterX, snapshot.attackCenterY)
                } else {
                    pickFirstReady(snapshot, listOf("B6", "B4", "B1", "B2", "B3"), blockedSlots)
                        ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
                }
            }

            CombatPreset.DEFAULT_FAST -> {
                if (useFinisher) {
                    BattleDecision("attack", "Attack (Finisher $enemyHpPct%)", snapshot.attackCenterX, snapshot.attackCenterY)
                } else if (canChargeHere) {
                    BattleDecision("charge", "Charge (CP $cpPct%)", snapshot.chargeCenterX, snapshot.chargeCenterY)
                } else {
                    pickFirstReady(snapshot, listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8"), blockedSlots)
                        ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
                }
            }

            CombatPreset.CUSTOM_ORDER -> {
                if (useFinisher) {
                    BattleDecision("attack", "Attack (Finisher $enemyHpPct%)", snapshot.attackCenterX, snapshot.attackCenterY)
                } else if (canChargeHere) {
                    BattleDecision("charge", "Charge (CP $cpPct%)", snapshot.chargeCenterX, snapshot.chargeCenterY)
                } else {
                    val activeOrder = if (battleNumber <= 2 && config.customWave12Order.isNotEmpty()) {
                        config.customWave12Order
                    } else {
                        config.customSlotOrder
                    }
                    for (token in activeOrder) {
                        if (token in blockedSlots) continue
                        when (token) {
                            "ATTACK" -> return BattleDecision("attack", "Attack", snapshot.attackCenterX, snapshot.attackCenterY)
                            "CHARGE" -> if (config.allowCharge && config.chargeCombatScope != ChargeCombatScope.NEVER) {
                                return BattleDecision("charge", "Charge", snapshot.chargeCenterX, snapshot.chargeCenterY)
                            }
                            "TALENT" -> {
                                val t = pickFirstReady(snapshot, listOf("T1", "T2", "T3", "T4", "T5", "T6", "T7", "T8"), blockedSlots)
                                if (t != null) return t
                            }
                            else -> {
                                val slot = snapshot.slots[token] ?: snapshot.talentSlots[token]
                                if (slot != null && slot.status == SlotStatus.READY) {
                                    val prefix = if (token.startsWith("T")) "Talent" else "Jutsu"
                                    return BattleDecision("cast_$token", "$prefix $token", slot.centerX, slot.centerY)
                                }
                            }
                        }
                    }
                    BattleDecision("attack", "Attack (Fallback)", snapshot.attackCenterX, snapshot.attackCenterY)
                }
            }

            CombatPreset.MARKDOWN_SCRIPT -> {
                BattleDecision("attack", "Script: Attack", snapshot.attackCenterX, snapshot.attackCenterY)
            }
        }
    }

    private fun shouldChargeNow(
        config: BotConfig,
        battleNumber: Int,
        cpPct: Int?,
        blockedSlots: Set<String>,
    ): Boolean {
        if (!config.allowCharge || "CHARGE" in blockedSlots || cpPct == null) return false
        if (cpPct >= config.chargeBelowCpPercent) return false
        return when (config.chargeCombatScope) {
            ChargeCombatScope.ALL_COMBATS -> true
            ChargeCombatScope.COMBAT_3_ONLY -> battleNumber >= 3
            ChargeCombatScope.COMBAT_1_2_ONLY -> battleNumber <= 2
            ChargeCombatScope.NEVER -> false
        }
    }

    private fun pickFirstReady(
        snapshot: BattleSnapshot,
        order: List<String>,
        blockedSlots: Set<String>,
    ): BattleDecision? {
        for (id in order) {
            if (id in blockedSlots) continue
            val slot = snapshot.slots[id] ?: snapshot.talentSlots[id]
            if (slot != null && slot.status == SlotStatus.READY) {
                val prefix = if (id.startsWith("T")) "Talent" else "Jutsu"
                return BattleDecision("cast_$id", "$prefix $id", slot.centerX, slot.centerY)
            }
        }
        return null
    }

    /**
     * Measures HP (red bar, y≈18..22) and CP (blue bar, y≈24..28) fill ratios in canonical 480x288 HUD.
     */
    private fun measureHpCpRatios(frame: RgbFrame): Pair<Float?, Float?> {
        val x0 = 48.coerceIn(0, frame.width - 1)
        val x1 = 136.coerceIn(x0 + 1, frame.width - 1)
        val span = (x1 - x0 + 1).toFloat()

        var redCols = 0
        var redRun = 0
        var rightmostRed = -1
        var blueCols = 0
        var blueRun = 0
        var rightmostBlue = -1

        for (x in x0..x1) {
            var isRed = false
            for (y in 18..22) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r > 130 && r - g > 42 && r - b > 42) {
                    isRed = true
                    break
                }
            }
            if (isRed) {
                redCols++
                redRun++
                if (redRun >= 2) rightmostRed = x
            } else {
                redRun = 0
            }

            var isBlue = false
            for (y in 24..28) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (b > 130 && b - r > 42) {
                    isBlue = true
                    break
                }
            }
            if (isBlue) {
                blueCols++
                blueRun++
                if (blueRun >= 2) rightmostBlue = x
            } else {
                blueRun = 0
            }
        }

        val hp = if (redCols >= 3 && rightmostRed >= x0) {
            ((rightmostRed - x0 + 1) / span).coerceIn(0f, 1f)
        } else {
            null
        }
        val cp = if (blueCols >= 3 && rightmostBlue >= x0) {
            ((rightmostBlue - x0 + 1) / span).coerceIn(0f, 1f)
        } else {
            null
        }
        return hp to cp
    }

    private data class PatchStats(
        val satMean: Float,
        val valMean: Float,
        val valStd: Float,
        val colorFrac: Float,
    )

    private fun samplePatchHsv(frame: RgbFrame, cx: Int, cy: Int, half: Int): PatchStats {
        val x0 = max(0, cx - half)
        val x1 = min(frame.width - 1, cx + half)
        val y0 = max(0, cy - half)
        val y1 = min(frame.height - 1, cy + half)
        var satSum = 0.0
        var valSum = 0.0
        var valSq = 0.0
        var colorCnt = 0
        var count = 0

        for (y in y0..y1) {
            for (x in x0..x1) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val sat = if (mx == 0) 0f else ((mx - mn) * 255f / mx)
                satSum += sat
                valSum += mx
                valSq += mx * mx
                if (sat >= 65f && mx >= 75) colorCnt++
                count++
            }
        }
        if (count == 0) return PatchStats(0f, 0f, 0f, 0f)
        val meanV = valSum / count
        val variance = (valSq / count - meanV * meanV).coerceAtLeast(0.0)
        return PatchStats(
            satMean = (satSum / count).toFloat(),
            valMean = meanV.toFloat(),
            valStd = kotlin.math.sqrt(variance).toFloat(),
            colorFrac = colorCnt.toFloat() / count.toFloat(),
        )
    }
}

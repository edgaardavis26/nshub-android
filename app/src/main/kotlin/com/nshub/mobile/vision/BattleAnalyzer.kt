package com.nshub.mobile.vision

import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.CombatPreset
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
)

/**
 * Structural Ninja Saga battle HUD analyzer in fast canonical 480x288 space.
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
            val stats = samplePatchHsv(frame, cx.roundToInt(), cy.roundToInt(), 6)
            val status = when {
                // Empty grey metal slot (flat low saturation + low contrast)
                stats.satMean < 24f && stats.colorFrac < 0.08f && stats.valStd < 28f -> {
                    emptyGreyCount++
                    SlotStatus.EMPTY
                }
                // Ready jutsu MUST be bright (valMean >= 125) AND genuinely colorful (satMean >= 32 or colorFrac >= 0.14).
                // Disabled/insufficient-CP slots turn pure greyscale (satMean ≈ 2, colorFrac = 0.00) despite high valStd!
                stats.valMean >= 125f && (stats.satMean >= 32f || stats.colorFrac >= 0.14f) -> {
                    SlotStatus.READY
                }
                else -> {
                    SlotStatus.COOLDOWN
                }
            }
            slots[id] = BattleSlot(id, cx, cy, status, stats.satMean, stats.valMean)
        }

        val sageModeActive = emptyGreyCount >= 6 &&
            (slots["B5"]?.status == SlotStatus.EMPTY) &&
            (slots["B6"]?.status == SlotStatus.EMPTY) &&
            (slots["B7"]?.status == SlotStatus.EMPTY) &&
            (slots["B8"]?.status == SlotStatus.EMPTY)

        val (hpRatio, cpRatio) = measureHpCpRatios(frame)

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
        )
    }

    /**
     * Detects a giant white Ninja Saga jutsu description tooltip box (e.g. from tapping a disabled/cooldown
     * jutsu on touchscreen) that covers the Attack/Charge/Jutsu buttons in canonical 480x288 space.
     * Verified on real Android tooltip screenshot: ~9,244 pure-white pixels vs <50 in normal battle/scroll.
     */
    fun hasBlockingWhiteTooltip(frame: RgbFrame): Boolean {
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
        // Stride 2x2 samples 1/4 of pixels -> 5000 full pixels == 1250 sampled pixels (tooltip has ~2310!)
        return pureWhite >= 1250
    }

    fun chooseAction(
        snapshot: BattleSnapshot,
        config: BotConfig,
        battleNumber: Int,
        restrictionActive: Boolean,
        blockedSlots: Set<String> = emptySet(),
    ): BattleDecision {
        if (snapshot.sageModeActive) {
            return BattleDecision(
                actionId = "exit_sage_mode",
                label = "Keluar Sage Mode",
                tapX = snapshot.sageToggleX,
                tapY = snapshot.sageToggleY,
            )
        }

        if (restrictionActive) {
            return BattleDecision("attack", "Attack (Restriction)", snapshot.attackCenterX, snapshot.attackCenterY)
        }

        val cpPct = snapshot.cpRatio?.let { (it * 100f).roundToInt() }

        return when (config.combatPreset) {
            CombatPreset.LV80_ALA_EDGAR -> {
                if (battleNumber <= 2) {
                    BattleDecision("attack", "Attack (C$battleNumber)", snapshot.attackCenterX, snapshot.attackCenterY)
                } else {
                    pickFirstReady(snapshot, listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8"), blockedSlots)
                        ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
                }
            }

            CombatPreset.LV70_ALA_EDGAR -> {
                val order = if (battleNumber <= 2) {
                    listOf("B6", "B7", "B8")
                } else {
                    listOf("B1", "B2", "B3", "B4", "B5")
                }
                pickFirstReady(snapshot, order, blockedSlots)
                    ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
            }

            CombatPreset.LV60_ALA_EDGAR -> {
                pickFirstReady(snapshot, listOf("B6", "B4", "B1", "B2", "B3"), blockedSlots)
                    ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
            }

            CombatPreset.DEFAULT_FAST -> {
                if (config.allowCharge && "CHARGE" !in blockedSlots && cpPct != null && cpPct < config.chargeBelowCpPercent) {
                    BattleDecision("charge", "Charge (CP $cpPct%)", snapshot.chargeCenterX, snapshot.chargeCenterY)
                } else {
                    pickFirstReady(snapshot, listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8"), blockedSlots)
                        ?: BattleDecision("attack", "Attack (CD)", snapshot.attackCenterX, snapshot.attackCenterY)
                }
            }

            CombatPreset.CUSTOM_ORDER -> {
                if (config.allowCharge && "CHARGE" !in blockedSlots && cpPct != null && cpPct < config.chargeBelowCpPercent) {
                    BattleDecision("charge", "Charge (CP $cpPct%)", snapshot.chargeCenterX, snapshot.chargeCenterY)
                } else {
                    for (token in config.customSlotOrder) {
                        if (token in blockedSlots) continue
                        when (token) {
                            "ATTACK" -> return BattleDecision("attack", "Attack", snapshot.attackCenterX, snapshot.attackCenterY)
                            "CHARGE" -> if (config.allowCharge) {
                                return BattleDecision("charge", "Charge", snapshot.chargeCenterX, snapshot.chargeCenterY)
                            }
                            else -> {
                                val slot = snapshot.slots[token]
                                if (slot != null && slot.status == SlotStatus.READY) {
                                    return BattleDecision("cast_$token", "Jutsu $token", slot.centerX, slot.centerY)
                                }
                            }
                        }
                    }
                    BattleDecision("attack", "Attack (Fallback)", snapshot.attackCenterX, snapshot.attackCenterY)
                }
            }
        }
    }

    private fun pickFirstReady(
        snapshot: BattleSnapshot,
        order: List<String>,
        blockedSlots: Set<String>,
    ): BattleDecision? {
        for (id in order) {
            if (id in blockedSlots) continue
            val slot = snapshot.slots[id]
            if (slot != null && slot.status == SlotStatus.READY) {
                return BattleDecision("cast_$id", "Jutsu $id", slot.centerX, slot.centerY)
            }
        }
        return null
    }

    /**
     * Measures HP (red bar, y≈18..22) and CP (blue bar, y≈24..28) fill ratios in canonical 480x288 HUD.
     * Uses rightmost sustained red/blue column so centered white text ('3810 / 3810') never undercounts.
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

package com.nshub.mobile.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class VillagePopupAction(
    val kind: String, // "claim" | "close_x"
    val tapX: Float,
    val tapY: Float,
    val description: String,
)

/**
 * Pure-vision Kotlin port of PC `bot/village_popups.py`.
 * Automatically detects & claims Kage's Gift, Daily Login Spin, Emblem Daily Claim,
 * Request Box ("Get All"), and closes blocking Village modal popups via red circular 'X'.
 */
object VillagePopupHandler {

    fun detectAction(frame: RgbFrame): VillagePopupAction? {
        detectClaimOrSpinPill(frame)?.let { return it }
        val closeX = BattleAnalyzer.detectRedModalCloseX(frame)
        if (closeX != null) {
            return VillagePopupAction(
                kind = "close_x",
                tapX = closeX.first,
                tapY = closeX.second,
                description = "Tutup Popup Harian (X)",
            )
        }
        return null
    }

    /**
     * Detects vivid green Claim/OK/Get All pill or crimson Daily Login SPIN pill inside
     * the center modal area (strictly above bottom Friend/Menu bar `y < 232`).
     */
    fun detectClaimOrSpinPill(frame: RgbFrame): VillagePopupAction? {
        val x0 = 58.coerceIn(0, frame.width - 2)
        val x1 = 422.coerceIn(x0 + 1, frame.width - 1)
        val y0 = 56.coerceIn(0, frame.height - 2)
        val y1 = 232.coerceIn(y0 + 1, frame.height - 1)
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1

        val greenMask = BooleanArray(rw * rh)
        val crimsonMask = BooleanArray(rw * rh)
        for (ry in 0 until rh) {
            val fy = y0 + ry
            val off = ry * rw
            for (rx in 0 until rw) {
                val px = frame.pixel(x0 + rx, fy)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (g >= 110 && (g - r) >= 36 && (g - b) >= 40) {
                    greenMask[off + rx] = true
                } else if (r >= 130 && g <= 72 && b <= 65 && (r - g) >= 85) {
                    crimsonMask[off + rx] = true
                }
            }
        }

        // 1. Vivid green rectangular pill button (Claim / Get All / OK)
        // Guard against Select Character screen which displays 2..5 identical green "Create" buttons!
        val greenPills = findAllPills(greenMask, rw, rh, minW = 34, maxW = 150, minH = 10, maxH = 34, minArea = 190)
        if (greenPills.size == 1) {
            val pill = greenPills[0]
            return VillagePopupAction(
                kind = "claim",
                tapX = x0 + pill.cx,
                tapY = y0 + pill.cy,
                description = "Auto-Claim Tombol Hijau",
            )
        }

        // 2. Crimson/red rectangular pill button (Daily Login Lucky Draw SPIN)
        findAllPills(crimsonMask, rw, rh, minW = 34, maxW = 150, minH = 10, maxH = 34, minArea = 190).firstOrNull()?.let { pill ->
            // Verify bright yellow/white label text inside the crimson pill (rejects red building roofs!)
            var brightTextPx = 0
            var total = 0
            for (y in (y0 + pill.minY)..(y0 + pill.maxY)) {
                for (x in (x0 + pill.minX)..(x0 + pill.maxX)) {
                    val px = frame.pixel(x, y)
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    if (r >= 200 && g >= 180) brightTextPx++
                    total++
                }
            }
            val textFrac = brightTextPx.toFloat() / max(1, total).toFloat()
            if (textFrac in 0.02f..0.48f) {
                return VillagePopupAction(
                    kind = "claim",
                    tapX = x0 + pill.cx,
                    tapY = y0 + pill.cy,
                    description = "Auto-Spin Daily Login",
                )
            }
        }

        return null
    }

    private data class PillBlob(
        val minX: Int,
        val minY: Int,
        val maxX: Int,
        val maxY: Int,
        val area: Int,
        val cx: Float,
        val cy: Float,
    )

    private fun findAllPills(
        mask: BooleanArray,
        rw: Int,
        rh: Int,
        minW: Int,
        maxW: Int,
        minH: Int,
        maxH: Int,
        minArea: Int,
    ): List<PillBlob> {
        val visited = BooleanArray(rw * rh)
        val queue = IntArray(rw * rh)
        val scored = mutableListOf<Pair<Float, PillBlob>>()

        for (i in mask.indices) {
            if (!mask[i] || visited[i]) continue
            var head = 0
            var tail = 0
            queue[tail++] = i
            visited[i] = true

            var minX = rw
            var maxX = 0
            var minY = rh
            var maxY = 0
            var area = 0
            var sumX = 0L
            var sumY = 0L

            while (head < tail) {
                val cur = queue[head++]
                val cy = cur / rw
                val cx = cur % rw
                area++
                sumX += cx
                sumY += cy
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                if (cx > 0) {
                    val nb = cur - 1
                    if (mask[nb] && !visited[nb]) { visited[nb] = true; queue[tail++] = nb }
                }
                if (cx + 1 < rw) {
                    val nb = cur + 1
                    if (mask[nb] && !visited[nb]) { visited[nb] = true; queue[tail++] = nb }
                }
                if (cy > 0) {
                    val nb = cur - rw
                    if (mask[nb] && !visited[nb]) { visited[nb] = true; queue[tail++] = nb }
                }
                if (cy + 1 < rh) {
                    val nb = cur + rw
                    if (mask[nb] && !visited[nb]) { visited[nb] = true; queue[tail++] = nb }
                }
            }

            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            if (area < minArea || bw !in minW..maxW || bh !in minH..maxH) continue
            val aspect = bw.toFloat() / max(1, bh).toFloat()
            val fill = area.toFloat() / max(1, bw * bh).toFloat()
            if (aspect !in 1.70f..7.8f || fill < 0.50f) continue

            val cx = sumX.toFloat() / area.toFloat()
            val cy = sumY.toFloat() / area.toFloat()
            val centerDist = abs((cx - rw * 0.5f) / max(1, rw).toFloat())
            val score = area.toFloat() * (1.25f - centerDist)
            scored.add(score to PillBlob(minX, minY, maxX, maxY, area, cx, cy))
        }
        return scored.sortedByDescending { it.first }.map { it.second }
    }
}

package com.nshub.mobile.vision

import kotlin.math.max

enum class PipeKind { STRAIGHT, ELBOW, EMPTY }

data class PipeCell(
    val kind: PipeKind,
    val orientation: Int, // 0..1 for STRAIGHT (0=H, 1=V), 0..3 for ELBOW (0=UR, 1=RD, 2=DL, 3=LU)
)

data class PipeClickMove(val row: Int, val col: Int, val clicks: Int)

/**
 * Pure-vision Android Exam Mini-Game Solvers ported from PC NSHUB:
 * 1. Red Orb / Yin-Yang Target rapid detector (45ms loop)
 * 2. Shortest-click Pipe Rotation puzzle solver (BFS / DFS over 5x5 grid)
 */
object ExamMinigameSolver {

    /**
     * Detects vivid red circular exam targets (Red Orb / Yin-Yang Target) inside canonical 480x288 playfield.
     */
    fun detectRedOrbTarget(frame: RgbFrame): Pair<Float, Float>? {
        val x0 = 28.coerceIn(0, frame.width - 2)
        val x1 = 452.coerceIn(x0 + 1, frame.width - 1)
        val y0 = 42.coerceIn(0, frame.height - 2)
        val y1 = 256.coerceIn(y0 + 1, frame.height - 1)
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1
        val mask = BooleanArray(rw * rh)

        for (ry in 0 until rh) {
            val fy = y0 + ry
            val off = ry * rw
            for (rx in 0 until rw) {
                val px = frame.pixel(x0 + rx, fy)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r >= 170 && g <= 62 && b <= 62 && (r - g) >= 110 && (r - b) >= 110) {
                    mask[off + rx] = true
                }
            }
        }

        val visited = BooleanArray(rw * rh)
        val queue = IntArray(rw * rh)
        var bestArea = 0
        var bestX = -1f
        var bestY = -1f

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

                if (cx > 0 && mask[cur - 1] && !visited[cur - 1]) { visited[cur - 1] = true; queue[tail++] = cur - 1 }
                if (cx + 1 < rw && mask[cur + 1] && !visited[cur + 1]) { visited[cur + 1] = true; queue[tail++] = cur + 1 }
                if (cy > 0 && mask[cur - rw] && !visited[cur - rw]) { visited[cur - rw] = true; queue[tail++] = cur - rw }
                if (cy + 1 < rh && mask[cur + rw] && !visited[cur + rw]) { visited[cur + rw] = true; queue[tail++] = cur + rw }
            }

            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            val aspect = bw.toFloat() / max(1, bh).toFloat()
            val fill = area.toFloat() / max(1, bw * bh).toFloat()
            if (area >= 45 && bw in 9..46 && bh in 9..46 && aspect in 0.65f..1.50f && fill >= 0.35f) {
                if (area > bestArea) {
                    bestArea = area
                    bestX = x0 + (sumX.toFloat() / area.toFloat())
                    bestY = y0 + (sumY.toFloat() / area.toFloat())
                }
            }
        }

        return if (bestX > 0f) bestX to bestY else null
    }

    // Directions: 0=UP, 1=RIGHT, 2=DOWN, 3=LEFT
    private val DR = intArrayOf(-1, 0, 1, 0)
    private val DC = intArrayOf(0, 1, 0, -1)

    private fun pipeOpenings(kind: PipeKind, ori: Int): Int = when (kind) {
        PipeKind.EMPTY -> 0
        PipeKind.STRAIGHT -> if (ori % 2 == 0) (1 shl 1) or (1 shl 3) else (1 shl 0) or (1 shl 2)
        PipeKind.ELBOW -> when (ori % 4) {
            0 -> (1 shl 0) or (1 shl 1)
            1 -> (1 shl 1) or (1 shl 2)
            2 -> (1 shl 2) or (1 shl 3)
            else -> (1 shl 3) or (1 shl 0)
        }
    }

    /**
     * Finds the minimum-click path from `(startRow, startCol)` entering from [entryDir] (e.g. 3=LEFT)
     * to `(endRow, endCol)` exiting toward [exitDir] (e.g. 1=RIGHT) on a grid of rotatable pipes.
     */
    fun solvePipeGrid(
        grid: Array<Array<PipeCell>>,
        startRow: Int,
        startCol: Int,
        entryDir: Int,
        endRow: Int,
        endCol: Int,
        exitDir: Int,
        clockwise: Boolean = true,
    ): List<PipeClickMove>? {
        val rows = grid.size
        if (rows == 0) return null
        val cols = grid[0].size
        var bestClicks = Int.MAX_VALUE
        var bestPath: List<PipeClickMove>? = null
        val visited = Array(rows) { BooleanArray(cols) }
        val currentMoves = mutableListOf<PipeClickMove>()

        fun clicksToReach(kind: PipeKind, fromOri: Int, toOri: Int): Int = when (kind) {
            PipeKind.EMPTY -> 99
            PipeKind.STRAIGHT -> if ((fromOri % 2) == (toOri % 2)) 0 else 1
            PipeKind.ELBOW -> {
                val f = ((fromOri % 4) + 4) % 4
                val t = ((toOri % 4) + 4) % 4
                if (clockwise) (t - f + 4) % 4 else (f - t + 4) % 4
            }
        }

        fun dfs(r: Int, c: Int, inDir: Int, clicksSoFar: Int) {
            if (clicksSoFar >= bestClicks) return
            if (r !in 0 until rows || c !in 0 until cols || visited[r][c]) return
            val cell = grid[r][c]
            if (cell.kind == PipeKind.EMPTY) return
            visited[r][c] = true

            val maxOri = if (cell.kind == PipeKind.STRAIGHT) 2 else 4
            for (ori in 0 until maxOri) {
                val mask = pipeOpenings(cell.kind, ori)
                if ((mask and (1 shl inDir)) == 0) continue
                val cCost = clicksToReach(cell.kind, cell.orientation, ori)
                val nextClicks = clicksSoFar + cCost
                if (nextClicks >= bestClicks) continue

                if (cCost > 0) currentMoves.add(PipeClickMove(r, c, cCost))

                if (r == endRow && c == endCol && (mask and (1 shl exitDir)) != 0) {
                    bestClicks = nextClicks
                    bestPath = currentMoves.toList()
                } else {
                    for (outDir in 0..3) {
                        if (outDir == inDir) continue
                        if ((mask and (1 shl outDir)) != 0) {
                            val nr = r + DR[outDir]
                            val nc = c + DC[outDir]
                            val oppDir = (outDir + 2) % 4
                            dfs(nr, nc, oppDir, nextClicks)
                        }
                    }
                }

                if (cCost > 0) currentMoves.removeAt(currentMoves.size - 1)
            }
            visited[r][c] = false
        }

        dfs(startRow, startCol, entryDir, 0)
        return bestPath
    }
}

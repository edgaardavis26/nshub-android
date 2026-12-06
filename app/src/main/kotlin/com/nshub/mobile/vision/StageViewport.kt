package com.nshub.mobile.vision

import com.nshub.mobile.config.DisplayAspectMode
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Active Ninja Saga Flash stage rectangle on the physical Android screen, mapped cleanly
 * to fast canonical 480x288 (exact 5:3 Flash stage ratio — 16x faster NCC than 960x576!).
 */
data class StageViewport(
    val screenWidth: Int,
    val screenHeight: Int,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val canonicalWidth: Int = CANONICAL_W,
    val canonicalHeight: Int = CANONICAL_H,
) {
    val isPortrait: Boolean get() = screenWidth < screenHeight

    fun canonicalToScreen(cx: Float, cy: Float): Pair<Float, Float> {
        val sx = left + (cx / canonicalWidth.toFloat()) * width.toFloat()
        val sy = top + (cy / canonicalHeight.toFloat()) * height.toFloat()
        return sx.coerceIn(0f, (screenWidth - 1).toFloat()) to sy.coerceIn(0f, (screenHeight - 1).toFloat())
    }

    fun extractCanonicalFrame(fullScreen: RgbFrame): RgbFrame =
        fullScreen.cropAndResize(left, top, width, height, canonicalWidth, canonicalHeight)

    /**
     * Fuses crop+resize and grayscale conversion into a single fast pass to cut per-frame latency.
     */
    fun extractCanonicalWithGray(fullScreen: RgbFrame): Pair<RgbFrame, FloatArray> {
        val frame = fullScreen.cropAndResize(left, top, width, height, canonicalWidth, canonicalHeight)
        return frame to frame.toGrayscale()
    }

    companion object {
        const val CANONICAL_W = 480
        const val CANONICAL_H = 288
        private const val FLASH_ASPECT = 5.0 / 3.0

        fun detect(
            screenWidth: Int,
            screenHeight: Int,
            mode: DisplayAspectMode = DisplayAspectMode.AUTO_BLACKBAR_5_3,
        ): StageViewport {
            if (mode == DisplayAspectMode.FULL_STRETCH) {
                return StageViewport(
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    left = 0,
                    top = 0,
                    width = screenWidth,
                    height = screenHeight,
                )
            }
            val ratio = screenWidth.toDouble() / screenHeight.toDouble()
            return if (ratio >= FLASH_ASPECT) {
                val activeW = (screenHeight * FLASH_ASPECT).roundToInt().coerceIn(1, screenWidth)
                val left = ((screenWidth - activeW) / 2).coerceAtLeast(0)
                StageViewport(
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    left = left,
                    top = 0,
                    width = activeW,
                    height = screenHeight,
                )
            } else {
                val activeH = (screenWidth / FLASH_ASPECT).roundToInt().coerceIn(1, screenHeight)
                val top = ((screenHeight - activeH) / 2).coerceAtLeast(0)
                StageViewport(
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    left = 0,
                    top = top,
                    width = screenWidth,
                    height = activeH,
                )
            }
        }

        fun detectFromFrame(
            frame: RgbFrame,
            mode: DisplayAspectMode = DisplayAspectMode.AUTO_BLACKBAR_5_3,
        ): StageViewport {
            val base = detect(frame.width, frame.height, mode)
            if (mode == DisplayAspectMode.FULL_STRETCH || frame.width <= frame.height) {
                return base
            }
            val w = frame.width
            val h = frame.height
            val ratio = w.toDouble() / h.toDouble()
            if (ratio < FLASH_ASPECT + 0.04) {
                return base
            }

            val midX0 = (w * 0.35).toInt()
            val midX1 = (w * 0.65).toInt()
            var topY = 0
            var botY = h - 1
            for (y in 0 until h step 2) {
                if (rowHasContent(frame, y, midX0, midX1)) {
                    topY = y
                    break
                }
            }
            for (y in h - 1 downTo topY step 2) {
                if (rowHasContent(frame, y, midX0, midX1)) {
                    botY = y
                    break
                }
            }
            val activeH = (botY - topY + 1).coerceAtLeast((h * 0.75).toInt())
            val expectedW = (activeH * FLASH_ASPECT).roundToInt().coerceIn(1, w)

            val scanY0 = topY + (activeH * 0.72).toInt()
            val scanY1 = (topY + (activeH * 0.92).toInt()).coerceAtMost(botY)
            var bestRunStart = -1
            var bestRunLen = 0
            var curStart = -1
            var curLen = 0
            var blackGap = 0
            for (x in 0 until w step 2) {
                val active = colHasStageContent(frame, x, scanY0, scanY1)
                if (active) {
                    if (curStart < 0) curStart = x
                    curLen += blackGap + 2
                    blackGap = 0
                    if (curLen > bestRunLen) {
                        bestRunLen = curLen
                        bestRunStart = curStart
                    }
                } else if (curStart >= 0) {
                    blackGap += 2
                    if (blackGap > 14) {
                        curStart = -1
                        curLen = 0
                        blackGap = 0
                    }
                }
            }

            if (bestRunStart >= 0 && bestRunLen >= (expectedW * 0.85).toInt() && bestRunLen <= (expectedW * 1.15).toInt()) {
                val detectedCenter = bestRunStart + bestRunLen / 2
                val alignedLeft = (detectedCenter - expectedW / 2).coerceIn(0, w - expectedW)
                if (abs(alignedLeft - base.left) <= (w * 0.15).toInt()) {
                    return StageViewport(
                        screenWidth = w,
                        screenHeight = h,
                        left = alignedLeft,
                        top = topY,
                        width = expectedW,
                        height = activeH,
                    )
                }
            }

            return base.copy(
                top = topY,
                height = activeH,
                width = expectedW,
                left = ((w - expectedW) / 2).coerceIn(0, w - expectedW),
            )
        }

        private fun rowHasContent(frame: RgbFrame, y: Int, x0: Int, x1: Int): Boolean {
            var x = x0
            while (x <= x1) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r > 18 || g > 18 || b > 18) return true
                x += 12
            }
            return false
        }

        private fun colHasStageContent(frame: RgbFrame, x: Int, y0: Int, y1: Int): Boolean {
            var y = y0
            while (y <= y1) {
                val px = frame.pixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val isOverflow = (r > 195 && g > 195 && b < 45) || (g > 195 && r < 45 && b < 45)
                if (!isOverflow && (r > 20 || g > 20 || b > 20)) return true
                y += 6
            }
            return false
        }
    }
}

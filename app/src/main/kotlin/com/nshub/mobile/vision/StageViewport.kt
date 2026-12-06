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
    fun extractCanonicalWithGray(fullScreen: RgbFrame): Pair<RgbFrame, FloatArray> =
        fullScreen.cropAndResizeWithGray(left, top, width, height, canonicalWidth, canonicalHeight)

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
            if (ratio < FLASH_ASPECT - 0.02) {
                // Cloud VPS / emulator landscape with a bottom Android nav bar (◀ ○ □) shrinks aspect below 5:3.
                // If Ninja Saga starts right at y=0 (game UI at top) and the dark bar is strictly at the bottom,
                // anchor top=0 so we NEVER clip the top Lv/XP HUD or shift taps downward!
                val topBright = measureBandNonBlackFraction(frame, 0, w - 1, 2, (h * 0.03).toInt().coerceAtLeast(8))
                val botY0 = (h - (h * 0.04).toInt().coerceAtLeast(10)).coerceAtLeast(0)
                val botBright = measureBandNonBlackFraction(frame, 0, w - 1, botY0, h - 2)
                if (topBright >= 0.30f && botBright <= 0.16f) {
                    return StageViewport(
                        screenWidth = w,
                        screenHeight = h,
                        left = 0,
                        top = 0,
                        width = w,
                        height = base.height,
                    )
                }
                return base
            }
            if (ratio < FLASH_ASPECT + 0.04) {
                return base
            }

            // On landscape widescreen (ratio >= 5:3, e.g. phone 20:9 or Cloud VPS 16:9),
            // Ninja Saga fills 100% of screen height (top=0, height=h) with blackbars only on left/right.
            // NEVER shrink activeH based on black top/bottom rows (Level Up! & Cutscenes have black headers,
            // which previously shrank expectedW by ~15% and clipped the green checkmark on Cloud VPS!).
            val topY = 0
            val botY = h - 1
            val activeH = h
            val expectedW = (activeH * FLASH_ASPECT).roundToInt().coerceIn(1, w)

            // Only re-center horizontally when blackbars are wide enough (> 6% of width)
            if ((w - expectedW) < (w * 0.08).toInt()) {
                return base
            }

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
                if (abs(alignedLeft - base.left) <= (w * 0.12).toInt()) {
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

            return base
        }

        private fun measureBandNonBlackFraction(frame: RgbFrame, x0: Int, x1: Int, y0: Int, y1: Int): Float {
            val sx0 = x0.coerceIn(0, frame.width - 1)
            val sx1 = x1.coerceIn(sx0, frame.width - 1)
            val sy0 = y0.coerceIn(0, frame.height - 1)
            val sy1 = y1.coerceIn(sy0, frame.height - 1)
            var nonBlack = 0
            var total = 0
            var y = sy0
            while (y <= sy1) {
                var x = sx0
                while (x <= sx1) {
                    val px = frame.pixel(x, y)
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    if (r > 24 || g > 24 || b > 24) nonBlack++
                    total++
                    x += 8
                }
                y += 2
            }
            return if (total > 0) nonBlack.toFloat() / total.toFloat() else 0f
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

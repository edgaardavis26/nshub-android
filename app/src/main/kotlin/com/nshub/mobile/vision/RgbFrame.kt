package com.nshub.mobile.vision

/**
 * Pure-Kotlin ARGB frame wrapper so the entire vision & runner pipeline is 100% unit-testable
 * on JVM (with real Android screenshots) and zero-bloat on Android devices.
 */
class RgbFrame(
    val width: Int,
    val height: Int,
    val argb: IntArray,
) {
    init {
        require(width > 0 && height > 0) { "Invalid frame size: ${width}x${height}" }
        require(argb.size >= width * height) { "Buffer too small: ${argb.size} < ${width * height}" }
    }

    fun pixel(x: Int, y: Int): Int {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return argb[cy * width + cx]
    }

    fun toGrayscale(): FloatArray {
        val out = FloatArray(width * height)
        for (i in 0 until width * height) {
            val px = argb[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            out[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        return out
    }

    /**
     * Crops [left..left+cropW, top..top+cropH] and resizes via bilinear interpolation to [dstW x dstH].
     */
    fun cropAndResize(
        left: Int,
        top: Int,
        cropW: Int,
        cropH: Int,
        dstW: Int,
        dstH: Int,
    ): RgbFrame {
        val out = IntArray(dstW * dstH)
        val sxScale = cropW.toFloat() / dstW.toFloat()
        val syScale = cropH.toFloat() / dstH.toFloat()
        val maxX = width - 1
        val maxY = height - 1

        // When downscaling >= 1.5x, use fast 2x2 area averaging so thin outlines/text stay sharp (no aliasing)
        if (sxScale >= 1.4f && syScale >= 1.4f) {
            for (dy in 0 until dstH) {
                val fy0 = (top + dy * syScale).toInt().coerceIn(0, maxY)
                val fy1 = (top + (dy + 1) * syScale).toInt().coerceIn(fy0 + 1, height)
                val dstRow = dy * dstW
                for (dx in 0 until dstW) {
                    val fx0 = (left + dx * sxScale).toInt().coerceIn(0, maxX)
                    val fx1 = (left + (dx + 1) * sxScale).toInt().coerceIn(fx0 + 1, width)
                    var rSum = 0
                    var gSum = 0
                    var bSum = 0
                    var cnt = 0
                    var sy = fy0
                    while (sy < fy1) {
                        val row = sy * width
                        var sx = fx0
                        while (sx < fx1) {
                            val px = argb[row + sx]
                            rSum += (px ushr 16) and 0xFF
                            gSum += (px ushr 8) and 0xFF
                            bSum += px and 0xFF
                            cnt++
                            sx++
                        }
                        sy++
                    }
                    val inv = if (cnt > 0) cnt else 1
                    out[dstRow + dx] = (0xFF shl 24) or ((rSum / inv) shl 16) or ((gSum / inv) shl 8) or (bSum / inv)
                }
            }
            return RgbFrame(dstW, dstH, out)
        }

        for (dy in 0 until dstH) {
            val fy = top + (dy + 0.5f) * syScale - 0.5f
            val y0 = fy.toInt().coerceIn(0, maxY)
            val y1 = (y0 + 1).coerceIn(0, maxY)
            val wy = (fy - y0).coerceIn(0f, 1f)
            val iwy = 1f - wy
            val row0 = y0 * width
            val row1 = y1 * width
            val dstRow = dy * dstW

            for (dx in 0 until dstW) {
                val fx = left + (dx + 0.5f) * sxScale - 0.5f
                val x0 = fx.toInt().coerceIn(0, maxX)
                val x1 = (x0 + 1).coerceIn(0, maxX)
                val wx = (fx - x0).coerceIn(0f, 1f)
                val iwx = 1f - wx

                val p00 = argb[row0 + x0]
                val p10 = argb[row0 + x1]
                val p01 = argb[row1 + x0]
                val p11 = argb[row1 + x1]

                val w00 = iwx * iwy
                val w10 = wx * iwy
                val w01 = iwx * wy
                val w11 = wx * wy

                val r = (((p00 ushr 16) and 0xFF) * w00 +
                    ((p10 ushr 16) and 0xFF) * w10 +
                    ((p01 ushr 16) and 0xFF) * w01 +
                    ((p11 ushr 16) and 0xFF) * w11).toInt().coerceIn(0, 255)
                val g = (((p00 ushr 8) and 0xFF) * w00 +
                    ((p10 ushr 8) and 0xFF) * w10 +
                    ((p01 ushr 8) and 0xFF) * w01 +
                    ((p11 ushr 8) and 0xFF) * w11).toInt().coerceIn(0, 255)
                val b = ((p00 and 0xFF) * w00 +
                    (p10 and 0xFF) * w10 +
                    (p01 and 0xFF) * w01 +
                    (p11 and 0xFF) * w11).toInt().coerceIn(0, 255)

                out[dstRow + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return RgbFrame(dstW, dstH, out)
    }
}

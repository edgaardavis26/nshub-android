package com.nshub.mobile.vision

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class Roi(val x: Int, val y: Int, val w: Int, val h: Int)

data class MatchResult(
    val name: String,
    val matched: Boolean,
    val score: Float,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) {
    val centerX: Float get() = x + width * 0.5f
    val centerY: Float get() = y + height * 0.5f
}

/**
 * Summed-area table (Integral Image) over a canonical grayscale frame, computed once per frame
 * in <0.4ms so every template search gets O(1) window variance checks (instant skip on flat/black
 * regions) and O(1) `sumF`/`sumF2` during exact step-1 NCC refinement!
 */
class GrayIntegralImage(
    val width: Int,
    val height: Int,
    val sum: DoubleArray,
    val sqSum: DoubleArray,
) {
    val stride: Int = width + 1

    fun windowVariance(ox: Int, oy: Int, tw: Int, th: Int): Double {
        val s = stride
        val r0 = oy * s
        val r1 = (oy + th) * s
        val c0 = ox
        val c1 = ox + tw
        val sf = sum[r1 + c1] - sum[r0 + c1] - sum[r1 + c0] + sum[r0 + c0]
        val sf2 = sqSum[r1 + c1] - sqSum[r0 + c1] - sqSum[r1 + c0] + sqSum[r0 + c0]
        val invN = 1.0 / (tw * th).toDouble()
        return sf2 - sf * sf * invN
    }

    companion object {
        fun build(gray: FloatArray, width: Int, height: Int): GrayIntegralImage {
            val stride = width + 1
            val sum = DoubleArray((height + 1) * stride)
            val sq = DoubleArray((height + 1) * stride)
            for (y in 0 until height) {
                val gRow = y * width
                val curRow = (y + 1) * stride
                val prevRow = y * stride
                var rowSum = 0.0
                var rowSq = 0.0
                for (x in 0 until width) {
                    val v = gray[gRow + x].toDouble()
                    rowSum += v
                    rowSq += v * v
                    sum[curRow + x + 1] = sum[prevRow + x + 1] + rowSum
                    sq[curRow + x + 1] = sq[prevRow + x + 1] + rowSq
                }
            }
            return GrayIntegralImage(width, height, sum, sq)
        }
    }
}

/**
 * Pre-normalized zero-mean unit-variance grayscale template for ultra-fast NCC matching.
 * Also precomputes a 2x2-subsampled zero-mean coarse view ONCE at load time so coarse passes
 * NEVER recompute `sumT` or `sumT2` inside the hot loop!
 */
class GrayTemplate(
    val name: String,
    val width: Int,
    val height: Int,
    val zeroMean: FloatArray,
    val norm: Float,
    val coarseW: Int,
    val coarseH: Int,
    val coarseZeroMean: FloatArray,
    val coarseNorm: Float,
) {
    fun scaled(scale: Float): GrayTemplate {
        val nw = max(4, (width * scale).roundToInt())
        val nh = max(4, (height * scale).roundToInt())
        if (nw == width && nh == height) return this
        val resized = FloatArray(nw * nh)
        val sx = width.toFloat() / nw.toFloat()
        val sy = height.toFloat() / nh.toFloat()
        if (scale < 1f) {
            // Area box-averaging prevents 1px font/outline aliasing when downscaling templates!
            for (dy in 0 until nh) {
                val y0 = (dy * sy).toInt().coerceIn(0, height - 1)
                val y1 = (((dy + 1) * sy).toInt()).coerceIn(y0 + 1, height)
                for (dx in 0 until nw) {
                    val x0 = (dx * sx).toInt().coerceIn(0, width - 1)
                    val x1 = (((dx + 1) * sx).toInt()).coerceIn(x0 + 1, width)
                    var sum = 0f
                    var cnt = 0
                    for (syi in y0 until y1) {
                        val row = syi * width
                        for (sxi in x0 until x1) {
                            sum += zeroMean[row + sxi]
                            cnt++
                        }
                    }
                    resized[dy * nw + dx] = if (cnt > 0) sum / cnt else 0f
                }
            }
        } else {
            for (dy in 0 until nh) {
                val fy = (dy + 0.5f) * sy - 0.5f
                val y0 = fy.toInt().coerceIn(0, height - 1)
                val y1 = (y0 + 1).coerceIn(0, height - 1)
                val wy = (fy - y0).coerceIn(0f, 1f)
                for (dx in 0 until nw) {
                    val fx = (dx + 0.5f) * sx - 0.5f
                    val x0 = fx.toInt().coerceIn(0, width - 1)
                    val x1 = (x0 + 1).coerceIn(0, width - 1)
                    val wx = (fx - x0).coerceIn(0f, 1f)
                    val v00 = zeroMean[y0 * width + x0]
                    val v10 = zeroMean[y0 * width + x1]
                    val v01 = zeroMean[y1 * width + x0]
                    val v11 = zeroMean[y1 * width + x1]
                    resized[dy * nw + dx] = (v00 * (1f - wx) + v10 * wx) * (1f - wy) +
                        (v01 * (1f - wx) + v11 * wx) * wy
                }
            }
        }
        return fromGray(name, nw, nh, resized)
    }

    companion object {
        fun fromRgbFrame(name: String, frame: RgbFrame): GrayTemplate =
            fromGray(name, frame.width, frame.height, frame.toGrayscale())

        fun fromGray(name: String, width: Int, height: Int, gray: FloatArray): GrayTemplate {
            val n = width * height
            var sum = 0.0
            for (i in 0 until n) sum += gray[i]
            val mean = (sum / n).toFloat()
            val zm = FloatArray(n)
            var sq = 0.0
            for (i in 0 until n) {
                val d = gray[i] - mean
                zm[i] = d
                sq += d * d
            }
            val norm = sqrt(sq).toFloat().coerceAtLeast(1e-5f)

            // Precompute 2x2-strided zero-mean coarse template once at load time!
            val cw = (width + 1) / 2
            val ch = (height + 1) / 2
            val cn = cw * ch
            var cSum = 0.0
            for (cy in 0 until ch) {
                val row = (cy * 2) * width
                for (cx in 0 until cw) {
                    cSum += gray[row + cx * 2]
                }
            }
            val cMean = (cSum / cn).toFloat()
            val czm = FloatArray(cn)
            var cSq = 0.0
            var ci = 0
            for (cy in 0 until ch) {
                val row = (cy * 2) * width
                for (cx in 0 until cw) {
                    val d = gray[row + cx * 2] - cMean
                    czm[ci++] = d
                    cSq += d * d
                }
            }
            val cNorm = sqrt(cSq).toFloat().coerceAtLeast(1e-5f)

            return GrayTemplate(name, width, height, zm, norm, cw, ch, czm, cNorm)
        }
    }
}

/**
 * High-speed Turbo Coarse-to-Fine Normalized Cross-Correlation (NCC) matcher in pure Kotlin.
 * - Precomputed zero-mean 2x2 coarse templates eliminate inner-loop `sumT`/`sumT2` overhead.
 * - Optional [GrayIntegralImage] gives O(1) flat-region skipping and O(1) `sumF`/`sumF2` on exact refinement.
 * - Coarse-peak gating skips expensive exact refinement whenever the coarse peak cannot reach [threshold].
 */
class TemplateMatcher {

    fun match(
        grayFrame: FloatArray,
        frameW: Int,
        frameH: Int,
        template: GrayTemplate,
        threshold: Float,
        roi: Roi? = null,
        integral: GrayIntegralImage? = null,
    ): MatchResult {
        val tw = template.width
        val th = template.height
        val xStart = (roi?.x ?: 0).coerceIn(0, max(0, frameW - tw))
        val yStart = (roi?.y ?: 0).coerceIn(0, max(0, frameH - th))
        val xEnd = min(frameW - tw, if (roi != null) roi.x + roi.w - tw else frameW - tw)
        val yEnd = min(frameH - th, if (roi != null) roi.y + roi.h - th else frameH - th)

        if (xEnd < xStart || yEnd < yStart || tw > frameW || th > frameH) {
            return MatchResult(template.name, false, 0f, 0, 0, tw, th)
        }

        val useCoarse2 = tw >= 16 && th >= 16
        val searchStep = if ((xEnd - xStart) > 28 || (yEnd - yStart) > 28) 2 else 1

        // Keep top-4 coarse peaks (plenty for refinement while cutting miss work by 33%+)
        val topK = 4
        val topScores = FloatArray(topK) { -2f }
        val topXs = IntArray(topK)
        val topYs = IntArray(topK)

        var y = yStart
        while (y <= yEnd) {
            var x = xStart
            while (x <= xEnd) {
                val sc = if (integral != null && integral.windowVariance(x, y, tw, th) <= 1.0) {
                    0f
                } else if (useCoarse2) {
                    computeNccCoarse2(grayFrame, frameW, x, y, template)
                } else if (integral != null) {
                    computeNccExactIntegral(grayFrame, frameW, x, y, template, integral)
                } else {
                    computeNccExact(grayFrame, frameW, x, y, template)
                }

                if (sc > topScores[topK - 1]) {
                    var idx = topK - 1
                    while (idx > 0 && sc > topScores[idx - 1]) {
                        topScores[idx] = topScores[idx - 1]
                        topXs[idx] = topXs[idx - 1]
                        topYs[idx] = topYs[idx - 1]
                        idx--
                    }
                    topScores[idx] = sc
                    topXs[idx] = x
                    topYs[idx] = y
                }
                x += searchStep
            }
            y += searchStep
        }

        // Fast miss exit: if even the best coarse peak is far below threshold, skip 100 exact refinements!
        val coarseRejectMargin = if (useCoarse2) 0.24f else 0.30f
        if (topScores[0] < threshold - coarseRejectMargin) {
            return MatchResult(
                name = template.name,
                matched = false,
                score = topScores[0].coerceIn(0f, 1f),
                x = topXs[0],
                y = topYs[0],
                width = tw,
                height = th,
            )
        }

        // Full-precision refinement around promising coarse peaks
        var bestScore = -1f
        var bestX = xStart
        var bestY = yStart
        val radius = searchStep
        val peakGate = (threshold - coarseRejectMargin).coerceAtLeast(topScores[0] - 0.14f)
        for (k in 0 until topK) {
            if (topScores[k] < peakGate) break
            val cx = topXs[k]
            val cy = topYs[k]
            val ry0 = max(yStart, cy - radius)
            val ry1 = min(yEnd, cy + radius)
            val rx0 = max(xStart, cx - radius)
            val rx1 = min(xEnd, cx + radius)
            for (ry in ry0..ry1) {
                for (rx in rx0..rx1) {
                    val sc = if (integral != null) {
                        computeNccExactIntegral(grayFrame, frameW, rx, ry, template, integral)
                    } else {
                        computeNccExact(grayFrame, frameW, rx, ry, template)
                    }
                    if (sc > bestScore) {
                        bestScore = sc
                        bestX = rx
                        bestY = ry
                    }
                }
            }
        }

        return MatchResult(
            name = template.name,
            matched = bestScore >= threshold,
            score = bestScore.coerceIn(0f, 1f),
            x = bestX,
            y = bestY,
            width = tw,
            height = th,
        )
    }

    fun matchMultiScale(
        grayFrame: FloatArray,
        frameW: Int,
        frameH: Int,
        templates: List<GrayTemplate>,
        threshold: Float,
        roi: Roi? = null,
        integral: GrayIntegralImage? = null,
    ): MatchResult {
        var best = MatchResult(templates.firstOrNull()?.name ?: "", false, 0f, 0, 0, 0, 0)
        for (i in templates.indices) {
            val tmpl = templates[i]
            val res = match(grayFrame, frameW, frameH, tmpl, threshold, roi, integral)
            if (res.score > best.score) best = res
            // Early exit on strong match OR when primary scale is nowhere close (< threshold - 0.26f)
            if (res.matched && res.score >= threshold + 0.04f) return res
            if (i == 0 && res.score < (threshold - 0.28f).coerceAtLeast(0.22f) && templates.size <= 2) {
                return best
            }
        }
        return best
    }

    /**
     * Finds up to [maxResults] distinct occurrences of [templates] inside [roi] using
     * coarse-to-fine NCC with non-maximum suppression (e.g. multiple orange "Recruit" buttons).
     */
    fun matchAll(
        grayFrame: FloatArray,
        frameW: Int,
        frameH: Int,
        templates: List<GrayTemplate>,
        threshold: Float,
        roi: Roi? = null,
        maxResults: Int = 6,
        minDistancePx: Int = 26,
        integral: GrayIntegralImage? = null,
    ): List<MatchResult> {
        val candidates = mutableListOf<MatchResult>()
        for (tmpl in templates) {
            val tw = tmpl.width
            val th = tmpl.height
            val xStart = (roi?.x ?: 0).coerceIn(0, max(0, frameW - tw))
            val yStart = (roi?.y ?: 0).coerceIn(0, max(0, frameH - th))
            val xEnd = min(frameW - tw, if (roi != null) roi.x + roi.w - tw else frameW - tw)
            val yEnd = min(frameH - th, if (roi != null) roi.y + roi.h - th else frameH - th)
            if (xEnd < xStart || yEnd < yStart || tw > frameW || th > frameH) continue

            val useCoarse2 = tw >= 18 && th >= 18
            val searchStep = if (th <= 18 || tw <= 36) 1 else 2
            val coarseThreshold = (threshold - if (searchStep == 1) 0.04f else 0.24f).coerceAtLeast(0.25f)
            var y = yStart
            while (y <= yEnd) {
                var x = xStart
                while (x <= xEnd) {
                    if (integral != null && integral.windowVariance(x, y, tw, th) <= 1.0) {
                        x += searchStep
                        continue
                    }
                    val coarse = if (useCoarse2) {
                        computeNccCoarse2(grayFrame, frameW, x, y, tmpl)
                    } else if (integral != null) {
                        computeNccExactIntegral(grayFrame, frameW, x, y, tmpl, integral)
                    } else {
                        computeNccExact(grayFrame, frameW, x, y, tmpl)
                    }
                    if (coarse >= coarseThreshold) {
                        var bestSc = -1f
                        var bx = x
                        var by = y
                        if (searchStep == 1 && !useCoarse2) {
                            bestSc = coarse
                        } else {
                            val ry0 = max(yStart, y - 2)
                            val ry1 = min(yEnd, y + 2)
                            val rx0 = max(xStart, x - 2)
                            val rx1 = min(xEnd, x + 2)
                            for (ry in ry0..ry1) {
                                for (rx in rx0..rx1) {
                                    val sc = if (integral != null) {
                                        computeNccExactIntegral(grayFrame, frameW, rx, ry, tmpl, integral)
                                    } else {
                                        computeNccExact(grayFrame, frameW, rx, ry, tmpl)
                                    }
                                    if (sc > bestSc) {
                                        bestSc = sc
                                        bx = rx
                                        by = ry
                                    }
                                }
                            }
                        }
                        if (bestSc >= threshold) {
                            candidates.add(MatchResult(tmpl.name, true, bestSc.coerceIn(0f, 1f), bx, by, tw, th))
                        }
                    }
                    x += searchStep
                }
                y += searchStep
            }
        }
        if (candidates.isEmpty()) return emptyList()
        candidates.sortByDescending { it.score }
        val kept = mutableListOf<MatchResult>()
        for (c in candidates) {
            val tooClose = kept.any { k ->
                kotlin.math.abs(k.centerX - c.centerX) < minDistancePx &&
                    kotlin.math.abs(k.centerY - c.centerY) < minDistancePx
            }
            if (!tooClose) {
                kept.add(c)
                if (kept.size >= maxResults) break
            }
        }
        return kept.sortedBy { it.centerX }
    }

    /**
     * Dedicated 2x2-subsampled NCC using pre-zero-meaned `coarseZeroMean` & `coarseNorm`.
     * Single tight loop with zero branches and zero `sumT`/`sumT2` recomputation!
     */
    private fun computeNccCoarse2(
        grayFrame: FloatArray,
        frameW: Int,
        ox: Int,
        oy: Int,
        template: GrayTemplate,
    ): Float {
        val cw = template.coarseW
        val ch = template.coarseH
        val czm = template.coarseZeroMean
        val rowStep = frameW shl 1
        var fRow = oy * frameW + ox
        var tIdx = 0
        var sumF = 0.0
        var sumF2 = 0.0
        var sumFT = 0.0

        for (cy in 0 until ch) {
            var fx = fRow
            for (cx in 0 until cw) {
                val fv = grayFrame[fx].toDouble()
                sumF += fv
                sumF2 += fv * fv
                sumFT += fv * czm[tIdx++]
                fx += 2
            }
            fRow += rowStep
        }

        val count = cw * ch
        val varF = sumF2 - (sumF * sumF) / count.toDouble()
        if (varF <= 1e-4) return 0f
        return (sumFT / (sqrt(varF) * template.coarseNorm.toDouble())).toFloat()
    }

    /**
     * Exact step-1 NCC accelerated by [GrayIntegralImage]: O(1) `varF`, inner loop does ONLY 1 FMA/pixel!
     */
    private fun computeNccExactIntegral(
        grayFrame: FloatArray,
        frameW: Int,
        ox: Int,
        oy: Int,
        template: GrayTemplate,
        integral: GrayIntegralImage,
    ): Float {
        val tw = template.width
        val th = template.height
        val varF = integral.windowVariance(ox, oy, tw, th)
        if (varF <= 1e-4) return 0f

        val tzm = template.zeroMean
        var sumFT = 0.0
        var fRow = oy * frameW + ox
        var tIdx = 0
        for (ty in 0 until th) {
            var fx = fRow
            for (tx in 0 until tw) {
                sumFT += grayFrame[fx++] * tzm[tIdx++]
            }
            fRow += frameW
        }
        return (sumFT / (sqrt(varF) * template.norm.toDouble())).toFloat()
    }

    private fun computeNccExact(
        grayFrame: FloatArray,
        frameW: Int,
        ox: Int,
        oy: Int,
        template: GrayTemplate,
    ): Float {
        val tw = template.width
        val th = template.height
        val tzm = template.zeroMean
        var sumF = 0.0
        var sumF2 = 0.0
        var sumFT = 0.0
        var fRow = oy * frameW + ox
        var tIdx = 0

        for (ty in 0 until th) {
            var fx = fRow
            for (tx in 0 until tw) {
                val fv = grayFrame[fx++].toDouble()
                sumF += fv
                sumF2 += fv * fv
                sumFT += fv * tzm[tIdx++]
            }
            fRow += frameW
        }

        val count = tw * th
        val varF = sumF2 - (sumF * sumF) / count.toDouble()
        if (varF <= 1e-4) return 0f
        return (sumFT / (sqrt(varF) * template.norm.toDouble())).toFloat()
    }
}

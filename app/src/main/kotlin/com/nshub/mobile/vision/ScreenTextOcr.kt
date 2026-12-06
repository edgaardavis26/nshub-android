package com.nshub.mobile.vision

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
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

fun interface ScreenTextOcr {
    fun recognizeLines(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
    ): List<OcrLine>
}

object NoOpScreenTextOcr : ScreenTextOcr {
    override fun recognizeLines(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
    ): List<OcrLine> = emptyList()
}

/**
 * Offline on-device Google ML Kit OCR for reading Ninja Saga Android Roboto mission titles,
 * page counters ("7/7"), and "This is the last page." banners at full capture clarity.
 */
class MlKitScreenTextOcr : ScreenTextOcr {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    override fun recognizeLines(
        fullScreen: RgbFrame,
        viewport: StageViewport,
        canonicalRoi: Roi,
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
        val bmp = Bitmap.createBitmap(pixels, cw, ch, Bitmap.Config.ARGB_8888)
        return try {
            val image = InputImage.fromBitmap(bmp, 0)
            val result = Tasks.await(recognizer.process(image), 800L, TimeUnit.MILLISECONDS)
            val out = mutableListOf<OcrLine>()
            val scaleX = canonicalRoi.w.toFloat() / cw.toFloat()
            val scaleY = canonicalRoi.h.toFloat() / ch.toFloat()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val txt = line.text.trim()
                    if (txt.isEmpty()) continue
                    out.add(
                        OcrLine(
                            text = txt,
                            left = canonicalRoi.x + box.left * scaleX,
                            top = canonicalRoi.y + box.top * scaleY,
                            right = canonicalRoi.x + box.right * scaleX,
                            bottom = canonicalRoi.y + box.bottom * scaleY,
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
 * Font-agnostic fuzzy matcher for Ninja Saga mission titles and Mission Scroll page status.
 */
object MissionOcrParser {
    private val NON_ALNUM = Regex("[^a-z0-9\\s]")
    private val SPACES = Regex("\\s+")
    private val PAGE_RATIO = Regex("\\b(\\d{1,2})\\s*/\\s*(\\d{1,2})\\b")
    private val STOP_WORDS = setOf("the", "of", "in", "on", "to", "a", "an", "from", "for", "mission", "grade")

    fun normalize(raw: String): String = raw
        .lowercase()
        .replace('\'', ' ')
        .replace('’', ' ')
        .replace(NON_ALNUM, " ")
        .replace(SPACES, " ")
        .trim()

    fun findMatchingMissionLine(lines: List<OcrLine>, targetTitle: String): OcrLine? {
        val normTarget = normalize(targetTitle)
        if (normTarget.length < 3) return null
        val targetTokens = normTarget.split(" ").filter { it.length >= 2 }
        val keyTokens = targetTokens.filter { it.length >= 3 && it !in STOP_WORDS }.ifEmpty { targetTokens }
        if (keyTokens.isEmpty()) return null

        var bestLine: OcrLine? = null
        var bestScore = 0f

        for (line in lines) {
            // Only consider lines inside the mission row vertical band (ignore top "last page" banner & bottom page counter)
            if (line.centerY < 48f || line.centerY > 215f) continue
            val normLine = normalize(line.text)
            if (normLine.length < 3) continue
            if (normLine.contains("last page") || normLine.contains("grade a") || normLine.contains("grade b") || normLine.contains("grade c") || normLine.contains("grade s")) {
                continue
            }

            // Direct substring match
            if (normLine.contains(normTarget) || normTarget.contains(normLine) && normLine.length >= normTarget.length * 0.7) {
                return line
            }

            val lineTokens = normLine.split(" ").filter { it.isNotEmpty() }
            var matchedKeys = 0
            for (kt in keyTokens) {
                if (normLine.contains(kt) || lineTokens.any { tokenSimilarity(it, kt) >= 0.75f }) {
                    matchedKeys++
                }
            }
            val ratio = matchedKeys.toFloat() / keyTokens.size.toFloat()
            if (ratio >= 0.75f && ratio > bestScore) {
                bestScore = ratio
                bestLine = line
            }
        }
        return bestLine
    }

    /**
     * Parses page ratio `cur/total` (e.g. `6/7` or `7/7`) from OCR lines.
     */
    fun parsePageRatio(lines: List<OcrLine>): Pair<Int, Int>? {
        for (line in lines) {
            val m = PAGE_RATIO.find(line.text) ?: continue
            val cur = m.groupValues[1].toIntOrNull() ?: continue
            val total = m.groupValues[2].toIntOrNull() ?: continue
            if (cur in 1..30 && total in 2..30 && cur <= total) {
                return cur to total
            }
        }
        return null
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

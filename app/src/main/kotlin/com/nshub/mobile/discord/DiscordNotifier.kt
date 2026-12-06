package com.nshub.mobile.discord

import android.graphics.Bitmap
import com.nshub.mobile.BuildConfig
import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.engine.RunnerMetrics
import com.nshub.mobile.engine.XpProgressTracker
import com.nshub.mobile.vision.RgbFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Pure-Kotlin Discord Webhook notifier with optional live JPEG screenshot attachment.
 * Zero extra dependencies — uses standard HttpURLConnection + Android Bitmap JPEG compression.
 */
object DiscordNotifier {

    private const val USER_AGENT = "NSHUB-Mobile/${BuildConfig.VERSION_NAME}"

    fun encodeFrameToJpeg(frame: RgbFrame?, maxWidth: Int = 860, quality: Int = 78): ByteArray? {
        if (frame == null || frame.width <= 0 || frame.height <= 0) return null
        return try {
            val src = Bitmap.createBitmap(frame.argb, frame.width, frame.height, Bitmap.Config.ARGB_8888)
            val target = if (frame.width > maxWidth) {
                val h = ((frame.height.toFloat() / frame.width.toFloat()) * maxWidth).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(src, maxWidth, h, true).also { src.recycle() }
            } else {
                src
            }
            val out = ByteArrayOutputStream()
            target.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), out)
            target.recycle()
            out.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun resolveChannelIdFromWebhook(webhookUrl: String): String = withContext(Dispatchers.IO) {
        val url = webhookUrl.trim()
        if (!url.startsWith("https://")) return@withContext ""
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            val body = if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
            conn.disconnect()
            if (body.isBlank()) "" else JSONObject(body).optString("channel_id", "").trim()
        } catch (_: Throwable) {
            ""
        }
    }

    suspend fun sendWebhookEmbed(
        webhookUrl: String,
        title: String,
        description: String,
        color: Int = 0x38BDF8,
        jpegBytes: ByteArray? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val url = webhookUrl.trim()
        if (!url.startsWith("https://")) {
            return@withContext Result.failure(IllegalArgumentException("Webhook URL tidak valid"))
        }
        try {
            val embed = JSONObject().apply {
                put("title", title)
                put("description", description)
                put("color", color)
                if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                    put("image", JSONObject().put("url", "attachment://screenshot.jpg"))
                }
            }
            val payload = JSONObject().apply {
                put("username", "NSHUB Mobile")
                put("embeds", JSONArray().put(embed))
            }

            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", USER_AGENT)
            }

            if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                val boundary = "----NshubBoundary${UUID.randomUUID().toString().replace("-", "")}"
                conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                conn.outputStream.use { os ->
                    val partJson = buildString {
                        append("--").append(boundary).append("\r\n")
                        append("Content-Disposition: form-data; name=\"payload_json\"\r\n")
                        append("Content-Type: application/json\r\n\r\n")
                        append(payload.toString())
                        append("\r\n")
                        append("--").append(boundary).append("\r\n")
                        append("Content-Disposition: form-data; name=\"files[0]\"; filename=\"screenshot.jpg\"\r\n")
                        append("Content-Type: image/jpeg\r\n\r\n")
                    }
                    os.write(partJson.toByteArray(Charsets.UTF_8))
                    os.write(jpegBytes)
                    os.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                }
            } else {
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { os ->
                    os.write(payload.toString().toByteArray(Charsets.UTF_8))
                }
            }

            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) {
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("Discord HTTP $code"))
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun formatStatusDescription(
        config: BotConfig,
        metrics: RunnerMetrics,
        running: Boolean,
        extraNote: String? = null,
    ): String {
        val xp = metrics.xpProgress
        val lvLine = if (xp.currentLevel != null) {
            val pctStr = xp.xpPercent?.let { String.format("%.1f%%", it) } ?: "--"
            val curStr = xp.currentXp?.let { XpProgressTracker.formatCompactXp(it) } ?: "?"
            val maxStr = xp.maxXp?.let { XpProgressTracker.formatCompactXp(it) } ?: "?"
            val etaStr = if (xp.targetLevel != null) {
                val runsPart = xp.runsRemainingToTarget?.let { "~${it} run" } ?: ""
                val timePart = xp.etaSeconds?.let { XpProgressTracker.formatDurationShort(it) } ?: "--"
                " → **Lv ${xp.targetLevel}** ($runsPart · ETA $timePart)"
            } else {
                ""
            }
            "**Level:** Lv ${xp.currentLevel} (`$curStr / $maxStr` · $pctStr)$etaStr"
        } else {
            "**Level:** Menunggu pembacaan HUD..."
        }
        val avgStr = XpProgressTracker.formatDurationShort(metrics.avgRunSeconds)
        val xphStr = if (metrics.xpPerHour > 0) XpProgressTracker.formatCompactXp(metrics.xpPerHour.toLong()) + "/jam" else "--"
        val teamStr = metrics.teamCount?.let { "$it/${metrics.teamMax}" } ?: "--"
        val statusBadge = if (running) "🟢 AKTIF" else "⏸️ JEDA"
        return buildString {
            if (!extraNote.isNullOrBlank()) {
                append(extraNote).append("\n\n")
            }
            append("**Status:** $statusBadge | **Misi:** ${config.missionMode.label}\n")
            append("**Preset:** ${config.combatPreset.label}\n")
            append("$lvLine\n")
            append("**Misi Selesai:** `${metrics.runsCompleted}x` | **Rata-rata:** `$avgStr` | **XP/Jam:** `$xphStr`\n")
            append("**Team:** `$teamStr` | **Recovery:** `${metrics.recoveriesCount}x`\n")
            append("**Aksi Terakhir:** `${metrics.lastAction}`")
        }
    }
}

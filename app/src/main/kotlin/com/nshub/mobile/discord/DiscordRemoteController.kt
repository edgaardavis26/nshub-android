package com.nshub.mobile.discord

import com.nshub.mobile.BuildConfig
import com.nshub.mobile.config.BotConfig
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.config.RecruitMode
import com.nshub.mobile.engine.RunnerMetrics
import com.nshub.mobile.vision.RgbFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class DiscordCommandReply(
    val title: String,
    val description: String,
    val color: Int = 0x38BDF8,
    val includeScreenshot: Boolean = false,
)

interface DiscordRemoteCallbacks {
    fun currentConfig(): BotConfig
    fun updateConfig(transform: BotConfig.() -> BotConfig)
    fun currentMetrics(): RunnerMetrics
    fun isRunning(): Boolean
    fun isDimActive(): Boolean
    fun setRunning(running: Boolean)
    fun setDim(enabled: Boolean)
    fun triggerReconnect()
    fun requestStopService()
    fun captureLatestFrame(): RgbFrame?
}

/**
 * Pure-Kotlin Discord Bot REST polling controller so the user can monitor & control
 * NSHUB Mobile directly from their Discord channel (`!status`, `!ss`, `!on`, `!off`,
 * `!mission`, `!recruit`, `!dim`, `!target`, `!reconnect`, `!stop`).
 */
class DiscordRemoteController(
    private val scope: CoroutineScope,
    private val callbacks: DiscordRemoteCallbacks,
) {
    private var pollJob: Job? = null
    private var lastMessageId: String? = null
    private var resolvedChannelId: String = ""

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val cfg = callbacks.currentConfig()
                val token = cfg.discordBotToken.trim()
                if (!cfg.discordRemoteEnabled || token.isEmpty()) {
                    delay(3500L)
                    continue
                }

                var channelId = cfg.discordChannelId.trim()
                if (channelId.isEmpty()) {
                    if (resolvedChannelId.isEmpty() && cfg.discordWebhookUrl.isNotBlank()) {
                        resolvedChannelId = DiscordNotifier.resolveChannelIdFromWebhook(cfg.discordWebhookUrl)
                    }
                    channelId = resolvedChannelId
                }
                if (channelId.isEmpty()) {
                    delay(5000L)
                    continue
                }

                try {
                    val waitMs = pollOnce(channelId, token)
                    delay(waitMs.coerceAtLeast(3500L))
                } catch (_: Throwable) {
                    delay(6000L)
                }
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun pollOnce(channelId: String, botToken: String): Long {
        val afterParam = lastMessageId?.let { "&after=$it" } ?: ""
        val url = "$DISCORD_API_BASE/channels/$channelId/messages?limit=8$afterParam"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 10_000
            setRequestProperty("Authorization", "Bot $botToken")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        val code = conn.responseCode
        if (code == 429) {
            val retryAfterSec = conn.getHeaderField("Retry-After")?.toDoubleOrNull() ?: 5.0
            conn.disconnect()
            return (retryAfterSec * 1000.0).toLong().coerceAtLeast(4000L)
        }
        if (code !in 200..299) {
            conn.disconnect()
            return 6000L
        }
        val raw = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()

        val arr = JSONArray(raw)
        if (arr.length() == 0) return 4000L

        // First poll seeds watermark so we never replay old historical commands
        if (lastMessageId == null) {
            lastMessageId = arr.getJSONObject(0).optString("id", "").takeIf { it.isNotEmpty() }
            return 4000L
        }

        // Process oldest -> newest
        val messages = mutableListOf<JSONObject>()
        for (i in arr.length() - 1 downTo 0) {
            messages.add(arr.getJSONObject(i))
        }
        for (msg in messages) {
            val id = msg.optString("id", "")
            if (id.isNotEmpty()) lastMessageId = id
            val author = msg.optJSONObject("author")
            if (author?.optBoolean("bot", false) == true) continue
            val content = msg.optString("content", "").trim()
            if (!content.startsWith("!")) continue

            val reply = executeCommand(content, callbacks) ?: continue
            val jpeg = if (reply.includeScreenshot) {
                DiscordNotifier.encodeFrameToJpeg(callbacks.captureLatestFrame())
            } else {
                null
            }
            sendChannelEmbed(channelId, botToken, reply, jpeg)
        }
        return 4000L
    }

    private suspend fun sendChannelEmbed(
        channelId: String,
        botToken: String,
        reply: DiscordCommandReply,
        jpegBytes: ByteArray?,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val embed = JSONObject().apply {
                put("title", reply.title)
                put("description", reply.description)
                put("color", reply.color)
                if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                    put("image", JSONObject().put("url", "attachment://screenshot.jpg"))
                }
            }
            val payload = JSONObject().apply {
                put("embeds", JSONArray().put(embed))
            }
            val conn = (URL("$DISCORD_API_BASE/channels/$channelId/messages").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Authorization", "Bot $botToken")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                val boundary = "----NshubBot${UUID.randomUUID().toString().replace("-", "")}"
                conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                conn.outputStream.use { os ->
                    val hdr = buildString {
                        append("--").append(boundary).append("\r\n")
                        append("Content-Disposition: form-data; name=\"payload_json\"\r\n")
                        append("Content-Type: application/json\r\n\r\n")
                        append(payload.toString())
                        append("\r\n--").append(boundary).append("\r\n")
                        append("Content-Disposition: form-data; name=\"files[0]\"; filename=\"screenshot.jpg\"\r\n")
                        append("Content-Type: image/jpeg\r\n\r\n")
                    }
                    os.write(hdr.toByteArray(Charsets.UTF_8))
                    os.write(jpegBytes)
                    os.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                }
            } else {
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { os ->
                    os.write(payload.toString().toByteArray(Charsets.UTF_8))
                }
            }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private const val DISCORD_API_BASE = "https://discord.com/api/v10"
        private const val USER_AGENT = "NSHUB-Mobile/${BuildConfig.VERSION_NAME}"

        /**
         * Pure command dispatcher — directly unit-testable without network calls.
         */
        fun executeCommand(rawText: String, cb: DiscordRemoteCallbacks): DiscordCommandReply? {
            val trimmed = rawText.trim()
            if (!trimmed.startsWith("!")) return null
            val parts = trimmed.split(Regex("\\s+"))
            val cmd = parts[0].lowercase()
            val args = parts.drop(1)

            return when (cmd) {
                "!help", "!menu", "!commands" -> DiscordCommandReply(
                    title = "🤖 Perintah Remote NSHUB Mobile",
                    description = buildString {
                        append("`!status` — Lihat Level, XP%, ETA, Run, XP/Jam & Team\n")
                        append("`!ss` — Ambil screenshot layar HP live\n")
                        append("`!on` / `!off` — Mulai atau jeda farming di HP\n")
                        append("`!mission <lw|temple|cats|assassins|blacksmith|rock|battle>` — Ganti misi\n")
                        append("`!recruit <on|off|smart|manual>` — Atur Auto-Recruit 2 teman\n")
                        append("`!target <level|off>` — Atur Target Level & Auto-Stop\n")
                        append("`!dim <on|off>` — Redupkan/terangkan layar HP\n")
                        append("`!reconnect` — Reset fase & pemicu Auto-Reconnect\n")
                        append("`!stop` — Matikan bot & tutup Floating HUD")
                    },
                    color = 0x38BDF8,
                )

                "!status", "!info" -> DiscordCommandReply(
                    title = "📊 Status NSHUB Mobile v${BuildConfig.VERSION_NAME}",
                    description = DiscordNotifier.formatStatusDescription(
                        config = cb.currentConfig(),
                        metrics = cb.currentMetrics(),
                        running = cb.isRunning(),
                    ),
                    color = if (cb.isRunning()) 0x10B981 else 0xF59E0B,
                )

                "!ss", "!screenshot" -> DiscordCommandReply(
                    title = "📸 Screenshot Live HP — NSHUB Mobile",
                    description = DiscordNotifier.formatStatusDescription(
                        config = cb.currentConfig(),
                        metrics = cb.currentMetrics(),
                        running = cb.isRunning(),
                    ),
                    color = if (cb.isRunning()) 0x10B981 else 0xF59E0B,
                    includeScreenshot = true,
                )

                "!on", "!start", "!resume" -> {
                    cb.setRunning(true)
                    DiscordCommandReply(
                        title = "▶️ NSHUB Mobile Dinyalakan",
                        description = "Farming dilanjutkan pada misi **${cb.currentConfig().missionMode.label}**.",
                        color = 0x10B981,
                    )
                }

                "!off", "!pause" -> {
                    cb.setRunning(false)
                    DiscordCommandReply(
                        title = "⏸️ NSHUB Mobile Dijeda",
                        description = "Bot di-pause. Ketik `!on` untuk melanjutkan kembali.",
                        color = 0xF59E0B,
                    )
                }

                "!dim" -> {
                    val sub = args.firstOrNull()?.lowercase()
                    val next = when (sub) {
                        "on", "1", "ya" -> true
                        "off", "0", "mati" -> false
                        else -> !cb.isDimActive()
                    }
                    cb.setDim(next)
                    DiscordCommandReply(
                        title = if (next) "🌙 Layar Diredupkan" else "☀️ Layar Diterangkan",
                        description = "Mode hemat baterai layar: **${if (next) "ON" else "OFF"}**.",
                        color = 0x6366F1,
                    )
                }

                "!recruit" -> {
                    val sub = args.firstOrNull()?.lowercase().orEmpty()
                    when (sub) {
                        "on" -> cb.updateConfig { copy(autoRecruitFriends = true) }
                        "off" -> cb.updateConfig { copy(autoRecruitFriends = false) }
                        "smart" -> cb.updateConfig { copy(autoRecruitFriends = true, recruitMode = RecruitMode.SMART) }
                        "manual" -> cb.updateConfig { copy(autoRecruitFriends = true, recruitMode = RecruitMode.MANUAL) }
                        else -> cb.updateConfig { copy(autoRecruitFriends = !autoRecruitFriends) }
                    }
                    val updated = cb.currentConfig()
                    DiscordCommandReply(
                        title = "👥 Pengaturan Auto-Recruit Diperbarui",
                        description = "Auto-Recruit: **${if (updated.autoRecruitFriends) "ON (${updated.recruitMode.name})" else "OFF"}**",
                        color = 0x38BDF8,
                    )
                }

                "!mission" -> {
                    val alias = args.firstOrNull()
                    val mode = MissionMode.fromAlias(alias)
                    if (mode == null) {
                        DiscordCommandReply(
                            title = "⚠️ Misi Tidak Dikenal",
                            description = "Gunakan: `!mission lw`, `temple`, `cats`, `assassins`, `blacksmith`, `rock`, atau `battle`.",
                            color = 0xF59E0B,
                        )
                    } else {
                        cb.updateConfig { copy(missionMode = mode) }
                        DiscordCommandReply(
                            title = "🎯 Misi Diubah",
                            description = "Target misi sekarang: **${mode.label}**.",
                            color = 0x10B981,
                        )
                    }
                }

                "!target" -> {
                    val rawArg = args.firstOrNull()?.lowercase().orEmpty()
                    if (rawArg in listOf("off", "0", "batal", "clear")) {
                        cb.updateConfig { copy(targetLevel = 0, stopAtTargetLevel = false) }
                        DiscordCommandReply(
                            title = "🎯 Target Level Dimatikan",
                            description = "Bot akan terus berjalan tanpa batas level (ETA otomatis ke level berikutnya).",
                            color = 0x38BDF8,
                        )
                    } else {
                        val lv = rawArg.toIntOrNull()
                        if (lv == null || lv !in 2..100) {
                            DiscordCommandReply(
                                title = "⚠️ Format Salah",
                                description = "Gunakan `!target 85` atau `!target off`.",
                                color = 0xF59E0B,
                            )
                        } else {
                            cb.updateConfig { copy(targetLevel = lv, stopAtTargetLevel = true) }
                            DiscordCommandReply(
                                title = "🎯 Target Level Diatur: Lv $lv",
                                description = "Bot akan otomatis berhenti & melapor saat mencapai **Lv $lv**.",
                                color = 0x10B981,
                            )
                        }
                    }
                }

                "!reconnect", "!refresh" -> {
                    cb.triggerReconnect()
                    DiscordCommandReply(
                        title = "🔄 Auto-Reconnect Dipicu",
                        description = "State bot di-reset & recovery otomatis dijalankan di HP.",
                        color = 0x38BDF8,
                    )
                }

                "!stop" -> {
                    cb.requestStopService()
                    DiscordCommandReply(
                        title = "⏹️ NSHUB Mobile Dihentikan",
                        description = "Floating HUD & service farming telah ditutup.",
                        color = 0xEF4444,
                    )
                }

                else -> null
            }
        }
    }
}

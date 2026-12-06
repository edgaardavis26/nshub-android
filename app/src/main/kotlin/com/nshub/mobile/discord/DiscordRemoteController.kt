package com.nshub.mobile.discord

import android.util.Base64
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
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.UUID
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class DiscordCommandReply(
    val title: String,
    val description: String,
    val color: Int = 0x38BDF8,
    val includeScreenshot: Boolean = false,
    val includePanelButtons: Boolean = false,
    val startLiveView: Boolean? = null,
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
    fun roiReport(): String = "Belum ada data ROI."
    fun brainReport(): String = "Belum ada data Brain."
}

/**
 * Pure-Kotlin Discord Bot REST + Gateway controller for Android / Cloud VPS:
 * - Chat commands: `!help`, `!panel`, `!live [on|off]`, `!status`, `!ss`, `!roi`, `!brain`,
 *   `!on`, `!off`, `!mission`, `!recruit`, `!fleet`, `!dim`, `!target`, `!reconnect`, `!stop`
 * - Interactive `!panel` Discord buttons (via lightweight pure-stdlib Discord Gateway WebSocket)
 * - Auto-updating `!live` screenshot feed (edits one message every 8s, auto-stops after 10 min)
 */
class DiscordRemoteController(
    private val scope: CoroutineScope,
    private val callbacks: DiscordRemoteCallbacks,
) {
    private var pollJob: Job? = null
    private var gatewayJob: Job? = null
    private var lastMessageId: String? = null
    private var resolvedChannelId: String = ""

    @Volatile
    private var liveViewActive: Boolean = false

    @Volatile
    private var liveViewChannelId: String = ""

    @Volatile
    private var liveViewMessageId: String = ""

    @Volatile
    private var liveViewStartedAtMs: Long = 0L

    @Volatile
    private var liveViewLastEditAtMs: Long = 0L

    fun start() {
        if (pollJob?.isActive != true) {
            pollJob = scope.launch(Dispatchers.IO) { runRestLoop() }
        }
        if (gatewayJob?.isActive != true) {
            gatewayJob = scope.launch(Dispatchers.IO) { runGatewayButtonLoop() }
        }
    }

    fun stop() {
        liveViewActive = false
        pollJob?.cancel()
        pollJob = null
        gatewayJob?.cancel()
        gatewayJob = null
    }

    private suspend fun runRestLoop() {
        while (scope.isActive) {
            val cfg = callbacks.currentConfig()
            val token = cfg.discordBotToken.trim()
            if (!cfg.discordRemoteEnabled || token.isEmpty()) {
                liveViewActive = false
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
                maybeRefreshLiveView(token)
                delay(waitMs.coerceAtLeast(3500L))
            } catch (_: Throwable) {
                delay(6000L)
            }
        }
    }

    private suspend fun maybeRefreshLiveView(botToken: String) {
        if (!liveViewActive || liveViewChannelId.isEmpty() || liveViewMessageId.isEmpty()) return
        val now = System.currentTimeMillis()
        if ((now - liveViewStartedAtMs) > 600_000L) {
            liveViewActive = false
            return
        }
        if ((now - liveViewLastEditAtMs) < 8_000L) return
        liveViewLastEditAtMs = now
        val reply = buildPanelReply(
            callbacks,
            includeScreenshot = true,
            notice = "📺 **Live View AKTIF** · Diperbarui otomatis tiap 8d (`!live off` untuk berhenti)",
        )
        val jpeg = DiscordNotifier.encodeFrameToJpeg(callbacks.captureLatestFrame())
        val ok = sendOrEditChannelEmbed(
            url = "$DISCORD_API_BASE/channels/$liveViewChannelId/messages/$liveViewMessageId",
            method = "PATCH",
            botToken = botToken,
            reply = reply,
            jpegBytes = jpeg,
        )
        if (ok == null) {
            liveViewActive = false
        }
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

        if (lastMessageId == null) {
            lastMessageId = arr.getJSONObject(0).optString("id", "").takeIf { it.isNotEmpty() }
            return 4000L
        }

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
            val sentMsgId = sendOrEditChannelEmbed(
                url = "$DISCORD_API_BASE/channels/$channelId/messages",
                method = "POST",
                botToken = botToken,
                reply = reply,
                jpegBytes = jpeg,
            )
            when (reply.startLiveView) {
                true -> if (!sentMsgId.isNullOrEmpty() && sentMsgId != "ok") {
                    liveViewActive = true
                    liveViewChannelId = channelId
                    liveViewMessageId = sentMsgId
                    liveViewStartedAtMs = System.currentTimeMillis()
                    liveViewLastEditAtMs = liveViewStartedAtMs
                }
                false -> {
                    liveViewActive = false
                    liveViewMessageId = ""
                }
                null -> Unit
            }
        }
        return 4000L
    }

    /**
     * Lightweight pure-stdlib Discord Gateway WebSocket loop strictly for responding
     * to interactive `!panel` button clicks (no privileged Message Content intent required!).
     */
    private suspend fun runGatewayButtonLoop() {
        while (scope.isActive) {
            val cfg = callbacks.currentConfig()
            val token = cfg.discordBotToken.trim()
            if (!cfg.discordRemoteEnabled || token.isEmpty()) {
                delay(4000L)
                continue
            }
            var sock: SSLSocket? = null
            var hbJob: Job? = null
            try {
                sock = connectGatewaySocket()
                val dis = DataInputStream(sock.inputStream)
                val out = sock.outputStream
                val writeLock = Any()

                val (_, helloBytes) = readWsFrame(dis, out, writeLock)
                val hello = JSONObject(String(helloBytes, Charsets.UTF_8))
                val hbMs = hello.optJSONObject("d")?.optLong("heartbeat_interval", 41250L)?.coerceAtLeast(5000L) ?: 41250L
                var lastSeq: Int? = null

                // IDENTIFY with minimal guilds intent (1) so INTERACTION_CREATE events arrive cleanly
                val identify = JSONObject().apply {
                    put("op", 2)
                    put(
                        "d",
                        JSONObject().apply {
                            put("token", token)
                            put("intents", 1)
                            put(
                                "properties",
                                JSONObject()
                                    .put("os", "android")
                                    .put("browser", "nshub-mobile")
                                    .put("device", "nshub-mobile"),
                            )
                        },
                    )
                }
                synchronized(writeLock) { sendWsText(out, identify.toString()) }

                hbJob = scope.launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(hbMs)
                        try {
                            val hb = JSONObject().put("op", 1).put("d", lastSeq ?: JSONObject.NULL)
                            synchronized(writeLock) { sendWsText(out, hb.toString()) }
                        } catch (_: Throwable) {
                            break
                        }
                    }
                }

                while (scope.isActive && callbacks.currentConfig().discordRemoteEnabled) {
                    val (opcode, data) = readWsFrame(dis, out, writeLock)
                    if (opcode == 0x8) break // Close frame
                    if (opcode != 0x1) continue
                    val pkt = JSONObject(String(data, Charsets.UTF_8))
                    if (!pkt.isNull("s")) lastSeq = pkt.optInt("s")
                    val op = pkt.optInt("op", -1)
                    if (op == 1) {
                        val hb = JSONObject().put("op", 1).put("d", lastSeq ?: JSONObject.NULL)
                        synchronized(writeLock) { sendWsText(out, hb.toString()) }
                        continue
                    }
                    if (op == 7 || op == 9) break // Reconnect / Invalid session
                    if (op == 0 && pkt.optString("t") == "INTERACTION_CREATE") {
                        val d = pkt.optJSONObject("d") ?: continue
                        if (d.optInt("type") == 3) { // Message Component (Button click)
                            val interId = d.optString("id", "")
                            val interToken = d.optString("token", "")
                            val customId = d.optJSONObject("data")?.optString("custom_id", "").orEmpty()
                            if (interId.isNotEmpty() && interToken.isNotEmpty() && customId.isNotEmpty()) {
                                val reply = executePanelButton(customId, callbacks)
                                if (reply != null) {
                                    val jpeg = if (reply.includeScreenshot) {
                                        DiscordNotifier.encodeFrameToJpeg(callbacks.captureLatestFrame())
                                    } else {
                                        null
                                    }
                                    sendInteractionUpdate(interId, interToken, reply, jpeg)
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Silent reconnect backoff
            } finally {
                hbJob?.cancel()
                try { sock?.close() } catch (_: Throwable) {}
            }
            delay(8000L)
        }
    }

    private fun connectGatewaySocket(): SSLSocket {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sock = (factory.createSocket("gateway.discord.gg", 443) as SSLSocket).apply {
            soTimeout = 90_000
            startHandshake()
        }
        val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val req = "GET /?v=10&encoding=json HTTP/1.1\r\n" +
            "Host: gateway.discord.gg\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $wsKey\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "User-Agent: $USER_AGENT\r\n\r\n"
        sock.outputStream.write(req.toByteArray(Charsets.US_ASCII))
        sock.outputStream.flush()

        val headerBuf = ByteArrayOutputStream()
        var matched = 0
        val inp = sock.inputStream
        while (matched < 4) {
            val b = inp.read()
            if (b < 0) throw IllegalStateException("Gateway EOF")
            headerBuf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> 0
            }
        }
        val firstLine = headerBuf.toString("US-ASCII").substringBefore("\r\n")
        if (!firstLine.contains("101")) throw IllegalStateException("Handshake failed: $firstLine")
        return sock
    }

    private fun readWsFrame(dis: DataInputStream, out: OutputStream, writeLock: Any): Pair<Int, ByteArray> {
        val acc = ByteArrayOutputStream()
        var firstOpcode = -1
        while (true) {
            val b1 = dis.readUnsignedByte()
            val b2 = dis.readUnsignedByte()
            val fin = (b1 and 0x80) != 0
            val opcode = b1 and 0x0F
            val masked = (b2 and 0x80) != 0
            var len = (b2 and 0x7F).toLong()
            if (len == 126L) len = dis.readUnsignedShort().toLong()
            else if (len == 127L) len = dis.readLong()
            val mask = if (masked) ByteArray(4).also { dis.readFully(it) } else null
            val payload = ByteArray(len.toInt())
            dis.readFully(payload)
            if (mask != null) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            if (opcode == 0x9) { // Ping -> Pong
                synchronized(writeLock) { sendWsFrame(out, 0xA, payload) }
                continue
            }
            if (firstOpcode < 0) firstOpcode = opcode
            acc.write(payload)
            if (fin) return firstOpcode to acc.toByteArray()
        }
    }

    private fun sendWsText(out: OutputStream, text: String) {
        sendWsFrame(out, 0x1, text.toByteArray(Charsets.UTF_8))
    }

    private fun sendWsFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val header = ByteArrayOutputStream()
        header.write(0x80 or (opcode and 0x0F))
        val n = payload.size
        when {
            n < 126 -> header.write(0x80 or n)
            n < 65536 -> {
                header.write(0x80 or 126)
                header.write((n ushr 8) and 0xFF)
                header.write(n and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) header.write(((n.toLong() ushr shift) and 0xFFL).toInt())
            }
        }
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        header.write(mask)
        val maskedPayload = ByteArray(n) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
        out.write(header.toByteArray())
        out.write(maskedPayload)
        out.flush()
    }

    private suspend fun sendInteractionUpdate(
        interactionId: String,
        interactionToken: String,
        reply: DiscordCommandReply,
        jpegBytes: ByteArray?,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val embed = buildEmbedJson(reply, jpegBytes != null)
            val dataObj = JSONObject().apply {
                put("embeds", JSONArray().put(embed))
                if (reply.includePanelButtons) put("components", buildPanelComponentsJson(callbacks))
                if (jpegBytes != null) {
                    put("attachments", JSONArray().put(JSONObject().put("id", 0).put("filename", "screenshot.jpg")))
                } else {
                    put("attachments", JSONArray())
                }
            }
            val payload = JSONObject().put("type", 7).put("data", dataObj)
            val url = "$DISCORD_API_BASE/interactions/$interactionId/$interactionToken/callback"
            postJsonOrMultipart(url, "POST", botToken = null, payload = payload, jpegBytes = jpegBytes) != null
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun sendOrEditChannelEmbed(
        url: String,
        method: String,
        botToken: String,
        reply: DiscordCommandReply,
        jpegBytes: ByteArray?,
    ): String? = withContext(Dispatchers.IO) {
        try {
            val embed = buildEmbedJson(reply, jpegBytes != null)
            val payload = JSONObject().apply {
                put("embeds", JSONArray().put(embed))
                if (reply.includePanelButtons) {
                    put("components", buildPanelComponentsJson(callbacks))
                }
                if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                    put("attachments", JSONArray().put(JSONObject().put("id", 0).put("filename", "screenshot.jpg")))
                }
            }
            postJsonOrMultipart(url, method, botToken, payload, jpegBytes)
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildEmbedJson(reply: DiscordCommandReply, hasImage: Boolean): JSONObject = JSONObject().apply {
        put("title", reply.title)
        put("description", reply.description)
        put("color", reply.color)
        if (hasImage) {
            put("image", JSONObject().put("url", "attachment://screenshot.jpg"))
        }
    }

    private fun postJsonOrMultipart(
        url: String,
        method: String,
        botToken: String?,
        payload: JSONObject,
        jpegBytes: ByteArray?,
    ): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 15_000
            if (!botToken.isNullOrBlank()) setRequestProperty("Authorization", "Bot $botToken")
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
            conn.outputStream.use { os -> os.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val body = if (code in 200..299) {
            try { conn.inputStream.bufferedReader().use { it.readText() } } catch (_: Throwable) { "" }
        } else {
            ""
        }
        conn.disconnect()
        if (code !in 200..299) return null
        return try {
            JSONObject(body).optString("id", "ok").ifBlank { "ok" }
        } catch (_: Throwable) {
            "ok"
        }
    }

    companion object {
        private const val DISCORD_API_BASE = "https://discord.com/api/v10"
        private const val USER_AGENT = "NSHUB-Mobile/${BuildConfig.VERSION_NAME}"

        fun buildPanelComponentsJson(cb: DiscordRemoteCallbacks): JSONArray {
            val cfg = cb.currentConfig()
            val running = cb.isRunning()
            val dim = cb.isDimActive()
            val row1 = JSONObject().put("type", 1).put(
                "components",
                JSONArray()
                    .put(buttonJson("nshub_toggle_run", if (running) "⏸ Jeda" else "▶ Mulai", if (running) 4 else 3))
                    .put(buttonJson("nshub_ss", "📸 Screenshot", 1))
                    .put(buttonJson("nshub_dim", if (dim) "☀️ Terang" else "🌙 Dim", 2))
                    .put(buttonJson("nshub_recruit", if (cfg.autoRecruitFriends) "👥 Recruit: ON" else "👥 Recruit: OFF", if (cfg.autoRecruitFriends) 3 else 2))
                    .put(buttonJson("nshub_reconnect", "🔄 Reconnect", 2)),
            )
            return JSONArray().put(row1)
        }

        private fun buttonJson(customId: String, label: String, style: Int): JSONObject =
            JSONObject()
                .put("type", 2)
                .put("style", style)
                .put("label", label)
                .put("custom_id", customId)

        fun buildPanelReply(
            cb: DiscordRemoteCallbacks,
            includeScreenshot: Boolean = false,
            notice: String? = null,
            startLiveView: Boolean? = null,
        ): DiscordCommandReply = DiscordCommandReply(
            title = "⚡ Panel Kontrol NSHUB Mobile v${BuildConfig.VERSION_NAME}",
            description = DiscordNotifier.formatStatusDescription(
                config = cb.currentConfig(),
                metrics = cb.currentMetrics(),
                running = cb.isRunning(),
                extraNote = notice,
            ),
            color = if (cb.isRunning()) 0x10B981 else 0xF59E0B,
            includeScreenshot = includeScreenshot,
            includePanelButtons = true,
            startLiveView = startLiveView,
        )

        fun executePanelButton(customId: String, cb: DiscordRemoteCallbacks): DiscordCommandReply? {
            return when (customId) {
                "nshub_toggle_run" -> {
                    val next = !cb.isRunning()
                    cb.setRunning(next)
                    buildPanelReply(cb, notice = if (next) "▶️ Farming **DINYALAKAN**" else "⏸️ Farming **DIJEDA**")
                }
                "nshub_ss" -> buildPanelReply(cb, includeScreenshot = true, notice = "📸 Screenshot layar HP/VPS terbaru.")
                "nshub_dim" -> {
                    val next = !cb.isDimActive()
                    cb.setDim(next)
                    buildPanelReply(cb, notice = if (next) "🌙 Layar **DIREDUKKAN**" else "☀️ Layar **DITERANGKAN**")
                }
                "nshub_recruit" -> {
                    cb.updateConfig { copy(autoRecruitFriends = !autoRecruitFriends) }
                    val st = if (cb.currentConfig().autoRecruitFriends) "ON" else "OFF"
                    buildPanelReply(cb, notice = "👥 Auto-Recruit diubah ke **$st**")
                }
                "nshub_reconnect" -> {
                    cb.triggerReconnect()
                    buildPanelReply(cb, notice = "🔄 **Auto-Reconnect** dipicu di perangkat.")
                }
                else -> null
            }
        }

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
                    title = "🤖 Perintah Remote NSHUB Mobile v${BuildConfig.VERSION_NAME}",
                    description = buildString {
                        append("`!panel` / `!hud` — **Buka Panel Kontrol dengan tombol interaktif**\n")
                        append("`!live [on|off]` — **Live View screenshot & status auto-refresh 8d**\n")
                        append("`!status` — Lihat Level, XP%, ETA, Run, XP/Jam & Team\n")
                        append("`!ss` — Ambil screenshot layar HP/VPS live\n")
                        append("`!roi` / `!brain` — Lihat ROI XP/jam, Gold/jam & statistik skill\n")
                        append("`!on` / `!off` — Mulai atau jeda farming\n")
                        append("`!mission <lw|temple|cats|assassins|blacksmith|rock|hunting|eudemon|event|exam|battle>`\n")
                        append("`!recruit <on|off|smart|manual>` — Atur Auto-Recruit 2 teman\n")
                        append("`!fleet <on|off>` — Aktifkan/matikan auto-ganti Slot Karakter\n")
                        append("`!target <level|off>` — Atur Target Level & Auto-Stop\n")
                        append("`!dim <on|off>` — Redupkan/terangkan layar\n")
                        append("`!reconnect` — Reset fase & pemicu Auto-Reconnect\n")
                        append("`!stop` — Matikan bot & tutup Floating HUD")
                    },
                    color = 0x38BDF8,
                )

                "!panel", "!hud", "!nshub", "!ui" -> {
                    val withSs = args.firstOrNull()?.lowercase() in listOf("ss", "screenshot", "live")
                    buildPanelReply(cb, includeScreenshot = withSs)
                }

                "!live", "!liveview" -> {
                    val sub = args.firstOrNull()?.lowercase() ?: "on"
                    if (sub in listOf("off", "stop", "0", "mati")) {
                        buildPanelReply(cb, includeScreenshot = false, notice = "📺 **Live View DIMATIKAN**.", startLiveView = false)
                    } else {
                        buildPanelReply(
                            cb,
                            includeScreenshot = true,
                            notice = "📺 **Live View AKTIF** — screenshot & statistik diperbarui otomatis tiap 8 detik (`!live off` untuk berhenti).",
                            startLiveView = true,
                        )
                    }
                }

                "!roi", "!benchmark", "!bench" -> DiscordCommandReply(
                    title = "📈 Benchmark ROI — NSHUB Mobile",
                    description = cb.roiReport(),
                    color = 0x22C55E,
                )

                "!brain", "!learn", "!ai" -> DiscordCommandReply(
                    title = "🧠 Self-Learning Brain — NSHUB Mobile",
                    description = cb.brainReport(),
                    color = 0xA855F7,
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
                    title = "📸 Screenshot Live — NSHUB Mobile",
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

                "!fleet" -> {
                    val sub = args.firstOrNull()?.lowercase()
                    val next = when (sub) {
                        "on", "1" -> true
                        "off", "0" -> false
                        else -> !cb.currentConfig().fleetModeEnabled
                    }
                    cb.updateConfig { copy(fleetModeEnabled = next) }
                    val c = cb.currentConfig()
                    DiscordCommandReply(
                        title = "🔁 Fleet Mode: ${if (next) "AKTIF" else "NONAKTIF"}",
                        description = "Rotasi Slot Karakter: `${c.fleetSlots.joinToString(" → ")}` (tiap `${c.fleetRunsPerChar}` run).",
                        color = 0x38BDF8,
                    )
                }

                "!mission" -> {
                    val alias = args.firstOrNull()
                    val mode = MissionMode.fromAlias(alias)
                    if (mode == null) {
                        DiscordCommandReply(
                            title = "⚠️ Misi Tidak Dikenal",
                            description = "Gunakan: `!mission lw`, `temple`, `cats`, `assassins`, `blacksmith`, `rock`, `hunting`, `eudemon`, `event`, `exam`, atau `battle`.",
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
                        description = "State bot di-reset & recovery otomatis dijalankan di HP/VPS.",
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

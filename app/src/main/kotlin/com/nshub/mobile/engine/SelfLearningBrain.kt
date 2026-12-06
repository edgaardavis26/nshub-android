package com.nshub.mobile.engine

import java.io.File
import java.util.Locale

data class RoiProfileStat(
    val profileKey: String,
    val runs: Int,
    val avgSeconds: Double,
    val bestSeconds: Double,
    val xpPerHour: Int,
    val goldPerHour: Int,
)

/**
 * Persistent on-device ROI & Combat Skill Self-Learning Brain ported from PC `bot/self_learning.py`.
 * Stores per-mission/preset speed, XP/jam, Gold/jam, and per-skill cast counts in `nshub_brain.json`.
 */
class SelfLearningBrain(
    private val storageFile: File? = null,
) {
    private val profiles = linkedMapOf<String, MutableProfile>()
    private val skillCasts = linkedMapOf<String, Int>()

    private data class MutableProfile(
        var runs: Int = 0,
        var totalSeconds: Double = 0.0,
        var bestSeconds: Double = 0.0,
        var rewardXp: Int = 0,
        var rewardGold: Int = 0,
    )

    init {
        load()
    }

    @Synchronized
    fun recordRun(
        missionLabel: String,
        presetLabel: String,
        durationSeconds: Double,
        rewardXp: Int,
        rewardGold: Int,
    ) {
        if (durationSeconds !in 5.0..3600.0) return
        val key = "${missionLabel.take(26)} · ${presetLabel.take(20)}"
        val p = profiles.getOrPut(key) { MutableProfile() }
        p.runs++
        p.totalSeconds += durationSeconds
        if (p.bestSeconds <= 0.0 || durationSeconds < p.bestSeconds) {
            p.bestSeconds = durationSeconds
        }
        if (rewardXp > 0) p.rewardXp = rewardXp
        if (rewardGold > 0) p.rewardGold = rewardGold
        save()
    }

    @Synchronized
    fun recordSkillCast(actionId: String) {
        val k = actionId.removePrefix("battle_").removePrefix("cast_").uppercase()
        if (k.isBlank()) return
        skillCasts[k] = (skillCasts[k] ?: 0) + 1
    }

    @Synchronized
    fun topRoiProfiles(limit: Int = 8): List<RoiProfileStat> = profiles.entries
        .filter { it.value.runs > 0 && it.value.totalSeconds > 0.0 }
        .map { (key, p) ->
            val avg = p.totalSeconds / p.runs.toDouble()
            val xph = if (avg > 1.0 && p.rewardXp > 0) ((p.rewardXp.toDouble() / avg) * 3600.0).toInt() else 0
            val gph = if (avg > 1.0 && p.rewardGold > 0) ((p.rewardGold.toDouble() / avg) * 3600.0).toInt() else 0
            RoiProfileStat(
                profileKey = key,
                runs = p.runs,
                avgSeconds = avg,
                bestSeconds = p.bestSeconds,
                xpPerHour = xph,
                goldPerHour = gph,
            )
        }
        .sortedWith(compareByDescending<RoiProfileStat> { it.xpPerHour }.thenBy { it.avgSeconds })
        .take(limit)

    @Synchronized
    fun formatRoiReport(): String {
        val list = topRoiProfiles(8)
        if (list.isEmpty()) {
            return "Belum ada data run selesai yang tercatat di ROI Leaderboard."
        }
        return list.mapIndexed { idx, s ->
            val avgStr = XpProgressTracker.formatDurationShort(s.avgSeconds)
            val bestStr = XpProgressTracker.formatDurationShort(s.bestSeconds)
            val xpStr = if (s.xpPerHour > 0) "${XpProgressTracker.formatCompactXp(s.xpPerHour.toLong())} XP/j" else "--"
            val goldStr = if (s.goldPerHour > 0) "${XpProgressTracker.formatCompactXp(s.goldPerHour.toLong())} G/j" else "--"
            "**${idx + 1}. ${s.profileKey}**\n   • `${s.runs}x` | Avg `$avgStr` (Best `$bestStr`) | **$xpStr** · $goldStr"
        }.joinToString("\n")
    }

    @Synchronized
    fun formatBrainReport(): String {
        val topSkills = skillCasts.entries.sortedByDescending { it.value }.take(6)
        val skillLine = if (topSkills.isNotEmpty()) {
            topSkills.joinToString(", ") { "`${it.key}` (${it.value}x)" }
        } else {
            "Belum ada cast skill tercatat."
        }
        val topRoi = topRoiProfiles(3)
        val roiLine = if (topRoi.isNotEmpty()) {
            topRoi.joinToString("\n") {
                "• ${it.profileKey}: Avg `${XpProgressTracker.formatDurationShort(it.avgSeconds)}` (${XpProgressTracker.formatCompactXp(it.xpPerHour.toLong())} XP/j)"
            }
        } else {
            "Belum ada benchmark misi."
        }
        return "**Skill Paling Sering Dipakai:**\n$skillLine\n\n**Top Profil Tercepat:**\n$roiLine"
    }

    @Synchronized
    fun load() {
        val f = storageFile ?: return
        if (!f.isFile) return
        try {
            val text = f.readText(Charsets.UTF_8)
            val profilesBlock = extractJsonSection(text, "profiles")
            if (profilesBlock != null) {
                val entryRegex = Regex("\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*\\{([^}]*)\\}")
                entryRegex.findAll(profilesBlock).forEach { m ->
                    val k = unescapeJson(m.groupValues[1])
                    val body = m.groupValues[2]
                    val runs = extractInt(body, "runs")
                    val totalSec = extractDouble(body, "totalSeconds")
                    val bestSec = extractDouble(body, "bestSeconds")
                    val rewardXp = extractInt(body, "rewardXp")
                    val rewardGold = extractInt(body, "rewardGold")
                    if (runs > 0) {
                        profiles[k] = MutableProfile(
                            runs = runs,
                            totalSeconds = totalSec,
                            bestSeconds = bestSec,
                            rewardXp = rewardXp,
                            rewardGold = rewardGold,
                        )
                    }
                }
            }
            val skillsBlock = extractJsonSection(text, "skills")
            if (skillsBlock != null) {
                val kvRegex = Regex("\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*(\\d+)")
                kvRegex.findAll(skillsBlock).forEach { m ->
                    val k = unescapeJson(m.groupValues[1])
                    val v = m.groupValues[2].toIntOrNull() ?: 0
                    if (v > 0) skillCasts[k] = v
                }
            }
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun save() {
        val f = storageFile ?: return
        try {
            f.parentFile?.mkdirs()
            val sb = StringBuilder()
            sb.append("{\n  \"profiles\": {")
            var firstP = true
            for ((k, p) in profiles) {
                if (!firstP) sb.append(",")
                firstP = false
                sb.append("\n    \"").append(escapeJson(k)).append("\": {")
                sb.append("\"runs\":").append(p.runs)
                sb.append(",\"totalSeconds\":").append(String.format(Locale.US, "%.3f", p.totalSeconds))
                sb.append(",\"bestSeconds\":").append(String.format(Locale.US, "%.3f", p.bestSeconds))
                sb.append(",\"rewardXp\":").append(p.rewardXp)
                sb.append(",\"rewardGold\":").append(p.rewardGold)
                sb.append("}")
            }
            sb.append("\n  },\n  \"skills\": {")
            var firstS = true
            for ((k, v) in skillCasts) {
                if (!firstS) sb.append(",")
                firstS = false
                sb.append("\n    \"").append(escapeJson(k)).append("\":").append(v)
            }
            sb.append("\n  }\n}\n")
            f.writeText(sb.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private fun escapeJson(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun unescapeJson(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> append('\\')
                    '"' -> append('"')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    else -> append(s[i + 1])
                }
                i += 2
            } else {
                append(ch)
                i++
            }
        }
    }

    private fun extractJsonSection(json: String, key: String): String? {
        val marker = "\"$key\""
        val idx = json.indexOf(marker)
        if (idx < 0) return null
        val startBrace = json.indexOf('{', idx + marker.length)
        if (startBrace < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startBrace until json.length) {
            val c = json[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return json.substring(startBrace + 1, i)
                    }
                }
            }
        }
        return null
    }

    private fun extractInt(body: String, key: String): Int {
        val m = Regex("\"$key\"\\s*:\\s*(-?\\d+)").find(body) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    private fun extractDouble(body: String, key: String): Double {
        val m = Regex("\"$key\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").find(body) ?: return 0.0
        return m.groupValues[1].toDoubleOrNull() ?: 0.0
    }
}

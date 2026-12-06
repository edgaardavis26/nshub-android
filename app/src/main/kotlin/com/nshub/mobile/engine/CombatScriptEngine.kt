package com.nshub.mobile.engine

import com.nshub.mobile.vision.BattleDecision
import com.nshub.mobile.vision.BattleSnapshot
import com.nshub.mobile.vision.SlotStatus
import kotlin.random.Random

data class CombatCondition(
    val turnExact: Int? = null,
    val turnMin: Int? = null,
    val turnMax: Int? = null,
    val turnParity: String? = null, // "odd" | "even"
    val cpBelow: Float? = null,
    val cpAbove: Float? = null,
    val hpBelow: Float? = null,
    val hpAbove: Float? = null,
    val enemyHpBelow: Float? = null,
    val enemyHpAbove: Float? = null,
    val whenRestriction: Boolean = false,
    val enemyQuery: String? = null,
    val battles: Set<Int> = emptySet(),
    val fallbackRank: Int = 1, // 0=conditional, 1=general, 2=cooldown/fallback
) {
    val hasExplicitCondition: Boolean
        get() = turnExact != null ||
            turnMin != null ||
            turnMax != null ||
            turnParity != null ||
            cpBelow != null ||
            cpAbove != null ||
            hpBelow != null ||
            hpAbove != null ||
            enemyHpBelow != null ||
            enemyHpAbove != null ||
            whenRestriction ||
            enemyQuery != null ||
            battles.isNotEmpty()
}

data class CombatRule(
    val rawLine: String,
    val condition: CombatCondition,
    val actions: List<String>,
    val randomOrder: Boolean = false,
)

data class ParsedCombatScript(
    val title: String,
    val rules: List<CombatRule>,
    val allowCharge: Boolean = true,
)

/**
 * Pure-Kotlin natural-language Markdown (.md) combat script parser & turn evaluator
 * ported directly from PC NSHUB `bot/combat_script.py`.
 * Supports Indonesian & English rules (Combat 1-2/3, Turn 1/ganjil/genap, CP/HP/Enemy HP %,
 * Restriction, Enemy name filters, Talent Ring T1..T8, Basic Slots B1..B8, Random order, Charge).
 */
object CombatScriptEngine {

    val PRESET_SCRIPTS: Map<String, String> = linkedMapOf(
        "Level 80 ala Edgar" to """# Level 80 ala Edgar
- Jangan pakai charge
- Jika kena restriction, attack biasa

## Combat 1 dan 2
- Attack biasa

## Combat 3
- Jika HP musuh di bawah 15%, attack biasa
- Pakai semua talent dulu, lalu slot 1-8

## Fallback
- Kalau semua cooldown, attack biasa""",
        "Level 70 ala Edgar" to """# Level 70 ala Edgar
- Jangan pakai charge
- Jika kena restriction, attack biasa

## Combat 1 dan 2
- Gunakan slot 6, lalu slot 7, lalu slot 8

## Combat 3
- Gunakan slot 1, lalu slot 2, lalu slot 3, lalu slot 4, lalu slot 5

## Fallback
- Kalau semua cooldown, attack biasa""",
        "Level 60 ala Edgar" to """# Level 60 ala Edgar
- Jangan pakai charge
- Jika kena restriction, attack biasa
- Jika HP musuh di bawah 12%, attack biasa
- Gunakan slot 6, lalu slot 4, lalu slot 1, lalu slot 2, lalu slot 3
- Kalau semua cooldown, attack biasa""",
        "Boss Burst + Charge C3" to """# Boss Burst + Charge C3
- Jika kena restriction, attack biasa

## Combat 1 dan 2
- Attack biasa

## Combat 3
- Jika CP di bawah 25%, charge dulu
- Turn 1 pakai semua talent lalu slot 1, lalu slot 2
- Sisanya pakai slot 1-8

## Fallback
- Kalau semua cooldown, attack biasa""",
        "Hemat CP (Ganjil Skill)" to """# Hemat CP
- Jika CP di bawah 15%, charge dulu
- Jika darah di bawah 30%, pakai semua talent lalu charge
- Turn ganjil pakai slot 1-8
- Sisanya attack biasa""",
    )

    private val RE_COMBAT_HEADER = Regex("(?:combat|pertarungan|wave|battle|scene)\\s*([0-9,\\s\\-dan&]+)", RegexOption.IGNORE_CASE)
    private val RE_TURN_EXACT = Regex("(?:turn|giliran)\\s*(?:ke[-\\s]*)?(\\d+)", RegexOption.IGNORE_CASE)
    private val RE_CP_BELOW = Regex("(?:cp|chakra)[^\\d%]{0,20}(?:di\\s*bawah|kurang\\s*dari|below|under|<|<=)\\s*(\\d{1,3})\\s*%?", RegexOption.IGNORE_CASE)
    private val RE_CP_ABOVE = Regex("(?:cp|chakra)[^\\d%]{0,20}(?:di\\s*atas|lebih\\s*dari|above|over|>|>=)\\s*(\\d{1,3})\\s*%?", RegexOption.IGNORE_CASE)
    private val RE_ENEMY_HP_BELOW = Regex("(?:hp|darah)\\s*(?:musuh|lawan|boss|enemy)[^\\d%]{0,22}(?:di\\s*bawah|kurang\\s*dari|below|under|<|<=)\\s*(\\d{1,3})\\s*%?", RegexOption.IGNORE_CASE)
    private val RE_SELF_HP_BELOW = Regex("(?:hp|darah)(?!\\s*(?:musuh|lawan|boss|enemy))[^\\d%]{0,20}(?:di\\s*bawah|kurang\\s*dari|below|under|<|<=)\\s*(\\d{1,3})\\s*%?", RegexOption.IGNORE_CASE)
    private val RE_SLOT_RANGE = Regex("slot\\s*(\\d)\\s*(?:-|sampai|to|s/d)\\s*(\\d)", RegexOption.IGNORE_CASE)
    private val RE_SLOT_SINGLE = Regex("(?:slot|b)\\s*([1-8])\\b", RegexOption.IGNORE_CASE)
    private val RE_TALENT_SINGLE = Regex("(?:talent|t)\\s*([1-8])\\b", RegexOption.IGNORE_CASE)
    private val RE_ENEMY_HEADER = Regex("(?:lawan|vs|against|musuh)\\s+([a-z0-9\\s'\\-]+)", RegexOption.IGNORE_CASE)
    private val RE_ENEMY_INLINE = Regex("(?<!hp\\s)(?<!darah\\s)(?:lawan|vs|against)\\s+([a-z0-9\\s'\\-]+)", RegexOption.IGNORE_CASE)
    private val RE_ENEMY_BAD_PREFIX = Regex("^(?:di\\s*bawah|di\\s*atas|kurang|lebih|below|above|under|over|<|>|\\d)", RegexOption.IGNORE_CASE)

    fun parse(rawText: String): ParsedCombatScript {
        var title = "Custom Script"
        var allowCharge = true
        var sectionBattles = emptySet<Int>()
        var sectionEnemy: String? = null
        var sectionFallbackRank = 1
        val rules = mutableListOf<CombatRule>()

        for (raw in rawText.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("# ") && !line.startsWith("##")) {
                title = line.removePrefix("# ").trim().ifEmpty { title }
                continue
            }
            if (line.startsWith("##")) {
                val hdr = line.trimStart('#').trim()
                val low = hdr.lowercase()
                sectionBattles = extractBattles(low)
                sectionEnemy = extractEnemyQuery(low, isHeader = true)
                sectionFallbackRank = if (low.contains("fallback") || low.contains("darurat")) 2 else 1
                continue
            }
            if (line.startsWith("#") || line.startsWith("//")) continue

            val clean = line.removePrefix("-").removePrefix("*").trim()
            val low = clean.lowercase()

            // Global exclusion: "Jangan pakai charge" (unless conditional like "kecuali CP < 15%")
            if ((low.contains("jangan pakai charge") || low.contains("tanpa charge") || low.contains("no charge")) &&
                !low.contains("kecuali") && !low.contains("except")
            ) {
                allowCharge = false
                continue
            }

            val lineBattles = extractBattles(low).ifEmpty { sectionBattles }
            val lineEnemy = extractEnemyQuery(low, isHeader = false) ?: sectionEnemy
            val whenRestriction = low.contains("restriction") || low.contains("terkunci") || low.contains("dibatasi")
            val cpBelow = RE_CP_BELOW.find(low)?.groupValues?.get(1)?.toFloatOrNull()?.div(100f)
            val cpAbove = RE_CP_ABOVE.find(low)?.groupValues?.get(1)?.toFloatOrNull()?.div(100f)
            val enemyHpBelow = RE_ENEMY_HP_BELOW.find(low)?.groupValues?.get(1)?.toFloatOrNull()?.div(100f)
            val hpBelow = RE_SELF_HP_BELOW.find(low)?.groupValues?.get(1)?.toFloatOrNull()?.div(100f)
            val turnExact = RE_TURN_EXACT.find(low)?.groupValues?.get(1)?.toIntOrNull()
            val turnParity = when {
                low.contains("ganjil") || low.contains("odd") -> "odd"
                low.contains("genap") || low.contains("even") -> "even"
                else -> null
            }

            val isCooldownFallback = low.contains("cooldown") || low.contains("fallback") || low.contains("habis")
            val isGeneral = low.contains("sisanya") || low.contains("lainnya") || low.contains("else")
            val cond = CombatCondition(
                turnExact = turnExact,
                turnParity = turnParity,
                cpBelow = cpBelow,
                cpAbove = cpAbove,
                hpBelow = hpBelow,
                enemyHpBelow = enemyHpBelow,
                whenRestriction = whenRestriction,
                enemyQuery = lineEnemy,
                battles = lineBattles,
                fallbackRank = when {
                    isCooldownFallback || sectionFallbackRank == 2 -> 2
                    isGeneral -> 1
                    else -> 0
                },
            )

            val actions = extractActions(low)
            if (actions.isEmpty()) continue
            val randomOrder = low.contains("acak") || low.contains("random")
            rules.add(CombatRule(clean, cond, actions, randomOrder))
        }

        // Order: restriction -> dynamic conditional (CP/HP/Enemy HP/Turn) -> section rule -> general -> fallback
        val ordered = rules.sortedBy { r ->
            val c = r.condition
            val hasDynamicCondition = c.turnExact != null ||
                c.turnMin != null ||
                c.turnMax != null ||
                c.turnParity != null ||
                c.cpBelow != null ||
                c.cpAbove != null ||
                c.hpBelow != null ||
                c.hpAbove != null ||
                c.enemyHpBelow != null ||
                c.enemyHpAbove != null
            when {
                c.fallbackRank == 2 -> 4
                c.whenRestriction -> 0
                hasDynamicCondition -> 1
                c.fallbackRank == 0 && (c.battles.isNotEmpty() || c.enemyQuery != null) -> 2
                else -> 3
            }
        }
        return ParsedCombatScript(title = title, rules = ordered, allowCharge = allowCharge)
    }

    fun evaluate(
        script: ParsedCombatScript,
        snapshot: BattleSnapshot,
        battleNumber: Int,
        turnNumber: Int,
        restrictionActive: Boolean,
        blockedSlots: Set<String> = emptySet(),
        targetedEnemyHpRatio: Float? = null,
        enemyName: String = "",
    ): BattleDecision {
        if (snapshot.sageModeActive) {
            return BattleDecision("exit_sage_mode", "Keluar Sage Mode", snapshot.sageToggleX, snapshot.sageToggleY)
        }

        val effEnemyHp = targetedEnemyHpRatio ?: snapshot.enemies.minOfOrNull { it.hpRatio }
        val effEnemyName = enemyName.lowercase().ifBlank {
            snapshot.enemies.joinToString(" ") { it.name }.lowercase()
        }

        for (rule in script.rules) {
            if (!matchesCondition(rule.condition, battleNumber, turnNumber, snapshot.hpRatio, snapshot.cpRatio, effEnemyHp, restrictionActive, effEnemyName)) {
                continue
            }
            val actionList = if (rule.randomOrder && rule.actions.size > 1) {
                rule.actions.shuffled(Random.Default)
            } else {
                rule.actions
            }
            for (token in actionList) {
                if (token in blockedSlots) continue
                when (token) {
                    "ATTACK" -> return BattleDecision("attack", "Script: Attack", snapshot.attackCenterX, snapshot.attackCenterY)
                    "CHARGE" -> {
                        val explicitCpRule = rule.condition.cpBelow != null || rule.condition.hpBelow != null
                        if (script.allowCharge || explicitCpRule) {
                            return BattleDecision("charge", "Script: Charge", snapshot.chargeCenterX, snapshot.chargeCenterY)
                        }
                    }
                    "TALENT" -> {
                        for (tid in listOf("T1", "T2", "T3", "T4", "T5", "T6", "T7", "T8")) {
                            if (tid in blockedSlots) continue
                            val slot = snapshot.talentSlots[tid]
                            if (slot != null && slot.status == SlotStatus.READY) {
                                return BattleDecision("cast_$tid", "Script: Talent $tid", slot.centerX, slot.centerY)
                            }
                        }
                    }
                    else -> {
                        val slot = snapshot.slots[token] ?: snapshot.talentSlots[token]
                        if (slot != null && slot.status == SlotStatus.READY) {
                            val kind = if (token.startsWith("T")) "Talent" else "Jutsu"
                            return BattleDecision("cast_$token", "Script: $kind $token", slot.centerX, slot.centerY)
                        }
                    }
                }
            }
        }

        return BattleDecision("attack", "Script: Attack (Fallback)", snapshot.attackCenterX, snapshot.attackCenterY)
    }

    private fun matchesCondition(
        c: CombatCondition,
        battleNumber: Int,
        turnNumber: Int,
        hpRatio: Float?,
        cpRatio: Float?,
        enemyHpRatio: Float?,
        restrictionActive: Boolean,
        enemyNameLower: String,
    ): Boolean {
        if (c.whenRestriction && !restrictionActive) return false
        if (c.battles.isNotEmpty() && battleNumber !in c.battles) return false
        if (c.turnExact != null && turnNumber != c.turnExact) return false
        if (c.turnParity == "odd" && turnNumber % 2 == 0) return false
        if (c.turnParity == "even" && turnNumber % 2 != 0) return false
        if (c.cpBelow != null && (cpRatio == null || cpRatio >= c.cpBelow)) return false
        if (c.cpAbove != null && (cpRatio == null || cpRatio <= c.cpAbove)) return false
        if (c.hpBelow != null && (hpRatio == null || hpRatio >= c.hpBelow)) return false
        if (c.hpAbove != null && (hpRatio == null || hpRatio <= c.hpAbove)) return false
        if (c.enemyHpBelow != null && (enemyHpRatio == null || enemyHpRatio >= c.enemyHpBelow)) return false
        if (c.enemyHpAbove != null && (enemyHpRatio == null || enemyHpRatio <= c.enemyHpAbove)) return false
        if (c.enemyQuery != null && enemyNameLower.isNotBlank() && !enemyNameLower.contains(c.enemyQuery)) return false
        return true
    }

    private fun extractBattles(low: String): Set<Int> {
        val m = RE_COMBAT_HEADER.find(low) ?: return emptySet()
        val raw = m.groupValues[1]
        val out = mutableSetOf<Int>()
        // Support "1-2" / "1 dan 2" / "3"
        val range = Regex("(\\d)\\s*-\\s*(\\d)").find(raw)
        if (range != null) {
            val a = range.groupValues[1].toIntOrNull() ?: 1
            val b = range.groupValues[2].toIntOrNull() ?: a
            for (n in minOf(a, b)..maxOf(a, b)) out.add(n)
        }
        Regex("\\d").findAll(raw).forEach { it.value.toIntOrNull()?.let { n -> if (n in 1..9) out.add(n) } }
        return out
    }

    private fun extractEnemyQuery(low: String, isHeader: Boolean): String? {
        val m = (if (isHeader) RE_ENEMY_HEADER else RE_ENEMY_INLINE).find(low) ?: return null
        val cleaned = m.groupValues[1].trim()
            .substringBefore("(")
            .substringBefore(",")
            .substringBefore("<")
            .trim()
        if (cleaned.length < 3 || RE_ENEMY_BAD_PREFIX.containsMatchIn(cleaned)) return null
        return cleaned
    }

    private fun extractActions(low: String): List<String> {
        val out = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        fun add(tok: String) {
            if (seen.add(tok)) out.add(tok)
        }

        // Preserve order of appearance in sentence!
        data class PositionedAction(val pos: Int, val tokens: List<String>)
        val hits = mutableListOf<PositionedAction>()

        if (low.contains("semua talent") || low.contains("all talent") || low.contains("pakai talent")) {
            val idx = listOf(low.indexOf("talent")).filter { it >= 0 }.minOrNull() ?: 0
            hits.add(PositionedAction(idx, listOf("TALENT")))
        }
        RE_TALENT_SINGLE.findAll(low).forEach { m ->
            val n = m.groupValues[1]
            hits.add(PositionedAction(m.range.first, listOf("T$n")))
        }
        RE_SLOT_RANGE.findAll(low).forEach { m ->
            val a = m.groupValues[1].toIntOrNull() ?: 1
            val b = m.groupValues[2].toIntOrNull() ?: 8
            val seq = if (a <= b) (a..b).map { "B$it" } else (a downTo b).map { "B$it" }
            hits.add(PositionedAction(m.range.first, seq))
        }
        if (low.contains("semua slot") || low.contains("all slot")) {
            val idx = low.indexOf("slot").coerceAtLeast(0)
            hits.add(PositionedAction(idx, listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8")))
        }
        RE_SLOT_SINGLE.findAll(low).forEach { m ->
            val n = m.groupValues[1]
            hits.add(PositionedAction(m.range.first, listOf("B$n")))
        }
        val atkIdx = listOf(low.indexOf("attack"), low.indexOf("serang biasa"), low.indexOf("pukul biasa"))
            .filter { it >= 0 }.minOrNull()
        if (atkIdx != null) {
            hits.add(PositionedAction(atkIdx, listOf("ATTACK")))
        }
        val chgIdx = low.indexOf("charge")
        if (chgIdx >= 0 && !low.contains("jangan pakai charge") && !low.contains("tanpa charge")) {
            hits.add(PositionedAction(chgIdx, listOf("CHARGE")))
        }

        hits.sortedBy { it.pos }.forEach { it.tokens.forEach(::add) }
        return out
    }
}

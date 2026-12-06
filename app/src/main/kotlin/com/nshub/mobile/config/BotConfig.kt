package com.nshub.mobile.config

import android.content.Context

enum class MissionGrade(val id: String, val label: String) {
    GRADE_S("grade_s", "Grade S"),
    GRADE_A("grade_a", "Grade A"),
    GRADE_B("grade_b", "Grade B"),
    GRADE_C("grade_c", "Grade C"),
    NONE("none", "Manual");

    companion object {
        fun fromId(id: String?): MissionGrade =
            entries.firstOrNull { it.id == id } ?: GRADE_A
    }
}

enum class EudemonMonster(
    val id: String,
    val label: String,
    val templateKey: String,
    val titleQuery: String,
) {
    KAMAITACHI("kamaitachi", "Kamaitachi", "eudemon_kamaitachi", "Kamaitachi"),
    HELL_HORSE("hell_horse", "Hell Horse", "eudemon_hell_horse", "Hell Horse"),
    KABUTOMUSHI_MUSHA("kabutomushi_musha", "Kabutomushi Musha", "eudemon_kabutomushi_musha", "Kabutomushi"),
    KINKAKU_GINKAKU("kinkaku_ginkaku", "Kinkaku & Ginkaku", "eudemon_kinkaku_ginkaku", "Kinkaku"),
    THUNDER_EAGLE("thunder_eagle", "Thunder Eagle", "eudemon_thunder_eagle", "Thunder Eagle");

    companion object {
        fun fromId(id: String?): EudemonMonster =
            entries.firstOrNull { it.id == id } ?: KAMAITACHI

        fun fromAlias(raw: String?): EudemonMonster? {
            val k = raw?.trim()?.lowercase().orEmpty()
            if (k.isEmpty()) return null
            return entries.firstOrNull {
                it.id == k || it.label.lowercase().contains(k) || it.titleQuery.lowercase().contains(k)
            }
        }
    }
}

enum class MissionMode(
    val id: String,
    val label: String,
    val grade: MissionGrade,
    val rowTemplate: String?,
    val titleQuery: String,
    val rewardXp: Int,
    val rewardGold: Int,
) {
    THE_LEGENDARY_WEAPON(
        id = "the_legendary_weapon",
        label = "Lv 78 · The Legendary Weapon (A)",
        grade = MissionGrade.GRADE_A,
        rowTemplate = "mission_legendary_weapon",
        titleQuery = "The Legendary Weapon",
        rewardXp = 76840,
        rewardGold = 3900,
    ),
    SAVE_THE_TEMPLE(
        id = "save_the_temple",
        label = "Lv 60 · Save the Temple! (A)",
        grade = MissionGrade.GRADE_A,
        rowTemplate = "mission_save_the_temple",
        titleQuery = "Save the temple",
        rewardXp = 40290,
        rewardGold = 3500,
    ),
    FIERCE_CATS(
        id = "fierce_cats",
        label = "Lv 45 · Fierce Cats Gone Wild (A)",
        grade = MissionGrade.GRADE_A,
        rowTemplate = "mission_fierce_cats",
        titleQuery = "Fierce Cats Gone Wild",
        rewardXp = 18950,
        rewardGold = 3000,
    ),
    ASSASSINS_PLOT(
        id = "assassins_plot",
        label = "Lv 40 · Assassin's Plot (A)",
        grade = MissionGrade.GRADE_A,
        rowTemplate = "mission_assassins_plot",
        titleQuery = "Assassins Plot",
        rewardXp = 17329,
        rewardGold = 2400,
    ),
    BLACKSMITH_TROUBLE(
        id = "blacksmith_trouble",
        label = "Lv 30 · Blacksmith Trouble (C)",
        grade = MissionGrade.GRADE_C,
        rowTemplate = "mission_blacksmith_trouble",
        titleQuery = "Blacksmith Trouble",
        rewardXp = 11630,
        rewardGold = 2200,
    ),
    ROCK_VILLAGE(
        id = "rock_village",
        label = "Lv 25 · Rock Village (C)",
        grade = MissionGrade.GRADE_C,
        rowTemplate = "mission_rock_village",
        titleQuery = "Rock Village",
        rewardXp = 6880,
        rewardGold = 1400,
    ),
    HUNTING_HOUSE(
        id = "hunting_house",
        label = "Hunting House (Auto-Boss Harian)",
        grade = MissionGrade.NONE,
        rowTemplate = null,
        titleQuery = "",
        rewardXp = 0,
        rewardGold = 0,
    ),
    EUDEMON_GARDEN(
        id = "eudemon_garden",
        label = "Eudemon Garden (Auto-Farm Boss)",
        grade = MissionGrade.NONE,
        rowTemplate = null,
        titleQuery = "",
        rewardXp = 0,
        rewardGold = 0,
    ),
    EVENT_BOSS(
        id = "event_boss",
        label = "Event Boss (Auto-Battle Event)",
        grade = MissionGrade.NONE,
        rowTemplate = null,
        titleQuery = "",
        rewardXp = 15000,
        rewardGold = 0,
    ),
    EXAM_MINIGAME(
        id = "exam_minigame",
        label = "Exam Mini-Game (Red Orb / Target Cepat)",
        grade = MissionGrade.NONE,
        rowTemplate = null,
        titleQuery = "",
        rewardXp = 0,
        rewardGold = 0,
    ),
    CUSTOM_MISSION(
        id = "custom_mission",
        label = "Misi Custom (Cari Berdasarkan Judul OCR)",
        grade = MissionGrade.GRADE_A,
        rowTemplate = null,
        titleQuery = "",
        rewardXp = 0,
        rewardGold = 0,
    ),
    AUTO_BATTLE_ONLY(
        id = "auto_battle_only",
        label = "Auto-Battle Saja (Pilih Misi Manual)",
        grade = MissionGrade.NONE,
        rowTemplate = null,
        titleQuery = "",
        rewardXp = 0,
        rewardGold = 0,
    );

    companion object {
        fun fromId(id: String?): MissionMode =
            entries.firstOrNull { it.id == id } ?: THE_LEGENDARY_WEAPON

        fun fromAlias(raw: String?): MissionMode? {
            val k = raw?.trim()?.lowercase().orEmpty()
            if (k.isEmpty()) return null
            return when (k) {
                "lw", "lw78", "78", "legendary", "weapon", "the_legendary_weapon" -> THE_LEGENDARY_WEAPON
                "temple", "60", "save_the_temple", "stt" -> SAVE_THE_TEMPLE
                "cats", "cat", "45", "fierce", "fierce_cats" -> FIERCE_CATS
                "assassin", "assassins", "40", "ap", "assassins_plot" -> ASSASSINS_PLOT
                "blacksmith", "bt", "30", "blacksmith_trouble" -> BLACKSMITH_TROUBLE
                "rock", "rv", "25", "rock_village" -> ROCK_VILLAGE
                "hunting", "hh", "hunting_house" -> HUNTING_HOUSE
                "eudemon", "eg", "garden", "eudemon_garden" -> EUDEMON_GARDEN
                "event", "turkey", "event_boss" -> EVENT_BOSS
                "exam", "minigame", "orb", "target", "exam_minigame" -> EXAM_MINIGAME
                "custom", "custom_mission" -> CUSTOM_MISSION
                "battle", "auto", "auto_battle_only" -> AUTO_BATTLE_ONLY
                else -> entries.firstOrNull { it.id.equals(k, ignoreCase = true) }
            }
        }
    }
}

enum class CombatPreset(val id: String, val label: String, val description: String) {
    LV80_ALA_EDGAR(
        id = "lv80_edgar",
        label = "Level 80 ala Edgar (Lv 78 Cepat)",
        description = "Combat 1–2 Attack biasa; Combat 3 fokus Boss & pakai Slot 1→8, Charge sesuai aturan.",
    ),
    BOSS_BURST_SMART(
        id = "boss_burst_smart",
        label = "Boss Burst Pintar (Hemat C1–2 · Full Burst C3)",
        description = "Combat 1–2 Attack/hemat CP; Combat 3 fokus Boss + Talent + Slot 1→8 + Charge di Combat 3 saja.",
    ),
    LV70_ALA_EDGAR(
        id = "lv70_edgar",
        label = "Level 70 ala Edgar",
        description = "Combat 1–2 Slot 6→7→8; Combat 3 Slot 1→2→3→4→5, tanpa Charge.",
    ),
    LV60_ALA_EDGAR(
        id = "lv60_edgar",
        label = "Level 60 ala Edgar",
        description = "Prioritas Slot 6→4→1→2→3 (Attack saat HP musuh rendah), tanpa Charge.",
    ),
    DEFAULT_FAST(
        id = "default_fast",
        label = "Default Cepat (Skill + Auto Charge)",
        description = "Charge jika CP < batas (sesuai scope Combat), sisanya pakai Slot 1→8 lalu Attack biasa.",
    ),
    CUSTOM_ORDER(
        id = "custom_order",
        label = "Custom Per-Combat (C1–2 & C3+ Terpisah)",
        description = "Atur rotasi slot terpisah untuk Combat 1–2 dan Combat 3+ (dukung B1..B8, T1..T8, ATTACK, CHARGE).",
    ),
    MARKDOWN_SCRIPT(
        id = "markdown_script",
        label = "Script Bahasa Natural (.md ala PC)",
        description = "Tulis aturan bebas seperti PC (misal: 'Combat 1 dan 2: Attack biasa', 'Jika CP < 20%, charge dulu').",
    );

    companion object {
        fun fromId(id: String?): CombatPreset =
            entries.firstOrNull { it.id == id } ?: LV80_ALA_EDGAR
    }
}

enum class EnemyTargetPriority(val id: String, val label: String) {
    AUTO_SMART("auto_smart", "Otomatis Pintar (Fokus Boss di C3 · HP Terendah di C1–2)"),
    BOSS_FIRST("boss_first", "Fokus Boss / Jounin Dulu"),
    LOWEST_HP("lowest_hp", "Habisi HP Terendah Dulu"),
    HIGHEST_HP("highest_hp", "Fokus HP Tertinggi Dulu"),
    OFF("off", "Matikan (Target Bawaan Game)");

    companion object {
        fun fromId(id: String?): EnemyTargetPriority =
            entries.firstOrNull { it.id == id } ?: AUTO_SMART
    }
}

enum class ChargeCombatScope(val id: String, val label: String) {
    ALL_COMBATS("all", "Semua Combat"),
    COMBAT_3_ONLY("c3_only", "Hanya Combat 3+ (Boss)"),
    COMBAT_1_2_ONLY("c12_only", "Hanya Combat 1–2"),
    NEVER("never", "Jangan Pernah Charge");

    companion object {
        fun fromId(id: String?): ChargeCombatScope =
            entries.firstOrNull { it.id == id } ?: ALL_COMBATS
    }
}

enum class RecruitMode(val id: String, val label: String) {
    SMART("smart", "Smart (Level ≤ Karakter, Tertinggi Dulu)"),
    MANUAL("manual", "Manual (Berdasarkan Nama Teman)");

    companion object {
        fun fromId(id: String?): RecruitMode =
            entries.firstOrNull { it.id == id } ?: SMART
    }
}

enum class DisplayAspectMode(val id: String, val label: String) {
    AUTO_BLACKBAR_5_3("blackbar_5_3", "Mobile (Blackbar 5:3 · Tidak Di-Stretch)"),
    FULL_STRETCH("full_stretch", "Desktop (Full Screen / Stretch)");

    companion object {
        fun fromId(id: String?): DisplayAspectMode =
            entries.firstOrNull { it.id == id } ?: AUTO_BLACKBAR_5_3
    }
}

data class BotConfig(
    // Mission & Combat
    val missionMode: MissionMode = MissionMode.THE_LEGENDARY_WEAPON,
    val customMissionGrade: MissionGrade = MissionGrade.GRADE_A,
    val customMissionTitle: String = "",
    val eudemonMonster: EudemonMonster = EudemonMonster.KAMAITACHI,
    val combatPreset: CombatPreset = CombatPreset.LV80_ALA_EDGAR,
    val combatScriptText: String = DEFAULT_MARKDOWN_SCRIPT,
    val customSlotOrder: List<String> = listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8", "ATTACK"),
    val customWave12Order: List<String> = listOf("ATTACK"),
    val chargeBelowCpPercent: Int = 20,
    val allowCharge: Boolean = true,
    val chargeCombatScope: ChargeCombatScope = ChargeCombatScope.ALL_COMBATS,
    val enemyTargetPriority: EnemyTargetPriority = EnemyTargetPriority.AUTO_SMART,
    val finisherAttackHpPercent: Int = 15,

    // Auto-Recruit 2 Friends (0/2 -> 2/2)
    val autoRecruitFriends: Boolean = true,
    val recruitMode: RecruitMode = RecruitMode.SMART,
    val recruitFriendNames: String = "",
    val recruitTargetCount: Int = 2,

    // Village Daily Auto-Claim Popups (Kage's Gift, Daily Spin, Emblem, Request Box)
    val autoClaimVillagePopups: Boolean = true,

    // Target Level & XP Progress
    val targetLevel: Int = 0, // 0 = auto next level (currentLevel + 1)
    val stopAtTargetLevel: Boolean = false,
    val targetRuns: Int = 0,

    // Fleet Mode (Auto-switch Character Slots 1..6 after N runs)
    val fleetModeEnabled: Boolean = false,
    val fleetSlots: List<Int> = listOf(1, 2),
    val fleetRunsPerChar: Int = 10,

    // Auto-Reconnect & Anti-Stuck Watchdog
    val autoReconnectEnabled: Boolean = true,
    val stuckTimeoutSeconds: Int = 45,
    val autoRelaunchOnFreeze: Boolean = true,
    val characterSlot: Int = 1,

    // Discord Notifications & Remote Control (stored locally in SharedPreferences)
    val discordWebhookUrl: String = "",
    val discordReportEveryRuns: Int = 10,
    val discordNotifyLevelUp: Boolean = true,
    val discordNotifyStuck: Boolean = true,
    val discordIncludeScreenshot: Boolean = true,
    val discordRemoteEnabled: Boolean = false,
    val discordBotToken: String = "",
    val discordChannelId: String = "",

    // Display & Battery
    val aspectMode: DisplayAspectMode = DisplayAspectMode.AUTO_BLACKBAR_5_3,
    val keepScreenOn: Boolean = true,
    val dimScreenWhileRunning: Boolean = false,
    val loopIntervalMs: Long = 18L,
) {
    fun effectiveGrade(): MissionGrade =
        if (missionMode == MissionMode.CUSTOM_MISSION) customMissionGrade else missionMode.grade

    fun effectiveTitleQuery(): String =
        if (missionMode == MissionMode.CUSTOM_MISSION) customMissionTitle.trim() else missionMode.titleQuery

    fun parsedRecruitNames(): List<String> = recruitFriendNames
        .split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    companion object {
        private const val PREFS_NAME = "nshub_mobile_prefs"

        @Volatile
        private var cachedConfig: BotConfig? = null

        const val DEFAULT_MARKDOWN_SCRIPT = """# Level 80 ala Edgar
- Jangan pakai charge
- Jika kena restriction, attack biasa

## Combat 1 dan 2
- Attack biasa

## Combat 3
- Jika HP musuh di bawah 15%, attack biasa
- Pakai semua talent dulu, lalu slot 1-8

## Fallback
- Kalau semua cooldown, attack biasa"""

        private fun parseSlotList(raw: String?, fallback: List<String>): List<String> = raw
            ?.split(",")
            ?.map { it.trim().uppercase() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: fallback

        private fun parseFleetSlots(raw: String?): List<Int> = raw
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull()?.takeIf { n -> n in 1..6 } }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(1, 2)

        fun load(context: Context): BotConfig {
            cachedConfig?.let { return it }
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val parsedOrder = parseSlotList(
                prefs.getString("custom_slot_order", null),
                listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8", "ATTACK"),
            )
            val parsedWave12 = parseSlotList(
                prefs.getString("custom_wave12_order", null),
                listOf("ATTACK"),
            )
            val loaded = BotConfig(
                missionMode = MissionMode.fromId(prefs.getString("mission_mode", null)),
                customMissionGrade = MissionGrade.fromId(prefs.getString("custom_mission_grade", null)),
                customMissionTitle = prefs.getString("custom_mission_title", "") ?: "",
                eudemonMonster = EudemonMonster.fromId(prefs.getString("eudemon_monster", null)),
                combatPreset = CombatPreset.fromId(prefs.getString("combat_preset", null)),
                combatScriptText = prefs.getString("combat_script_text", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_MARKDOWN_SCRIPT,
                customSlotOrder = parsedOrder,
                customWave12Order = parsedWave12,
                chargeBelowCpPercent = prefs.getInt("charge_below_cp", 20).coerceIn(0, 80),
                allowCharge = prefs.getBoolean("allow_charge", true),
                chargeCombatScope = ChargeCombatScope.fromId(prefs.getString("charge_combat_scope", null)),
                enemyTargetPriority = EnemyTargetPriority.fromId(prefs.getString("enemy_target_priority", null)),
                finisherAttackHpPercent = prefs.getInt("finisher_attack_hp_pct", 15).coerceIn(0, 45),
                autoRecruitFriends = prefs.getBoolean("auto_recruit_friends", true),
                recruitMode = RecruitMode.fromId(prefs.getString("recruit_mode", null)),
                recruitFriendNames = prefs.getString("recruit_friend_names", "") ?: "",
                recruitTargetCount = prefs.getInt("recruit_target_count", 2).coerceIn(1, 2),
                autoClaimVillagePopups = prefs.getBoolean("auto_claim_village_popups", true),
                targetLevel = prefs.getInt("target_level", 0).coerceIn(0, 100),
                stopAtTargetLevel = prefs.getBoolean("stop_at_target_level", false),
                targetRuns = prefs.getInt("target_runs", 0).coerceAtLeast(0),
                fleetModeEnabled = prefs.getBoolean("fleet_mode_enabled", false),
                fleetSlots = parseFleetSlots(prefs.getString("fleet_slots", null)),
                fleetRunsPerChar = prefs.getInt("fleet_runs_per_char", 10).coerceIn(1, 500),
                autoReconnectEnabled = prefs.getBoolean("auto_reconnect_enabled", true),
                stuckTimeoutSeconds = prefs.getInt("stuck_timeout_sec", 45).coerceIn(20, 300),
                autoRelaunchOnFreeze = prefs.getBoolean("auto_relaunch_on_freeze", true),
                characterSlot = prefs.getInt("character_slot", 1).coerceIn(1, 6),
                discordWebhookUrl = prefs.getString("discord_webhook_url", "") ?: "",
                discordReportEveryRuns = prefs.getInt("discord_report_every_runs", 10).coerceIn(0, 200),
                discordNotifyLevelUp = prefs.getBoolean("discord_notify_level_up", true),
                discordNotifyStuck = prefs.getBoolean("discord_notify_stuck", true),
                discordIncludeScreenshot = prefs.getBoolean("discord_include_screenshot", true),
                discordRemoteEnabled = prefs.getBoolean("discord_remote_enabled", false),
                discordBotToken = prefs.getString("discord_bot_token", "") ?: "",
                discordChannelId = prefs.getString("discord_channel_id", "") ?: "",
                aspectMode = DisplayAspectMode.fromId(prefs.getString("aspect_mode", null)),
                keepScreenOn = prefs.getBoolean("keep_screen_on", true),
                dimScreenWhileRunning = prefs.getBoolean("dim_screen", false),
                loopIntervalMs = prefs.getLong("loop_interval_ms_v2", 18L).coerceIn(12L, 400L),
            )
            cachedConfig = loaded
            return loaded
        }

        fun save(context: Context, config: BotConfig) {
            cachedConfig = config
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("mission_mode", config.missionMode.id)
                .putString("custom_mission_grade", config.customMissionGrade.id)
                .putString("custom_mission_title", config.customMissionTitle)
                .putString("eudemon_monster", config.eudemonMonster.id)
                .putString("combat_preset", config.combatPreset.id)
                .putString("combat_script_text", config.combatScriptText)
                .putString("custom_slot_order", config.customSlotOrder.joinToString(","))
                .putString("custom_wave12_order", config.customWave12Order.joinToString(","))
                .putInt("charge_below_cp", config.chargeBelowCpPercent)
                .putBoolean("allow_charge", config.allowCharge)
                .putString("charge_combat_scope", config.chargeCombatScope.id)
                .putString("enemy_target_priority", config.enemyTargetPriority.id)
                .putInt("finisher_attack_hp_pct", config.finisherAttackHpPercent)
                .putBoolean("auto_recruit_friends", config.autoRecruitFriends)
                .putString("recruit_mode", config.recruitMode.id)
                .putString("recruit_friend_names", config.recruitFriendNames)
                .putInt("recruit_target_count", config.recruitTargetCount)
                .putBoolean("auto_claim_village_popups", config.autoClaimVillagePopups)
                .putInt("target_level", config.targetLevel)
                .putBoolean("stop_at_target_level", config.stopAtTargetLevel)
                .putInt("target_runs", config.targetRuns)
                .putBoolean("fleet_mode_enabled", config.fleetModeEnabled)
                .putString("fleet_slots", config.fleetSlots.joinToString(","))
                .putInt("fleet_runs_per_char", config.fleetRunsPerChar)
                .putBoolean("auto_reconnect_enabled", config.autoReconnectEnabled)
                .putInt("stuck_timeout_sec", config.stuckTimeoutSeconds)
                .putBoolean("auto_relaunch_on_freeze", config.autoRelaunchOnFreeze)
                .putInt("character_slot", config.characterSlot)
                .putString("discord_webhook_url", config.discordWebhookUrl)
                .putInt("discord_report_every_runs", config.discordReportEveryRuns)
                .putBoolean("discord_notify_level_up", config.discordNotifyLevelUp)
                .putBoolean("discord_notify_stuck", config.discordNotifyStuck)
                .putBoolean("discord_include_screenshot", config.discordIncludeScreenshot)
                .putBoolean("discord_remote_enabled", config.discordRemoteEnabled)
                .putString("discord_bot_token", config.discordBotToken)
                .putString("discord_channel_id", config.discordChannelId)
                .putString("aspect_mode", config.aspectMode.id)
                .putBoolean("keep_screen_on", config.keepScreenOn)
                .putBoolean("dim_screen", config.dimScreenWhileRunning)
                .putLong("loop_interval_ms_v2", config.loopIntervalMs)
                .apply()
        }
    }
}

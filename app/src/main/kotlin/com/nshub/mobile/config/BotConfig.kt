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
    }
}

enum class CombatPreset(val id: String, val label: String, val description: String) {
    LV80_ALA_EDGAR(
        id = "lv80_edgar",
        label = "Level 80 ala Edgar (Lv 78 Cepat)",
        description = "Combat 1–2 Attack biasa; Combat 3 pakai Slot 1→2→3→4→5..8, tanpa Charge.",
    ),
    LV70_ALA_EDGAR(
        id = "lv70_edgar",
        label = "Level 70 ala Edgar",
        description = "Combat 1–2 Slot 6→7→8; Combat 3 Slot 1→2→3→4→5, tanpa Charge.",
    ),
    LV60_ALA_EDGAR(
        id = "lv60_edgar",
        label = "Level 60 ala Edgar",
        description = "Prioritas Slot 6→4→1→2→3 lalu Attack biasa, tanpa Charge.",
    ),
    DEFAULT_FAST(
        id = "default_fast",
        label = "Default Cepat (Skill + Auto Charge)",
        description = "Charge jika CP < batas, sisanya pakai Slot 1→8 lalu Attack biasa.",
    ),
    CUSTOM_ORDER(
        id = "custom_order",
        label = "Custom Urutan Slot",
        description = "Ikuti urutan slot yang kamu atur manual di bawah.",
    );

    companion object {
        fun fromId(id: String?): CombatPreset =
            entries.firstOrNull { it.id == id } ?: LV80_ALA_EDGAR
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
    val missionMode: MissionMode = MissionMode.THE_LEGENDARY_WEAPON,
    val customMissionGrade: MissionGrade = MissionGrade.GRADE_A,
    val customMissionTitle: String = "",
    val combatPreset: CombatPreset = CombatPreset.LV80_ALA_EDGAR,
    val customSlotOrder: List<String> = listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8", "ATTACK"),
    val chargeBelowCpPercent: Int = 20,
    val allowCharge: Boolean = true,
    val aspectMode: DisplayAspectMode = DisplayAspectMode.AUTO_BLACKBAR_5_3,
    val keepScreenOn: Boolean = true,
    val dimScreenWhileRunning: Boolean = false,
    val loopIntervalMs: Long = 45L,
    val targetRuns: Int = 0,
) {
    fun effectiveGrade(): MissionGrade =
        if (missionMode == MissionMode.CUSTOM_MISSION) customMissionGrade else missionMode.grade

    fun effectiveTitleQuery(): String =
        if (missionMode == MissionMode.CUSTOM_MISSION) customMissionTitle.trim() else missionMode.titleQuery

    companion object {
        private const val PREFS_NAME = "nshub_mobile_prefs"

        fun load(context: Context): BotConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val rawOrder = prefs.getString("custom_slot_order", null)
            val parsedOrder = rawOrder
                ?.split(",")
                ?.map { it.trim().uppercase() }
                ?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B8", "ATTACK")
            return BotConfig(
                missionMode = MissionMode.fromId(prefs.getString("mission_mode", null)),
                customMissionGrade = MissionGrade.fromId(prefs.getString("custom_mission_grade", null)),
                customMissionTitle = prefs.getString("custom_mission_title", "") ?: "",
                combatPreset = CombatPreset.fromId(prefs.getString("combat_preset", null)),
                customSlotOrder = parsedOrder,
                chargeBelowCpPercent = prefs.getInt("charge_below_cp", 20).coerceIn(0, 80),
                allowCharge = prefs.getBoolean("allow_charge", true),
                aspectMode = DisplayAspectMode.fromId(prefs.getString("aspect_mode", null)),
                keepScreenOn = prefs.getBoolean("keep_screen_on", true),
                dimScreenWhileRunning = prefs.getBoolean("dim_screen", false),
                loopIntervalMs = prefs.getLong("loop_interval_ms", 45L).coerceIn(30L, 400L),
                targetRuns = prefs.getInt("target_runs", 0).coerceAtLeast(0),
            )
        }

        fun save(context: Context, config: BotConfig) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("mission_mode", config.missionMode.id)
                .putString("custom_mission_grade", config.customMissionGrade.id)
                .putString("custom_mission_title", config.customMissionTitle)
                .putString("combat_preset", config.combatPreset.id)
                .putString("custom_slot_order", config.customSlotOrder.joinToString(","))
                .putInt("charge_below_cp", config.chargeBelowCpPercent)
                .putBoolean("allow_charge", config.allowCharge)
                .putString("aspect_mode", config.aspectMode.id)
                .putBoolean("keep_screen_on", config.keepScreenOn)
                .putBoolean("dim_screen", config.dimScreenWhileRunning)
                .putLong("loop_interval_ms", config.loopIntervalMs)
                .putInt("target_runs", config.targetRuns)
                .apply()
        }
    }
}

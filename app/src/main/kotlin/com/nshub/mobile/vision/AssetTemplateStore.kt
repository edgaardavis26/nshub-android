package com.nshub.mobile.vision

import android.content.Context
import android.graphics.BitmapFactory

/**
 * Loads bundled 960x576 Ninja Saga PNG templates from `assets/templates/` and pre-scales them
 * directly to canonical 480x288 for ultra-fast matching.
 * Also pre-slices long mission title templates (`mission_*`) into LEFT + RIGHT word halves so
 * Android Flash/Ruffle letter-spacing differences never cause missed mission rows!
 */
class AssetTemplateStore(
    private val templates: Map<String, List<GrayTemplate>>,
    private val splitTitleHalves: Map<String, Pair<List<GrayTemplate>, List<GrayTemplate>>> = emptyMap(),
) {
    fun get(name: String): List<GrayTemplate> = templates[name].orEmpty()

    fun getTitleHalves(name: String): Pair<List<GrayTemplate>, List<GrayTemplate>>? = splitTitleHalves[name]

    fun primary(name: String): GrayTemplate? = templates[name]?.firstOrNull()

    fun size(): Int = templates.size

    companion object {
        private val DUAL_SCALE_TEMPLATES = setOf(
            "btn_mission_room",
            "btn_grade_a_mission",
            "btn_mission_next_page",
            "btn_mission_confirm_ok",
            "btn_attack",
            "btn_level_up_ok",
            "btn_mission_success_ok",
            "btn_mission_victory_ok",
            "btn_recruit",
            "btn_recruit_error_ok",
            "btn_win_close",
            "btn_hunting_house",
            "btn_eudemon_garden",
            "btn_eudemon_battle",
            "btn_eudemon_page_next",
            "btn_battle_green",
            "btn_battle_orange",
            "btn_event_turkey",
            "eudemon_garden_header",
            "team_badge",
            "team_badge_0_2",
            "team_badge_1_2",
            "team_badge_2_2",
            "mission_legendary_weapon",
            "mission_save_the_temple",
            "mission_fierce_cats",
            "mission_assassins_plot",
            "mission_blacksmith_trouble",
            "mission_rock_village",
        )

        private val TRIPLE_SCALE_POPUPS = setOf(
            "btn_mission_room",
            "btn_grade_a_mission",
            "btn_mission_next_page",
            "btn_level_up_ok",
            "btn_mission_success_ok",
            "btn_mission_victory_ok",
            "btn_mission_confirm_ok",
            "level_up_banner",
            "mission_success_banner",
            "mission_victory_banner",
        )

        private val CHAR_SELECT_SCALES = setOf(
            "popup_select_character",
            "btn_play_character",
            "btn_char_play",
        )

        private val SPLIT_MISSION_TITLES = setOf(
            "mission_legendary_weapon",
            "mission_save_the_temple",
            "mission_fierce_cats",
            "mission_assassins_plot",
            "mission_blacksmith_trouble",
            "mission_rock_village",
        )

        private fun buildVariants(key: String, fullResBase: GrayTemplate): List<GrayTemplate> {
            val half = fullResBase.scaled(0.495f)
            return when {
                key in CHAR_SELECT_SCALES -> listOf(
                    half,
                    fullResBase.scaled(0.435f),
                    fullResBase.scaled(0.385f),
                    fullResBase.scaled(0.555f),
                )
                key in TRIPLE_SCALE_POPUPS -> listOf(
                    half,
                    fullResBase.scaled(0.450f),
                    fullResBase.scaled(0.545f),
                )
                key in DUAL_SCALE_TEMPLATES -> listOf(half, fullResBase.scaled(0.465f))
                else -> listOf(half)
            }
        }

        private fun buildSplitHalves(key: String, frame: RgbFrame): Pair<List<GrayTemplate>, List<GrayTemplate>>? {
            if (key !in SPLIT_MISSION_TITLES || frame.width < 80) return null
            val mid = frame.width / 2
            val leftFrame = frame.cropAndResize(0, 0, mid, frame.height, mid, frame.height)
            val rightW = frame.width - mid
            val rightFrame = frame.cropAndResize(mid, 0, rightW, frame.height, rightW, frame.height)
            val leftBase = GrayTemplate.fromRgbFrame("${key}_L", leftFrame)
            val rightBase = GrayTemplate.fromRgbFrame("${key}_R", rightFrame)
            return listOf(leftBase.scaled(0.495f), leftBase.scaled(0.465f)) to
                listOf(rightBase.scaled(0.495f), rightBase.scaled(0.465f))
        }

        fun loadFromAssets(context: Context): AssetTemplateStore {
            val map = linkedMapOf<String, List<GrayTemplate>>()
            val halves = linkedMapOf<String, Pair<List<GrayTemplate>, List<GrayTemplate>>>()
            val assetMgr = context.assets
            val files = assetMgr.list("templates").orEmpty()
            for (fileName in files) {
                if (!fileName.endsWith(".png", ignoreCase = true)) continue
                val key = fileName.removeSuffix(".png")
                val bmp = assetMgr.open("templates/$fileName").use { BitmapFactory.decodeStream(it) } ?: continue
                val w = bmp.width
                val h = bmp.height
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                bmp.recycle()
                val rawFrame = RgbFrame(w, h, pixels)
                val base = GrayTemplate.fromRgbFrame(key, rawFrame)
                map[key] = buildVariants(key, base)
                buildSplitHalves(key, rawFrame)?.let { halves[key] = it }
            }
            return AssetTemplateStore(map, halves)
        }

        fun fromRawMap(raw: Map<String, RgbFrame>): AssetTemplateStore {
            val map = linkedMapOf<String, List<GrayTemplate>>()
            val halves = linkedMapOf<String, Pair<List<GrayTemplate>, List<GrayTemplate>>>()
            for ((key, frame) in raw) {
                val base = GrayTemplate.fromRgbFrame(key, frame)
                map[key] = buildVariants(key, base)
                buildSplitHalves(key, frame)?.let { halves[key] = it }
            }
            return AssetTemplateStore(map, halves)
        }
    }
}

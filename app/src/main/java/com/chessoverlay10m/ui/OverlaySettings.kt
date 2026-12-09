package com.chessoverlay10m.ui

import android.content.Context
import android.content.SharedPreferences
import com.chessoverlay10m.vision.EvalBarBbox

/**
 * Persistent user configuration for automatic side detection, board calibration,
 * evaluation bar (`eval_bar_bbox`) calibration, Stockfish strength, and training alerts.
 */
data class OverlayConfigSnapshot(
    val autoDetectSide: Boolean,
    val flipped: Boolean,
    val showArrowsAlways: Boolean,
    val boardTopPercent: Int,
    val boardMarginPercent: Int,
    val evalBarEnabled: Boolean,
    val evalBarLeftPercent: Int,
    val evalBarTopPercent: Int,
    val evalBarWidthPercent: Int,
    val evalBarHeightPercent: Int,
    val evalBarBboxSpec: String,
    val elo: Int,
    val blunderDropCp: Int,
    val movetimeMs: Int
) {
    fun resolveEvalBarBbox(screenWidth: Int, screenHeight: Int): EvalBarBbox? {
        if (!evalBarEnabled) return null
        return EvalBarBbox.fromScreenPercentages(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            leftPercent = evalBarLeftPercent,
            topPercent = evalBarTopPercent,
            widthPercent = evalBarWidthPercent,
            heightPercent = evalBarHeightPercent
        )
    }
}

class OverlaySettings(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var autoDetectSide: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DETECT_SIDE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DETECT_SIDE, value).apply()

    var flipped: Boolean
        get() = prefs.getBoolean(KEY_FLIPPED, false)
        set(value) = prefs.edit().putBoolean(KEY_FLIPPED, value).apply()

    var showArrowsAlways: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ARROWS_ALWAYS, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_ARROWS_ALWAYS, value).apply()

    var boardTopPercent: Int
        get() = prefs.getInt(KEY_BOARD_TOP_PERCENT, 22)
        set(value) = prefs.edit().putInt(KEY_BOARD_TOP_PERCENT, value.coerceIn(0, 60)).apply()

    var boardMarginPercent: Int
        get() = prefs.getInt(KEY_BOARD_MARGIN_PERCENT, 3)
        set(value) = prefs.edit().putInt(KEY_BOARD_MARGIN_PERCENT, value.coerceIn(0, 20)).apply()

    var evalBarEnabled: Boolean
        get() = prefs.getBoolean(KEY_EVAL_BAR_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_EVAL_BAR_ENABLED, value).apply()

    var evalBarLeftPercent: Int
        get() = readEvalBarTuple()[0]
        set(value) {
            val t = readEvalBarTuple()
            writeEvalBarTuple(value.coerceIn(0, 96), t[1], t[2], t[3])
        }

    var evalBarTopPercent: Int
        get() = readEvalBarTuple()[1]
        set(value) {
            val t = readEvalBarTuple()
            writeEvalBarTuple(t[0], value.coerceIn(0, 85), t[2], t[3])
        }

    var evalBarWidthPercent: Int
        get() = readEvalBarTuple()[2]
        set(value) {
            val t = readEvalBarTuple()
            writeEvalBarTuple(t[0], t[1], value.coerceIn(1, 95), t[3])
        }

    var evalBarHeightPercent: Int
        get() = readEvalBarTuple()[3]
        set(value) {
            val t = readEvalBarTuple()
            writeEvalBarTuple(t[0], t[1], t[2], value.coerceIn(2, 90))
        }

    /**
     * Canonical `eval_bar_bbox` configuration string (`"left%,top%,width%,height%"`).
     */
    var evalBarBbox: String
        get() = prefs.getString(KEY_EVAL_BAR_BBOX, DEFAULT_EVAL_BAR_BBOX) ?: DEFAULT_EVAL_BAR_BBOX
        set(value) = prefs.edit().putString(KEY_EVAL_BAR_BBOX, value).apply()

    var elo: Int
        get() = prefs.getInt(KEY_STOCKFISH_ELO, 1600)
        set(value) = prefs.edit().putInt(KEY_STOCKFISH_ELO, value.coerceIn(1320, 2850)).apply()

    var blunderDropCp: Int
        get() = prefs.getInt(KEY_BLUNDER_DROP_CP, 150)
        set(value) = prefs.edit().putInt(KEY_BLUNDER_DROP_CP, value.coerceIn(50, 400)).apply()

    var movetimeMs: Int
        get() = prefs.getInt(KEY_MOVETIME_MS, 200)
        set(value) = prefs.edit().putInt(KEY_MOVETIME_MS, value.coerceIn(50, 1000)).apply()

    fun snapshot(): OverlayConfigSnapshot {
        val tuple = readEvalBarTuple()
        return OverlayConfigSnapshot(
            autoDetectSide = autoDetectSide,
            flipped = flipped,
            showArrowsAlways = showArrowsAlways,
            boardTopPercent = boardTopPercent,
            boardMarginPercent = boardMarginPercent,
            evalBarEnabled = evalBarEnabled,
            evalBarLeftPercent = tuple[0],
            evalBarTopPercent = tuple[1],
            evalBarWidthPercent = tuple[2],
            evalBarHeightPercent = tuple[3],
            evalBarBboxSpec = evalBarBbox,
            elo = elo,
            blunderDropCp = blunderDropCp,
            movetimeMs = movetimeMs
        )
    }

    private fun readEvalBarTuple(): IntArray {
        val raw = evalBarBbox.split(',')
        if (raw.size == 4) {
            val l = raw[0].trim().toIntOrNull()
            val t = raw[1].trim().toIntOrNull()
            val w = raw[2].trim().toIntOrNull()
            val h = raw[3].trim().toIntOrNull()
            if (l != null && t != null && w != null && h != null) {
                return intArrayOf(
                    l.coerceIn(0, 96),
                    t.coerceIn(0, 85),
                    w.coerceIn(1, 95),
                    h.coerceIn(2, 90)
                )
            }
        }
        return intArrayOf(0, 22, 3, 45)
    }

    private fun writeEvalBarTuple(l: Int, t: Int, w: Int, h: Int) {
        evalBarBbox = "$l,$t,$w,$h"
    }

    companion object {
        private const val PREFS_NAME = "chess_overlay_10m_prefs"
        private const val KEY_AUTO_DETECT_SIDE = "auto_detect_side"
        private const val KEY_FLIPPED = "flipped"
        private const val KEY_SHOW_ARROWS_ALWAYS = "show_arrows_always"
        private const val KEY_BOARD_TOP_PERCENT = "board_top_percent"
        private const val KEY_BOARD_MARGIN_PERCENT = "board_margin_percent"
        private const val KEY_EVAL_BAR_ENABLED = "eval_bar_enabled"
        const val KEY_EVAL_BAR_BBOX = "eval_bar_bbox"
        private const val DEFAULT_EVAL_BAR_BBOX = "0,22,3,45"
        private const val KEY_STOCKFISH_ELO = "stockfish_elo"
        private const val KEY_BLUNDER_DROP_CP = "blunder_drop_cp"
        private const val KEY_MOVETIME_MS = "movetime_ms"
    }
}

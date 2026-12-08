package com.chessoverlay10m.ui

import android.content.Context
import android.content.SharedPreferences

/**
 * Persistent user configuration for board calibration, Stockfish strength, and training alerts.
 */
data class OverlayConfigSnapshot(
    val flipped: Boolean,
    val showArrowsAlways: Boolean,
    val boardTopPercent: Int,
    val boardMarginPercent: Int,
    val elo: Int,
    val blunderDropCp: Int,
    val movetimeMs: Int
)

class OverlaySettings(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var flipped: Boolean
        get() = prefs.getBoolean(KEY_FLIPPED, false)
        set(value) = prefs.edit().putBoolean(KEY_FLIPPED, value).apply()

    var showArrowsAlways: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ARROWS_ALWAYS, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_ARROWS_ALWAYS, value).apply()

    var boardTopPercent: Int
        get() = prefs.getInt(KEY_BOARD_TOP_PERCENT, 22)
        set(value) = prefs.edit().putInt(KEY_BOARD_TOP_PERCENT, value.coerceIn(0, 60)).apply()

    var boardMarginPercent: Int
        get() = prefs.getInt(KEY_BOARD_MARGIN_PERCENT, 0)
        set(value) = prefs.edit().putInt(KEY_BOARD_MARGIN_PERCENT, value.coerceIn(0, 20)).apply()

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
        return OverlayConfigSnapshot(
            flipped = flipped,
            showArrowsAlways = showArrowsAlways,
            boardTopPercent = boardTopPercent,
            boardMarginPercent = boardMarginPercent,
            elo = elo,
            blunderDropCp = blunderDropCp,
            movetimeMs = movetimeMs
        )
    }

    companion object {
        private const val PREFS_NAME = "chess_overlay_10m_prefs"
        private const val KEY_FLIPPED = "flipped"
        private const val KEY_SHOW_ARROWS_ALWAYS = "show_arrows_always"
        private const val KEY_BOARD_TOP_PERCENT = "board_top_percent"
        private const val KEY_BOARD_MARGIN_PERCENT = "board_margin_percent"
        private const val KEY_STOCKFISH_ELO = "stockfish_elo"
        private const val KEY_BLUNDER_DROP_CP = "blunder_drop_cp"
        private const val KEY_MOVETIME_MS = "movetime_ms"
    }
}

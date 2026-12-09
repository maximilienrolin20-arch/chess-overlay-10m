package com.chessoverlay10m.engine

/**
 * Single principal variation line parsed from Stockfish UCI `info ... multipv <k> ... pv <moves>`.
 */
data class PvLine(
    val multipv: Int,
    val move: String,
    val ponder: String? = null,
    val evalCp: Int? = null,
    val mateIn: Int? = null,
    val depth: Int = 0
)

/**
 * Structured result of a local Stockfish UCI evaluation for a single position,
 * including all `MultiPV` candidate lines for anti-repetition move selection.
 */
data class EngineAnalysis(
    val bestMove: String?,
    val ponder: String? = null,
    val evalCp: Int? = null,
    val mateIn: Int? = null,
    val depth: Int = 0,
    val multiPvLines: List<PvLine> = emptyList()
)

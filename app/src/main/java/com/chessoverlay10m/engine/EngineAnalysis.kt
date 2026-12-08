package com.chessoverlay10m.engine

/**
 * Structured result of a local Stockfish UCI evaluation for a single position.
 */
data class EngineAnalysis(
    val bestMove: String?,
    val ponder: String? = null,
    val evalCp: Int? = null,
    val mateIn: Int? = null,
    val depth: Int = 0
)

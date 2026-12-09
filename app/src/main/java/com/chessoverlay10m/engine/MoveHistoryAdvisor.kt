package com.chessoverlay10m.engine

import com.chessoverlay10m.vision.ChessPosition
import com.chessoverlay10m.vision.PieceLabel

enum class RepetitionReason {
    JUST_PLAYED_MOVE,
    IMMEDIATE_BACK_AND_FORTH,
    REPEATS_RECENT_POSITION,
    RECOMMENDATION_LOOP
}

data class PlayedMoveRecord(
    val uci: String,
    val playedByWhite: Boolean,
    val resultingPositionKey: String
)

data class MoveSelectionResult(
    val recommendedMove: String?,
    val ponderMove: String?,
    val selectedPvRank: Int,
    val evalCp: Int?,
    val mateIn: Int?,
    val antiRepetitionApplied: Boolean = false,
    val repetitionWarning: Boolean = false,
    val avoidedMove: String? = null,
    val reason: RepetitionReason? = null
)

/**
 * Anti-repetition advisor keeping a bounded history of recently played UCI moves
 * and recently evaluated FEN positions.
 *
 * Prevents recommending in a loop a move that was just played, an immediate non-capturing
 * back-and-forth (`A->B` followed immediately by `B->A`), or a move leading back into an
 * already-visited position. When `PV1` is repetitive, automatically promotes the next
 * non-repetitive candidate from `MultiPV` (or flags `repetitionWarning = true` if none exists).
 */
class MoveHistoryAdvisor(
    private val maxHistoryPlies: Int = 32
) {
    private val evaluatedFens = ArrayDeque<String>()
    private val evaluatedPositionKeys = ArrayDeque<String>()
    private val playedMoves = ArrayDeque<PlayedMoveRecord>()
    private val whiteRecommendations = ArrayDeque<String>()
    private val blackRecommendations = ArrayDeque<String>()

    fun reset() {
        evaluatedFens.clear()
        evaluatedPositionKeys.clear()
        playedMoves.clear()
        whiteRecommendations.clear()
        blackRecommendations.clear()
    }

    fun recentPlayedMoves(): List<String> = playedMoves.map { it.uci }

    fun recentEvaluatedFens(): List<String> = evaluatedFens.toList()

    /**
     * Record a newly reached position (and optional played move UCI), then select the best
     * non-repetitive recommendation from `analysis` (`PV1`, falling back to `MultiPV 2..N`).
     */
    fun selectBestMove(
        fen: String,
        analysis: EngineAnalysis,
        explicitPlayedMoveUci: String? = null
    ): MoveSelectionResult {
        val cleanFen = fen.trim()
        val posKey = ChessPosition.canonicalPositionKey(cleanFen)
        val currentPos = runCatching { ChessPosition.fromFen(cleanFen) }.getOrNull()
        val whiteToMove = currentPos?.whiteToMove
            ?: (cleanFen.split(Regex("\\s+")).getOrNull(1) != "b")

        val isNewPositionStep = evaluatedPositionKeys.lastOrNull() != posKey
        if (isNewPositionStep) {
            val prevFen = evaluatedFens.lastOrNull()
            val inferredMove = explicitPlayedMoveUci?.takeIf { it.length >= 4 }
                ?: if (prevFen != null) ChessPosition.inferMoveUci(prevFen, cleanFen) else null

            if (inferredMove != null) {
                val moverWasWhite = if (prevFen != null) {
                    prevFen.trim().split(Regex("\\s+")).getOrNull(1) != "b"
                } else {
                    !whiteToMove
                }
                appendBounded(
                    playedMoves,
                    PlayedMoveRecord(
                        uci = inferredMove,
                        playedByWhite = moverWasWhite,
                        resultingPositionKey = posKey
                    )
                )
            }

            appendBounded(evaluatedFens, cleanFen)
            appendBounded(evaluatedPositionKeys, posKey)
        }

        val candidates = buildOrderedCandidates(analysis)
        if (candidates.isEmpty()) {
            return MoveSelectionResult(
                recommendedMove = null,
                ponderMove = analysis.ponder,
                selectedPvRank = 1,
                evalCp = analysis.evalCp,
                mateIn = analysis.mateIn
            )
        }

        val pv1 = candidates.first()
        val pv1Repetition = detectRepetitionReason(pv1.move, currentPos, whiteToMove)
        val sideRecHistory = if (whiteToMove) whiteRecommendations else blackRecommendations

        if (pv1Repetition == null) {
            if (isNewPositionStep) {
                appendBounded(sideRecHistory, pv1.move, maxSize = 12)
            }
            return MoveSelectionResult(
                recommendedMove = pv1.move,
                ponderMove = pv1.ponder ?: analysis.ponder,
                selectedPvRank = pv1.multipv,
                evalCp = pv1.evalCp ?: analysis.evalCp,
                mateIn = pv1.mateIn ?: analysis.mateIn,
                antiRepetitionApplied = false,
                repetitionWarning = false
            )
        }

        // PV1 repeats a move or position: search MultiPV 2..N for a non-repetitive alternative
        val pv1NotGettingMated = pv1.mateIn == null || pv1.mateIn >= 0
        for (alt in candidates.drop(1)) {
            val altReason = detectRepetitionReason(alt.move, currentPos, whiteToMove)
            val blundersIntoForcedMate = pv1NotGettingMated && (alt.mateIn != null && alt.mateIn < 0)
            if (altReason == null && !blundersIntoForcedMate) {
                if (isNewPositionStep) {
                    appendBounded(sideRecHistory, alt.move, maxSize = 12)
                }
                return MoveSelectionResult(
                    recommendedMove = alt.move,
                    ponderMove = alt.ponder,
                    selectedPvRank = alt.multipv,
                    evalCp = alt.evalCp ?: analysis.evalCp,
                    mateIn = alt.mateIn ?: analysis.mateIn,
                    antiRepetitionApplied = true,
                    repetitionWarning = false,
                    avoidedMove = pv1.move,
                    reason = pv1Repetition
                )
            }
        }

        // No non-repetitive MultiPV alternative available: keep PV1 and explicitly signal repetition
        if (isNewPositionStep) {
            appendBounded(sideRecHistory, pv1.move, maxSize = 12)
        }
        return MoveSelectionResult(
            recommendedMove = pv1.move,
            ponderMove = pv1.ponder ?: analysis.ponder,
            selectedPvRank = pv1.multipv,
            evalCp = pv1.evalCp ?: analysis.evalCp,
            mateIn = pv1.mateIn ?: analysis.mateIn,
            antiRepetitionApplied = false,
            repetitionWarning = true,
            avoidedMove = null,
            reason = pv1Repetition
        )
    }

    private fun buildOrderedCandidates(analysis: EngineAnalysis): List<PvLine> {
        val ordered = ArrayList<PvLine>(analysis.multiPvLines.size + 1)
        val seenMoves = HashSet<String>()

        val sortedPvs = analysis.multiPvLines.sortedBy { it.multipv }
        val primary = analysis.bestMove?.takeIf { it.isNotBlank() }

        if (primary != null) {
            val matchingPv = sortedPvs.firstOrNull { it.move == primary }
            ordered.add(
                matchingPv ?: PvLine(
                    multipv = 1,
                    move = primary,
                    ponder = analysis.ponder,
                    evalCp = analysis.evalCp,
                    mateIn = analysis.mateIn,
                    depth = analysis.depth
                )
            )
            seenMoves.add(primary)
        }

        for (pv in sortedPvs) {
            if (pv.move.isNotBlank() && seenMoves.add(pv.move)) {
                ordered.add(pv)
            }
        }
        return ordered
    }

    private fun detectRepetitionReason(
        candidateUci: String,
        currentPos: ChessPosition?,
        whiteToMove: Boolean
    ): RepetitionReason? {
        if (candidateUci.length < 4) return null

        // 1. Never recommend the exact move string that was literally just played
        val lastOverall = playedMoves.lastOrNull()
        if (lastOverall != null && lastOverall.uci == candidateUci) {
            return RepetitionReason.JUST_PLAYED_MOVE
        }

        // 2. Simulate candidate move on current board and check against recent evaluated FEN keys
        var isCaptureMove = false
        if (currentPos != null) {
            val targetSq = candidateUci.substring(2, 4)
            val targetPiece = runCatching { currentPos.pieceAt(targetSq) }.getOrNull()
            isCaptureMove = targetPiece != null && targetPiece != PieceLabel.EMPTY

            val legalMatch = currentPos.generateLegalMoves().firstOrNull { move ->
                move.toUci() == candidateUci ||
                    (candidateUci.length == 4 && move.toUci().startsWith(candidateUci))
            }
            if (legalMatch != null) {
                if (legalMatch.isEnPassant) {
                    isCaptureMove = true
                }
                val nextPos = currentPos.applyMove(legalMatch)
                val nextKey = ChessPosition.canonicalPositionKey(nextPos.toFen())
                if (evaluatedPositionKeys.contains(nextKey)) {
                    return RepetitionReason.REPEATS_RECENT_POSITION
                }
            }
        }

        // 3. Check immediate non-capturing back-and-forth (A -> B on last turn, B -> A now)
        val sameSideMoves = playedMoves.filter { it.playedByWhite == whiteToMove }
        val lastSameSide = sameSideMoves.lastOrNull()
        if (!isCaptureMove && lastSameSide != null && isImmediateReverse(lastSameSide.uci, candidateUci)) {
            return RepetitionReason.IMMEDIATE_BACK_AND_FORTH
        }

        // 4. Check oscillation loop (same non-capturing move already played & reversed recently)
        if (!isCaptureMove && sameSideMoves.takeLast(4).count { it.uci == candidateUci } >= 1) {
            val prev2 = sameSideMoves.takeLast(2)
            if (prev2.size == 2 &&
                prev2[0].uci == candidateUci &&
                isImmediateReverse(prev2[0].uci, prev2[1].uci)
            ) {
                return RepetitionReason.RECOMMENDATION_LOOP
            }
        }

        val sideRecs = if (whiteToMove) whiteRecommendations else blackRecommendations
        val recTail = sideRecs.takeLast(3)
        if (!isCaptureMove && recTail.size >= 2) {
            val lastRec = recTail.last()
            if (isImmediateReverse(lastRec, candidateUci) &&
                recTail.dropLast(1).any { it == candidateUci }
            ) {
                return RepetitionReason.RECOMMENDATION_LOOP
            }
        }

        return null
    }

    private fun <T> appendBounded(deque: ArrayDeque<T>, item: T, maxSize: Int = maxHistoryPlies) {
        while (deque.size >= maxSize) {
            deque.removeFirst()
        }
        deque.addLast(item)
    }

    companion object {
        fun isImmediateReverse(moveA: String, moveB: String): Boolean {
            if (moveA.length != 4 || moveB.length != 4) return false
            val fromA = moveA.substring(0, 2)
            val toA = moveA.substring(2, 4)
            val fromB = moveB.substring(0, 2)
            val toB = moveB.substring(2, 4)
            return fromA == toB && toA == fromB
        }
    }
}

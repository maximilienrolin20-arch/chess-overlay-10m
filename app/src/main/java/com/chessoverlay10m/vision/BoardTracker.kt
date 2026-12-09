package com.chessoverlay10m.vision

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.min

/**
 * Screen-space square calibration describing where the 8x8 chessboard sits on screen.
 */
data class BoardCalibration(
    val left: Int,
    val top: Int,
    val size: Int,
    val flipped: Boolean = false,
    val autoDetectSide: Boolean = true
) {
    companion object {
        /**
         * Build a square calibration box from portrait/landscape screen dimensions,
         * vertical top offset percentage (0..60%), and horizontal side margin percentage (0..20%).
         */
        fun fromScreenPercentages(
            screenWidth: Int,
            screenHeight: Int,
            topPercent: Int,
            sideMarginPercent: Int,
            flipped: Boolean,
            autoDetectSide: Boolean = true
        ): BoardCalibration {
            val horizontalPad = ((screenWidth * sideMarginPercent.coerceIn(0, 35)) / 100)
            val maxSquare = min(
                (screenWidth - 2 * horizontalPad).coerceAtLeast(64),
                screenHeight.coerceAtLeast(64)
            )
            val topPx = ((screenHeight * topPercent.coerceIn(0, 80)) / 100)
                .coerceIn(0, (screenHeight - maxSquare).coerceAtLeast(0))
            val leftPx = ((screenWidth - maxSquare) / 2).coerceAtLeast(0)
            return BoardCalibration(
                left = leftPx,
                top = topPx,
                size = maxSquare,
                flipped = flipped,
                autoDetectSide = autoDetectSide
            )
        }
    }
}

data class TrackingSnapshot(
    val fen: String,
    val whiteToMove: Boolean,
    val detectedFlipped: Boolean,
    val stableFrame: Boolean,
    val positionChanged: Boolean,
    val changedSquares: Set<String>,
    val plyCount: Int = 0,
    val lastPlayedMoveUci: String? = null,
    val newGameDetected: Boolean = false
) {
    val userPlaysWhite: Boolean
        get() = !detectedFlipped
}

/**
 * Vision & differential FEN tracker with persistent 64-square memory (`a1`–`h8`):
 * 1. Automatically detects user side (White vs Black -> `flipped`) by inspecting bottom rows
 *    (visual rows 6–7 = ranks 1–2 vs top visual rows 0–1 = ranks 7–8) as soon as a board stabilizes.
 * 2. Maintains a persistent 64-square piece grid (`squareMemory`) and per-square visual reference
 *    patches (`patchMemory`) across moves so unmodified pieces are never lost.
 * 3. Filters out unstable animation frames over `stabilityPolls` consecutive reads.
 * 4. Computes per-square Mean Absolute Error (`MAE`) to reclassify and update ONLY modified squares.
 * 5. Validates every White and Black move, updates active turn (`w` / `b`), records move/FEN history,
 *    and reconstructs the complete FEN for immediate Stockfish re-evaluation.
 */
class BoardTracker(
    private val classifier: PieceClassifier = HeuristicPieceClassifier(),
    private val squareDiffThreshold: Float = 12.0f,
    private val stabilityPolls: Int = 2,
    private val minConfidence: Float = 0.65f,
    initialFen: String = ChessPosition.STARTING_FEN
) {
    private var position: ChessPosition = ChessPosition.fromFen(initialFen)

    // Persistent 64-square memory (0 = a1 .. 63 = h8) preserved across moves
    private val squareMemory: Array<PieceLabel> = position.copySquares()
    private val patchMemory: Array<SquarePatch?> = arrayOfNulls(64)

    private var prevObservedVisual: Array<Array<SquarePatch>>? = null
    private var boardSynchronized: Boolean = false
    private var activeFlipped: Boolean = false
    private var orientationInitialized: Boolean = false
    private var stableCount: Int = 0
    private var trackedPlyCount: Int = 0
    private var lastDetectedMoveUci: String? = null

    private val playedMovesUci = ArrayDeque<String>()
    private val fenHistory = ArrayDeque<String>()

    val currentFen: String
        get() = position.toFen()

    val isWhiteToMove: Boolean
        get() = position.whiteToMove

    val isFlipped: Boolean
        get() = activeFlipped

    val moveHistoryUci: List<String>
        get() = playedMovesUci.toList()

    val evaluatedFenHistory: List<String>
        get() = fenHistory.toList()

    /**
     * Immutable `a1`–`h8` snapshot of the persistent 64-square piece memory.
     */
    fun squareMemorySnapshot(): Map<String, PieceLabel> {
        val map = LinkedHashMap<String, PieceLabel>(64)
        for (idx in 0 until 64) {
            map[ChessPosition.indexToAlgebraic(idx)] = squareMemory[idx]
        }
        return map
    }

    fun pieceOnSquare(algebraic: String): PieceLabel {
        return squareMemory[ChessPosition.algebraicToIndex(algebraic)]
    }

    fun resetGame(fen: String = ChessPosition.STARTING_FEN) {
        position = ChessPosition.fromFen(fen)
        val freshSquares = position.copySquares()
        System.arraycopy(freshSquares, 0, squareMemory, 0, 64)
        patchMemory.fill(null)
        prevObservedVisual = null
        boardSynchronized = false
        orientationInitialized = false
        stableCount = 0
        trackedPlyCount = 0
        lastDetectedMoveUci = null
        playedMovesUci.clear()
        fenHistory.clear()
    }

    /**
     * Crop the calibrated board region from a screen capture Bitmap and run differential tracking.
     */
    fun processFrame(frameBitmap: Bitmap, calibration: BoardCalibration): TrackingSnapshot {
        val safeLeft = calibration.left.coerceIn(0, (frameBitmap.width - 8).coerceAtLeast(0))
        val safeTop = calibration.top.coerceIn(0, (frameBitmap.height - 8).coerceAtLeast(0))
        val maxAvailSize = min(frameBitmap.width - safeLeft, frameBitmap.height - safeTop)
        val boardSize = calibration.size.coerceIn(8, maxAvailSize.coerceAtLeast(8))

        val boardPixels = IntArray(boardSize * boardSize)
        frameBitmap.getPixels(
            boardPixels,
            0,
            boardSize,
            safeLeft,
            safeTop,
            boardSize,
            boardSize
        )
        return processBoardPixels(
            boardPixels = boardPixels,
            boardWidth = boardSize,
            boardHeight = boardSize,
            flipped = calibration.flipped,
            autoDetectSide = calibration.autoDetectSide
        )
    }

    /**
     * Core pipeline operating on a cropped board ARGB pixel buffer (directly testable on JVM).
     */
    fun processBoardPixels(
        boardPixels: IntArray,
        boardWidth: Int,
        boardHeight: Int,
        flipped: Boolean = false,
        autoDetectSide: Boolean = true
    ): TrackingSnapshot {
        if (!autoDetectSide && (!orientationInitialized || activeFlipped != flipped)) {
            activeFlipped = flipped
            orientationInitialized = true
            boardSynchronized = false
            patchMemory.fill(null)
        } else if (!orientationInitialized) {
            activeFlipped = flipped
        }

        val visualPatches = extractVisualGrid8x8(boardPixels, boardWidth, boardHeight)

        // 1. Anti-animation stability filter in screen/visual space (orientation-independent)
        val lastVisual = prevObservedVisual
        if (lastVisual == null) {
            prevObservedVisual = visualPatches
            stableCount = 1
        } else {
            val maxVisualMae = computeMaxVisualMae(visualPatches, lastVisual)
            prevObservedVisual = visualPatches
            if (maxVisualMae < squareDiffThreshold) {
                stableCount++
            } else {
                stableCount = 1
            }
        }

        if (stableCount < stabilityPolls) {
            return TrackingSnapshot(
                fen = position.toFen(),
                whiteToMove = position.whiteToMove,
                detectedFlipped = activeFlipped,
                stableFrame = false,
                positionChanged = false,
                changedSquares = emptySet(),
                plyCount = trackedPlyCount,
                lastPlayedMoveUci = lastDetectedMoveUci
            )
        }

        // 2. Automatic camp detection (bottom visual rows 6–7 vs top visual rows 0–1)
        if (autoDetectSide && (!orientationInitialized || !boardSynchronized)) {
            val detected = detectFlippedFromVisualRows(visualPatches)
            if (detected != null) {
                activeFlipped = detected
            }
            orientationInitialized = true
        }

        var currentGrid = mapVisualToAlgebraic(visualPatches, activeFlipped)

        // 3. Initial settled board synchronization (populates 64-square persistent memory)
        if (!boardSynchronized) {
            synchronizeInitialBoard(currentGrid)
            boardSynchronized = true
            val fen = position.toFen()
            recordFenInHistory(fen)
            return TrackingSnapshot(
                fen = fen,
                whiteToMove = position.whiteToMove,
                detectedFlipped = activeFlipped,
                stableFrame = true,
                positionChanged = true,
                changedSquares = currentGrid.keys,
                plyCount = trackedPlyCount,
                lastPlayedMoveUci = lastDetectedMoveUci
            )
        }

        // 4. Per-square MAE diffing against persistent 64-square patchMemory
        val modifiedSquares = LinkedHashSet<String>()
        for ((sqName, currPatch) in currentGrid) {
            val sqIdx = ChessPosition.algebraicToIndex(sqName)
            val prevPatch = patchMemory[sqIdx]
            val mae = if (prevPatch == null) Float.MAX_VALUE else computePatchMae(currPatch, prevPatch)
            if (mae >= squareDiffThreshold) {
                modifiedSquares.add(sqName)
            }
        }

        if (modifiedSquares.isEmpty()) {
            return TrackingSnapshot(
                fen = position.toFen(),
                whiteToMove = position.whiteToMove,
                detectedFlipped = activeFlipped,
                stableFrame = true,
                positionChanged = false,
                changedSquares = emptySet(),
                plyCount = trackedPlyCount,
                lastPlayedMoveUci = lastDetectedMoveUci
            )
        }

        // 5. Check if a brand-new game just started on screen (potentially switching user camp!)
        if (modifiedSquares.size >= 6 && maybeHandleAutomaticNewGameReset(visualPatches, autoDetectSide)) {
            currentGrid = mapVisualToAlgebraic(visualPatches, activeFlipped)
            synchronizeInitialBoard(currentGrid)
            val fen = position.toFen()
            recordFenInHistory(fen)
            return TrackingSnapshot(
                fen = fen,
                whiteToMove = position.whiteToMove,
                detectedFlipped = activeFlipped,
                stableFrame = true,
                positionChanged = true,
                changedSquares = currentGrid.keys,
                plyCount = trackedPlyCount,
                lastPlayedMoveUci = lastDetectedMoveUci,
                newGameDetected = true
            )
        }

        // 6. Reclassify ONLY modified squares, update ONLY those squares in persistent 64-square
        //    memory without losing unmodified pieces, and rebuild complete FEN + trait ('w'/'b').
        val outcome = reconcileDifferentialMove(currentGrid, modifiedSquares)
        if (outcome == ReconcileOutcome.POSITION_UPDATED || outcome == ReconcileOutcome.NO_LOGICAL_CHANGE) {
            commitModifiedPatches(currentGrid, modifiedSquares)
        }

        val moved = outcome == ReconcileOutcome.POSITION_UPDATED
        val updatedFen = position.toFen()
        if (moved) {
            recordFenInHistory(updatedFen)
        }

        return TrackingSnapshot(
            fen = updatedFen,
            whiteToMove = position.whiteToMove,
            detectedFlipped = activeFlipped,
            stableFrame = true,
            positionChanged = moved,
            changedSquares = modifiedSquares,
            plyCount = trackedPlyCount,
            lastPlayedMoveUci = lastDetectedMoveUci
        )
    }

    /**
     * Inspect bottom two rows (`row = 6, 7`) vs top two rows (`row = 0, 1`) to determine
     * automatically whether the user plays White (`flipped = false`) or Black (`flipped = true`).
     */
    fun detectFlippedFromVisualRows(visualPatches: Array<Array<SquarePatch>>): Boolean? {
        var bottomWhite = 0
        var bottomBlack = 0
        var topWhite = 0
        var topBlack = 0

        for (row in 6..7) {
            for (col in 0..7) {
                val res = classifier.classify(visualPatches[row][col])
                if (res.confidence >= minConfidence) {
                    if (res.label.colorSign > 0) bottomWhite++
                    else if (res.label.colorSign < 0) bottomBlack++
                }
            }
        }

        for (row in 0..1) {
            for (col in 0..7) {
                val res = classifier.classify(visualPatches[row][col])
                if (res.confidence >= minConfidence) {
                    if (res.label.colorSign > 0) topWhite++
                    else if (res.label.colorSign < 0) topBlack++
                }
            }
        }

        val whiteAtBottomScore = bottomWhite + topBlack
        val blackAtBottomScore = bottomBlack + topWhite
        val totalPieces = whiteAtBottomScore + blackAtBottomScore

        if (totalPieces < 4 || whiteAtBottomScore == blackAtBottomScore) {
            return null
        }

        return if (blackAtBottomScore > whiteAtBottomScore && bottomBlack >= bottomWhite) {
            true // Black pieces at bottom -> user plays Black (flipped = true)
        } else if (whiteAtBottomScore > blackAtBottomScore && bottomWhite >= bottomBlack) {
            false // White pieces at bottom -> user plays White (flipped = false)
        } else {
            null
        }
    }

    /**
     * Populate the 64-square persistent memory (`squareMemory` + `patchMemory`) on initial board lock.
     * Preserves exact starting piece identities when the board is at move 0 or 1-ply after start.
     */
    private fun synchronizeInitialBoard(currentGrid: Map<String, SquarePatch>) {
        val observed = Array(64) { PieceLabel.EMPTY }
        var confidentCount = 0

        for ((sqName, patch) in currentGrid) {
            val idx = ChessPosition.algebraicToIndex(sqName)
            patchMemory[idx] = patch
            val res = classifier.classify(patch)
            if (res.confidence >= minConfidence) {
                observed[idx] = res.label
                confidentCount++
            } else {
                observed[idx] = squareMemory[idx]
            }
        }

        if (confidentCount == 0) {
            return
        }

        // 1. Exact or color-occupancy match with current `position` (e.g. standard starting board)
        if (position.matchesExactSquares(observed) || position.matchesColorOccupancy(observed)) {
            syncSquareMemoryFromPosition(position)
            return
        }

        // 2. Check 1-ply legal move from current/starting position (e.g. user is Black and White already played 1. e4)
        val legalFromStart = position.generateLegalMoves()
        val exact1Ply = legalFromStart.firstOrNull { position.applyMove(it).matchesExactSquares(observed) }
        if (exact1Ply != null) {
            commitNewPosition(position.applyMove(exact1Ply), listOf(exact1Ply.toUci()))
            return
        }

        val occ1Ply = legalFromStart.filter { move ->
            move.promotion == null && position.applyMove(move).matchesColorOccupancy(observed)
        }
        if (occ1Ply.size == 1) {
            commitNewPosition(position.applyMove(occ1Ply[0]), listOf(occ1Ply[0].toUci()))
            return
        }

        // 3. Mid-game synchronization: ensure single king per side and pick valid turn
        val repaired = ensureSingleKingPerSide(squareMemory, observed, emptyList(), emptyList())
        val cleanedCastling = ChessPosition.cleanCastlingMask(repaired, ChessPosition.CASTLE_ALL)
        val userIsWhite = !activeFlipped
        val turnOrder = booleanArrayOf(userIsWhite, !userIsWhite)

        for (candidateTurn in turnOrder) {
            val candidatePos = ChessPosition(
                squares = repaired,
                whiteToMove = candidateTurn,
                castlingMask = cleanedCastling,
                epSquare = null,
                halfmoveClock = 0,
                fullmoveNumber = 1
            )
            if (candidatePos.isStructurallyValid()) {
                position = candidatePos
                syncSquareMemoryFromPosition(candidatePos)
                return
            }
        }
    }

    /**
     * Detect when a fresh starting board (30–32 pieces on home ranks, <= 2 pieces in center)
     * appears mid-session so orientation (`flipped`), 64-square memory, and history reset automatically.
     */
    private fun maybeHandleAutomaticNewGameReset(
        visualPatches: Array<Array<SquarePatch>>,
        autoDetectSide: Boolean
    ): Boolean {
        var bottomWhite = 0
        var bottomBlack = 0
        var topWhite = 0
        var topBlack = 0
        var centerOccupied = 0

        for (row in 0..7) {
            for (col in 0..7) {
                val res = classifier.classify(visualPatches[row][col])
                if (res.confidence < minConfidence || res.label == PieceLabel.EMPTY) continue
                when (row) {
                    0, 1 -> if (res.label.colorSign > 0) topWhite++ else topBlack++
                    6, 7 -> if (res.label.colorSign > 0) bottomWhite++ else bottomBlack++
                    else -> centerOccupied++
                }
            }
        }

        val homeRankPieces = bottomWhite + bottomBlack + topWhite + topBlack
        if (homeRankPieces < 30 || centerOccupied > 2) {
            return false
        }

        val detectedFlip = when {
            bottomBlack >= 14 && topWhite >= 14 -> true
            bottomWhite >= 14 && topBlack >= 14 -> false
            else -> return false
        }

        val orientationChanged = autoDetectSide && (detectedFlip != activeFlipped)
        if (!orientationChanged && trackedPlyCount < 2) {
            return false
        }

        position = ChessPosition.startingPosition()
        syncSquareMemoryFromPosition(position)
        patchMemory.fill(null)
        if (autoDetectSide) {
            activeFlipped = detectedFlip
        }
        trackedPlyCount = 0
        lastDetectedMoveUci = null
        playedMovesUci.clear()
        fenHistory.clear()
        return true
    }

    private enum class ReconcileOutcome {
        POSITION_UPDATED,
        NO_LOGICAL_CHANGE,
        REJECTED
    }

    /**
     * Reclassify ONLY the modified squares, update ONLY those squares in `squareMemory`
     * while preserving all unmodified squares (`a1`–`h8`), and validate White/Black transitions.
     */
    private fun reconcileDifferentialMove(
        grid: Map<String, SquarePatch>,
        modifiedSquares: Set<String>
    ): ReconcileOutcome {
        val prevPos = position

        // Start strictly from the persistent 64-square memory so untouched squares cannot be lost
        val rawCandidate = squareMemory.copyOf()
        val memoryPreservedCandidate = squareMemory.copyOf()
        val observedIndices = ArrayList<Int>(modifiedSquares.size)

        for (sqName in modifiedSquares) {
            val patch = grid[sqName] ?: continue
            val result = classifier.classify(patch)
            if (result.confidence >= minConfidence) {
                val sqIdx = ChessPosition.algebraicToIndex(sqName)
                observedIndices.add(sqIdx)
                rawCandidate[sqIdx] = result.label
                // Preserve known piece subtype on unmoved squares where color did not change
                // (e.g. previous-move square highlight faded back to normal tile background)
                if (result.label.colorSign != squareMemory[sqIdx].colorSign) {
                    memoryPreservedCandidate[sqIdx] = result.label
                }
            }
        }

        if (observedIndices.isEmpty()) {
            return ReconcileOutcome.REJECTED
        }

        var rawDiffCount = 0
        var colorDiffCount = 0
        for (i in 0 until 64) {
            if (rawCandidate[i] != squareMemory[i]) {
                rawDiffCount++
            }
            if (rawCandidate[i].colorSign != squareMemory[i].colorSign) {
                colorDiffCount++
            }
        }

        if (rawDiffCount == 0) {
            return ReconcileOutcome.NO_LOGICAL_CHANGE
        }

        // Path 1 & 2: 1-ply legal move for the expected active side (`prevPos.whiteToMove`)
        findMatching1PlyLegalMove(prevPos, rawCandidate, memoryPreservedCandidate)?.let { move ->
            commitNewPosition(prevPos.applyMove(move), listOf(move.toUci()))
            return ReconcileOutcome.POSITION_UPDATED
        }

        // Path 3: Out-of-turn 1-ply legal move by the OTHER side (`!prevPos.whiteToMove`).
        // Guarantees BOTH White and Black moves ALWAYS update the trait ('w' / 'b') and trigger
        // Stockfish re-evaluation even if turn state ever got out of sync.
        val oppositeSidePos = prevPos.withTurn(!prevPos.whiteToMove)
        val inactiveOppositeSign = if (oppositeSidePos.whiteToMove) -1 else 1
        if (!oppositeSidePos.isKingInCheck(inactiveOppositeSign)) {
            findMatching1PlyLegalMove(oppositeSidePos, rawCandidate, memoryPreservedCandidate)?.let { move ->
                commitNewPosition(oppositeSidePos.applyMove(move), listOf(move.toUci()))
                return ReconcileOutcome.POSITION_UPDATED
            }
        }

        // Path 4: If color occupancy across all 64 squares did not change at all, only a visual
        // highlight/tint shifted on an unmoved piece -> keep persistent 64-square memory intact!
        if (colorDiffCount == 0) {
            return ReconcileOutcome.NO_LOGICAL_CHANGE
        }

        // Path 5: 2-ply legal sequence (White + Black move completed between two stable frames)
        val legalMoves = prevPos.generateLegalMoves()
        for (move1 in legalMoves) {
            val mid = prevPos.applyMove(move1)
            for (move2 in mid.generateLegalMoves()) {
                val next2 = mid.applyMove(move2)
                if (next2.matchesExactSquares(rawCandidate) ||
                    next2.matchesExactSquares(memoryPreservedCandidate)
                ) {
                    commitNewPosition(next2, listOf(move1.toUci(), move2.toUci()))
                    return ReconcileOutcome.POSITION_UPDATED
                }
            }
        }

        var unique2PlyPos: ChessPosition? = null
        var unique2PlyMoves: List<String>? = null
        var match2PlyCount = 0
        outer@ for (move1 in legalMoves) {
            if (!isDefaultPromotion(move1)) continue
            val mid = prevPos.applyMove(move1)
            for (move2 in mid.generateLegalMoves()) {
                if (!isDefaultPromotion(move2)) continue
                val next2 = mid.applyMove(move2)
                if (next2.matchesColorOccupancy(rawCandidate)) {
                    unique2PlyPos = next2
                    unique2PlyMoves = listOf(move1.toUci(), move2.toUci())
                    match2PlyCount++
                    if (match2PlyCount > 1) break@outer
                }
            }
        }
        if (match2PlyCount == 1 && unique2PlyPos != null && unique2PlyMoves != null) {
            commitNewPosition(unique2PlyPos, unique2PlyMoves)
            return ReconcileOutcome.POSITION_UPDATED
        }

        // Path 6: Direct differential transfer on persistent 64-square memory (preserves moving
        // piece identity from `squareMemory[from]`, keeps all unmodified squares untouched, and
        // sets trait 'w' / 'b' based on which color actually moved).
        if (colorDiffCount >= 2) {
            return applyMemoryPreservingFallback(prevPos, rawCandidate, observedIndices)
        }

        return ReconcileOutcome.REJECTED
    }

    private fun findMatching1PlyLegalMove(
        basePos: ChessPosition,
        rawCandidate: Array<PieceLabel>,
        memoryPreservedCandidate: Array<PieceLabel>
    ): ChessMove? {
        val legalMoves = basePos.generateLegalMoves()

        // 1a. Exact 13-class match
        for (move in legalMoves) {
            val next = basePos.applyMove(move)
            if (next.matchesExactSquares(rawCandidate) ||
                next.matchesExactSquares(memoryPreservedCandidate)
            ) {
                return move
            }
        }

        // 1b. Unique color-occupancy match (transfers exact piece identity from persistent memory)
        val occupancyMatches = legalMoves.filter { move ->
            isDefaultPromotion(move) && basePos.applyMove(move).matchesColorOccupancy(rawCandidate)
        }
        if (occupancyMatches.size == 1) {
            return occupancyMatches[0]
        }

        return null
    }

    private fun applyMemoryPreservingFallback(
        prevPos: ChessPosition,
        rawCandidate: Array<PieceLabel>,
        observedIndices: List<Int>
    ): ReconcileOutcome {
        val updatedSquares = squareMemory.copyOf()
        val vacatedWhite = ArrayList<Int>(4)
        val vacatedBlack = ArrayList<Int>(4)
        val arrivedWhite = ArrayList<Int>(4)
        val arrivedBlack = ArrayList<Int>(4)

        for (idx in observedIndices) {
            val prevPiece = squareMemory[idx]
            val newPiece = rawCandidate[idx]
            val prevColor = prevPiece.colorSign
            val newColor = newPiece.colorSign

            // Unchanged color on a modified square (e.g. highlight fade) -> preserve persistent memory!
            if (prevColor == newColor) {
                continue
            }

            if (prevColor > 0 && newColor == 0) vacatedWhite.add(idx)
            if (prevColor < 0 && newColor == 0) vacatedBlack.add(idx)
            if (prevColor <= 0 && newColor > 0) arrivedWhite.add(idx)
            if (prevColor >= 0 && newColor < 0) arrivedBlack.add(idx)

            if (newColor == 0) {
                updatedSquares[idx] = PieceLabel.EMPTY
            }
        }

        var inferredUci: String? = null

        // Transfer exact White piece identity from persistent squareMemory when White relocated
        if (vacatedWhite.size == 1 && arrivedWhite.size == 1) {
            val fromIdx = vacatedWhite[0]
            val toIdx = arrivedWhite[0]
            val moving = squareMemory[fromIdx]
            val destRank = toIdx / 8
            updatedSquares[toIdx] = if (moving == PieceLabel.WP && destRank == 7) {
                val rawPromo = rawCandidate[toIdx]
                if (rawPromo.colorSign > 0 && !rawPromo.isPawn && !rawPromo.isKing) rawPromo else PieceLabel.WQ
            } else {
                moving
            }
            if (vacatedBlack.isEmpty() && arrivedBlack.isEmpty()) {
                inferredUci = "${ChessPosition.indexToAlgebraic(fromIdx)}${ChessPosition.indexToAlgebraic(toIdx)}"
            }
        } else {
            for (toIdx in arrivedWhite) {
                val raw = rawCandidate[toIdx]
                val rank = toIdx / 8
                updatedSquares[toIdx] = if (raw == PieceLabel.WP && (rank == 0 || rank == 7)) {
                    PieceLabel.WQ
                } else {
                    raw
                }
            }
        }

        // Transfer exact Black piece identity from persistent squareMemory when Black relocated
        if (vacatedBlack.size == 1 && arrivedBlack.size == 1) {
            val fromIdx = vacatedBlack[0]
            val toIdx = arrivedBlack[0]
            val moving = squareMemory[fromIdx]
            val destRank = toIdx / 8
            updatedSquares[toIdx] = if (moving == PieceLabel.BP && destRank == 0) {
                val rawPromo = rawCandidate[toIdx]
                if (rawPromo.colorSign < 0 && !rawPromo.isPawn && !rawPromo.isKing) rawPromo else PieceLabel.BQ
            } else {
                moving
            }
            if (vacatedWhite.isEmpty() && arrivedWhite.isEmpty()) {
                inferredUci = "${ChessPosition.indexToAlgebraic(fromIdx)}${ChessPosition.indexToAlgebraic(toIdx)}"
            }
        } else {
            for (toIdx in arrivedBlack) {
                val raw = rawCandidate[toIdx]
                val rank = toIdx / 8
                updatedSquares[toIdx] = if (raw == PieceLabel.BP && (rank == 0 || rank == 7)) {
                    PieceLabel.BQ
                } else {
                    raw
                }
            }
        }

        val kingSafeSquares = ensureSingleKingPerSide(
            previousSquares = squareMemory,
            candidateSquares = updatedSquares,
            arrivedWhite = arrivedWhite,
            arrivedBlack = arrivedBlack
        )

        val whiteMoved = vacatedWhite.isNotEmpty() && arrivedWhite.isNotEmpty()
        val blackMoved = vacatedBlack.isNotEmpty() && arrivedBlack.isNotEmpty()

        // Determine updated active turn ('w' or 'b') from which camp actually moved!
        val turnOrder = when {
            whiteMoved && !blackMoved -> booleanArrayOf(false, true) // White just played -> Black ('b') to move
            blackMoved && !whiteMoved -> booleanArrayOf(true, false) // Black just played -> White ('w') to move
            else -> booleanArrayOf(!prevPos.whiteToMove, prevPos.whiteToMove)
        }

        val cleanedCastling = ChessPosition.cleanCastlingMask(kingSafeSquares, prevPos.castlingMask)
        val nextFullmove = if (!prevPos.whiteToMove || (blackMoved && !whiteMoved)) {
            prevPos.fullmoveNumber + 1
        } else {
            prevPos.fullmoveNumber
        }

        for (candidateTurn in turnOrder) {
            val candidatePos = ChessPosition(
                squares = kingSafeSquares,
                whiteToMove = candidateTurn,
                castlingMask = cleanedCastling,
                epSquare = null,
                halfmoveClock = 0,
                fullmoveNumber = nextFullmove
            )
            if (candidatePos.isStructurallyValid()) {
                val moves = if (inferredUci != null) listOf(inferredUci) else emptyList()
                commitNewPosition(candidatePos, moves, plyIncrement = if (whiteMoved && blackMoved) 2 else 1)
                return ReconcileOutcome.POSITION_UPDATED
            }
        }

        return ReconcileOutcome.REJECTED
    }

    /**
     * Enforce the chess invariant of exactly 1 White King and 1 Black King so heuristic piece
     * guesses on moved squares never erase or duplicate a King in persistent 64-square memory.
     */
    private fun ensureSingleKingPerSide(
        previousSquares: Array<PieceLabel>,
        candidateSquares: Array<PieceLabel>,
        arrivedWhite: List<Int>,
        arrivedBlack: List<Int>
    ): Array<PieceLabel> {
        val fixed = candidateSquares.copyOf()

        // White King invariant
        val prevWkIdx = previousSquares.indexOfFirst { it == PieceLabel.WK }
        val wkIndices = (0 until 64).filter { fixed[it] == PieceLabel.WK }
        if (wkIndices.size > 1) {
            val keepIdx = if (prevWkIdx in wkIndices) prevWkIdx else wkIndices.first()
            for (idx in wkIndices) {
                if (idx != keepIdx) fixed[idx] = PieceLabel.WQ
            }
        } else if (wkIndices.isEmpty()) {
            val targetIdx = when {
                prevWkIdx != -1 && fixed[prevWkIdx].colorSign > 0 -> prevWkIdx
                arrivedWhite.isNotEmpty() -> arrivedWhite.first()
                else -> (0 until 64).firstOrNull { fixed[it].colorSign > 0 } ?: -1
            }
            if (targetIdx != -1) {
                fixed[targetIdx] = PieceLabel.WK
            }
        }

        // Black King invariant
        val prevBkIdx = previousSquares.indexOfFirst { it == PieceLabel.BK }
        val bkIndices = (0 until 64).filter { fixed[it] == PieceLabel.BK }
        if (bkIndices.size > 1) {
            val keepIdx = if (prevBkIdx in bkIndices) prevBkIdx else bkIndices.first()
            for (idx in bkIndices) {
                if (idx != keepIdx) fixed[idx] = PieceLabel.BQ
            }
        } else if (bkIndices.isEmpty()) {
            val targetIdx = when {
                prevBkIdx != -1 && fixed[prevBkIdx].colorSign < 0 -> prevBkIdx
                arrivedBlack.isNotEmpty() -> arrivedBlack.first()
                else -> (63 downTo 0).firstOrNull { fixed[it].colorSign < 0 } ?: -1
            }
            if (targetIdx != -1) {
                fixed[targetIdx] = PieceLabel.BK
            }
        }

        // Ensure no pawns remain on rank 1 or rank 8
        for (file in 0..7) {
            if (fixed[file] == PieceLabel.WP) fixed[file] = PieceLabel.WQ
            if (fixed[file] == PieceLabel.BP) fixed[file] = PieceLabel.BQ
            if (fixed[56 + file] == PieceLabel.WP) fixed[56 + file] = PieceLabel.WQ
            if (fixed[56 + file] == PieceLabel.BP) fixed[56 + file] = PieceLabel.BQ
        }

        return fixed
    }

    private fun isDefaultPromotion(move: ChessMove): Boolean {
        return move.promotion == null ||
            move.promotion == PieceLabel.WQ ||
            move.promotion == PieceLabel.BQ
    }

    private fun commitNewPosition(
        nextPos: ChessPosition,
        movesUci: List<String>,
        plyIncrement: Int = movesUci.size.coerceAtLeast(1)
    ) {
        position = nextPos
        syncSquareMemoryFromPosition(nextPos)
        trackedPlyCount += plyIncrement
        for (uci in movesUci) {
            if (uci.isNotBlank()) {
                lastDetectedMoveUci = uci
                while (playedMovesUci.size >= MAX_TRACKED_HISTORY) {
                    playedMovesUci.removeFirst()
                }
                playedMovesUci.addLast(uci)
            }
        }
    }

    private fun syncSquareMemoryFromPosition(pos: ChessPosition) {
        for (i in 0 until 64) {
            squareMemory[i] = pos.pieceAt(i)
        }
    }

    /**
     * Update ONLY the modified squares in `patchMemory`, keeping all unmodified squares locked.
     */
    private fun commitModifiedPatches(
        currentGrid: Map<String, SquarePatch>,
        modifiedSquares: Set<String>
    ) {
        for (sqName in modifiedSquares) {
            val patch = currentGrid[sqName] ?: continue
            val sqIdx = ChessPosition.algebraicToIndex(sqName)
            patchMemory[sqIdx] = patch
        }
    }

    private fun recordFenInHistory(fen: String) {
        if (fenHistory.lastOrNull() == fen) return
        while (fenHistory.size >= MAX_TRACKED_HISTORY) {
            fenHistory.removeFirst()
        }
        fenHistory.addLast(fen)
    }

    companion object {
        private const val MAX_TRACKED_HISTORY = 40
        private val FILES = charArrayOf('a', 'b', 'c', 'd', 'e', 'f', 'g', 'h')
        private val RANKS = charArrayOf('1', '2', '3', '4', '5', '6', '7', '8')

        /**
         * Extract an orientation-agnostic 8x8 visual grid (`row = 0..7` top-to-bottom,
         * `col = 0..7` left-to-right).
         */
        fun extractVisualGrid8x8(
            boardPixels: IntArray,
            boardWidth: Int,
            boardHeight: Int
        ): Array<Array<SquarePatch>> {
            require(boardWidth >= 8 && boardHeight >= 8) {
                "Board image must be at least 8x8 pixels"
            }
            return Array(8) { row ->
                val y0 = (row * boardHeight) / 8
                val y1 = ((row + 1) * boardHeight) / 8
                val patchH = y1 - y0

                Array(8) { col ->
                    val x0 = (col * boardWidth) / 8
                    val x1 = ((col + 1) * boardWidth) / 8
                    val patchW = x1 - x0

                    val patchPixels = IntArray(patchW * patchH)
                    for (py in 0 until patchH) {
                        System.arraycopy(
                            boardPixels,
                            (y0 + py) * boardWidth + x0,
                            patchPixels,
                            py * patchW,
                            patchW
                        )
                    }
                    SquarePatch(patchW, patchH, patchPixels)
                }
            }
        }

        fun mapVisualToAlgebraic(
            visualPatches: Array<Array<SquarePatch>>,
            flipped: Boolean
        ): Map<String, SquarePatch> {
            val map = LinkedHashMap<String, SquarePatch>(64)
            for (row in 0 until 8) {
                val rankChar = if (flipped) RANKS[row] else RANKS[7 - row]
                for (col in 0 until 8) {
                    val fileChar = if (flipped) FILES[7 - col] else FILES[col]
                    map["$fileChar$rankChar"] = visualPatches[row][col]
                }
            }
            return map
        }

        /**
         * Split a cropped square board pixel array into 64 algebraic patches (`a1`–`h8`).
         */
        fun split8x8(
            boardPixels: IntArray,
            boardWidth: Int,
            boardHeight: Int,
            flipped: Boolean
        ): Map<String, SquarePatch> {
            val visual = extractVisualGrid8x8(boardPixels, boardWidth, boardHeight)
            return mapVisualToAlgebraic(visual, flipped)
        }

        /**
         * Compute pixel Mean Absolute Error (0..255) over the square's central piece region
         * using max RGB channel deviation while ignoring our own overlay arrow chroma pixels.
         */
        fun computePatchMae(a: SquarePatch, b: SquarePatch): Float {
            if (a.width != b.width || a.height != b.height) {
                return 255f
            }
            val w = a.width
            val h = a.height
            if (w <= 0 || h <= 0) return 0f

            val x0 = if (w >= 8) w / 5 else 0
            val x1 = if (w >= 8) (w - w / 5).coerceAtLeast(x0 + 1) else w
            val y0 = if (h >= 8) h / 5 else 0
            val y1 = if (h >= 8) (h - h / 5).coerceAtLeast(y0 + 1) else h

            val pxA = a.argbPixels
            val pxB = b.argbPixels
            var diffSum = 0L
            var count = 0

            for (y in y0 until y1) {
                val rowOffset = y * w
                for (x in x0 until x1) {
                    val idx = rowOffset + x
                    val ca = pxA[idx]
                    val cb = pxB[idx]
                    val ra = (ca shr 16) and 0xFF
                    val ga = (ca shr 8) and 0xFF
                    val ba = ca and 0xFF
                    val rb = (cb shr 16) and 0xFF
                    val gb = (cb shr 8) and 0xFF
                    val bb = cb and 0xFF

                    if (OverlayChromaFilter.isOverlayArrowPixel(ra, ga, ba) ||
                        OverlayChromaFilter.isOverlayArrowPixel(rb, gb, bb)
                    ) {
                        continue
                    }

                    val dr = abs(ra - rb)
                    val dg = abs(ga - gb)
                    val db = abs(ba - bb)
                    diffSum += maxOf(dr, dg, db)
                    count++
                }
            }
            return if (count > 0) diffSum.toFloat() / count else 0f
        }

        private fun computeMaxVisualMae(
            a: Array<Array<SquarePatch>>,
            b: Array<Array<SquarePatch>>
        ): Float {
            var maxMae = 0f
            for (row in 0 until 8) {
                for (col in 0 until 8) {
                    val mae = computePatchMae(a[row][col], b[row][col])
                    if (mae > maxMae) {
                        maxMae = mae
                    }
                }
            }
            return maxMae
        }
    }
}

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
    val plyCount: Int = 0
) {
    val userPlaysWhite: Boolean
        get() = !detectedFlipped
}

/**
 * Vision & differential FEN tracker:
 * 1. Automatically detects user side (White vs Black -> `flipped`) by inspecting bottom rows
 *    (visual rows 6–7 = ranks 1–2 vs top visual rows 0–1 = ranks 7–8) as soon as a board stabilizes.
 * 2. Crops calibrated board rectangle into an 8x8 grid (`a1`–`h8`, applying `activeFlipped`).
 * 3. Filters out unstable animation frames over `stabilityPolls` consecutive reads.
 * 4. Computes per-square Mean Absolute Error (`MAE`) to reclassify only modified squares.
 * 5. Validates every half-move / move transition and maintains `FEN` + active turn (`w`/`b`).
 */
class BoardTracker(
    private val classifier: PieceClassifier = HeuristicPieceClassifier(),
    private val squareDiffThreshold: Float = 12.0f,
    private val stabilityPolls: Int = 2,
    private val minConfidence: Float = 0.65f,
    initialFen: String = ChessPosition.STARTING_FEN
) {
    private var position: ChessPosition = ChessPosition.fromFen(initialFen)
    private var prevObservedVisual: Array<Array<SquarePatch>>? = null
    private var baselineStableGrid: Map<String, SquarePatch>? = null
    private var activeFlipped: Boolean = false
    private var orientationInitialized: Boolean = false
    private var stableCount: Int = 0
    private var initialAnalysisEmitted: Boolean = false
    private var trackedPlyCount: Int = 0

    val currentFen: String
        get() = position.toFen()

    val isWhiteToMove: Boolean
        get() = position.whiteToMove

    val isFlipped: Boolean
        get() = activeFlipped

    fun resetGame(fen: String = ChessPosition.STARTING_FEN) {
        position = ChessPosition.fromFen(fen)
        prevObservedVisual = null
        baselineStableGrid = null
        orientationInitialized = false
        stableCount = 0
        initialAnalysisEmitted = false
        trackedPlyCount = 0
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
            baselineStableGrid = null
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
                plyCount = trackedPlyCount
            )
        }

        // 2. Automatic camp detection (bottom visual rows 6–7 vs top visual rows 0–1)
        if (autoDetectSide && (!orientationInitialized || baselineStableGrid == null)) {
            val detected = detectFlippedFromVisualRows(visualPatches)
            if (detected != null) {
                activeFlipped = detected
            }
            orientationInitialized = true
        }

        var currentGrid = mapVisualToAlgebraic(visualPatches, activeFlipped)

        // 3. Initial settled board synchronization
        val referenceGrid = baselineStableGrid
        if (referenceGrid == null) {
            baselineStableGrid = currentGrid
            val synced = tryReconcileModifiedSquares(currentGrid, currentGrid.keys, isInitialSync = true)
            val emitFirst = !initialAnalysisEmitted
            initialAnalysisEmitted = true
            return TrackingSnapshot(
                fen = position.toFen(),
                whiteToMove = position.whiteToMove,
                detectedFlipped = activeFlipped,
                stableFrame = true,
                positionChanged = synced || emitFirst,
                changedSquares = currentGrid.keys,
                plyCount = trackedPlyCount
            )
        }

        // 4. Per-square MAE diffing against last settled board state
        val modifiedSquares = LinkedHashSet<String>()
        for ((sqName, currPatch) in currentGrid) {
            val prevPatch = referenceGrid[sqName]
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
                plyCount = trackedPlyCount
            )
        }

        // 5. Check if a brand-new game just started on screen (potentially switching user camp!)
        if (modifiedSquares.size >= 6 && maybeHandleAutomaticNewGameReset(visualPatches, autoDetectSide)) {
            currentGrid = mapVisualToAlgebraic(visualPatches, activeFlipped)
            baselineStableGrid = currentGrid
            tryReconcileModifiedSquares(currentGrid, currentGrid.keys, isInitialSync = true)
            return TrackingSnapshot(
                fen = position.toFen(),
                whiteToMove = position.whiteToMove,
                detectedFlipped = activeFlipped,
                stableFrame = true,
                positionChanged = true,
                changedSquares = currentGrid.keys,
                plyCount = trackedPlyCount
            )
        }

        // 6. Reclassify ONLY modified squares and validate the half-move / move transition
        val outcome = reconcileDifferentialMove(currentGrid, modifiedSquares)
        if (outcome == ReconcileOutcome.POSITION_UPDATED || outcome == ReconcileOutcome.NO_LOGICAL_CHANGE) {
            baselineStableGrid = currentGrid
        }

        val moved = outcome == ReconcileOutcome.POSITION_UPDATED
        return TrackingSnapshot(
            fen = position.toFen(),
            whiteToMove = position.whiteToMove,
            detectedFlipped = activeFlipped,
            stableFrame = true,
            positionChanged = moved,
            changedSquares = modifiedSquares,
            plyCount = trackedPlyCount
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
     * Detect when a fresh starting board (30–32 pieces on home ranks, <= 2 pieces in center)
     * appears mid-session so orientation (`flipped`) and FEN/turn reset automatically.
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
        if (autoDetectSide) {
            activeFlipped = detectedFlip
        }
        trackedPlyCount = 0
        return true
    }

    private enum class ReconcileOutcome {
        POSITION_UPDATED,
        NO_LOGICAL_CHANGE,
        REJECTED
    }

    private fun tryReconcileModifiedSquares(
        grid: Map<String, SquarePatch>,
        modifiedSquares: Set<String>,
        isInitialSync: Boolean
    ): Boolean {
        return reconcileDifferentialMove(grid, modifiedSquares, isInitialSync) ==
            ReconcileOutcome.POSITION_UPDATED
    }

    /**
     * Reclassify ONLY the modified squares and validate the resulting position transition.
     */
    private fun reconcileDifferentialMove(
        grid: Map<String, SquarePatch>,
        modifiedSquares: Set<String>,
        isInitialSync: Boolean = false
    ): ReconcileOutcome {
        val prevPos = position
        val candidateSquares = prevPos.copySquares()
        var confidentUpdates = 0

        for (sqName in modifiedSquares) {
            val patch = grid[sqName] ?: continue
            val result = classifier.classify(patch)
            if (result.confidence >= minConfidence) {
                val sqIdx = ChessPosition.algebraicToIndex(sqName)
                candidateSquares[sqIdx] = result.label
                confidentUpdates++
            }
        }

        if (confidentUpdates == 0) {
            return ReconcileOutcome.REJECTED
        }

        var diffCount = 0
        var colorDiffCount = 0
        for (i in 0 until 64) {
            if (candidateSquares[i] != prevPos.pieceAt(i)) {
                diffCount++
            }
            if (candidateSquares[i].colorSign != prevPos.pieceAt(i).colorSign) {
                colorDiffCount++
            }
        }

        if (diffCount == 0) {
            return ReconcileOutcome.NO_LOGICAL_CHANGE
        }

        val legalMoves = prevPos.generateLegalMoves()

        // Path 1: Exact 1-ply legal move match on all 64 piece classes
        for (move in legalMoves) {
            val next = prevPos.applyMove(move)
            if (next.matchesExactSquares(candidateSquares)) {
                position = next
                trackedPlyCount++
                return ReconcileOutcome.POSITION_UPDATED
            }
        }

        // Path 2: Unique 1-ply legal move match by color occupancy (supports HeuristicPieceClassifier)
        val occupancyMatches1Ply = legalMoves.filter { move ->
            val isDefaultPromo = move.promotion == null ||
                move.promotion == PieceLabel.WQ ||
                move.promotion == PieceLabel.BQ
            isDefaultPromo && prevPos.applyMove(move).matchesColorOccupancy(candidateSquares)
        }
        if (occupancyMatches1Ply.size == 1) {
            position = prevPos.applyMove(occupancyMatches1Ply[0])
            trackedPlyCount++
            return ReconcileOutcome.POSITION_UPDATED
        }

        // If color occupancy on all 64 squares didn't change at all (e.g. highlight tint shifted
        // a heuristic piece guess between wN and wB on an unmoved square), absorb as no logical change.
        if (!isInitialSync && colorDiffCount == 0) {
            return ReconcileOutcome.NO_LOGICAL_CHANGE
        }

        // Path 3a: Exact 2-ply legal sequence (handles fast premoves / instant recaptures)
        for (move1 in legalMoves) {
            val mid = prevPos.applyMove(move1)
            for (move2 in mid.generateLegalMoves()) {
                val next2 = mid.applyMove(move2)
                if (next2.matchesExactSquares(candidateSquares)) {
                    position = next2
                    trackedPlyCount += 2
                    return ReconcileOutcome.POSITION_UPDATED
                }
            }
        }

        // Path 3b: Unique 2-ply legal sequence by color occupancy
        var unique2PlyPos: ChessPosition? = null
        var match2PlyCount = 0
        outer@ for (move1 in legalMoves) {
            if (move1.promotion != null && move1.promotion != PieceLabel.WQ && move1.promotion != PieceLabel.BQ) {
                continue
            }
            val mid = prevPos.applyMove(move1)
            for (move2 in mid.generateLegalMoves()) {
                if (move2.promotion != null && move2.promotion != PieceLabel.WQ && move2.promotion != PieceLabel.BQ) {
                    continue
                }
                val next2 = mid.applyMove(move2)
                if (next2.matchesColorOccupancy(candidateSquares)) {
                    unique2PlyPos = next2
                    match2PlyCount++
                    if (match2PlyCount > 1) break@outer
                }
            }
        }
        if (match2PlyCount == 1 && unique2PlyPos != null) {
            position = unique2PlyPos
            trackedPlyCount += 2
            return ReconcileOutcome.POSITION_UPDATED
        }

        // Path 4: Out-of-sequence valid position fallback (requires >= 2 squares modified)
        if (diffCount >= 2) {
            val isFullRefresh = modifiedSquares.size == 64
            val baseCastling = if (isFullRefresh) ChessPosition.CASTLE_ALL else prevPos.castlingMask
            val cleanedCastling = ChessPosition.cleanCastlingMask(candidateSquares, baseCastling)

            val turnOrder = if (isInitialSync) {
                // Mid-game board discovered: assume it is the user's turn (camp detected at the bottom)
                val userIsWhite = !activeFlipped
                booleanArrayOf(userIsWhite, !userIsWhite)
            } else {
                booleanArrayOf(!prevPos.whiteToMove, prevPos.whiteToMove)
            }

            for (candidateTurn in turnOrder) {
                val candidatePos = ChessPosition(
                    squares = candidateSquares,
                    whiteToMove = candidateTurn,
                    castlingMask = cleanedCastling,
                    epSquare = null,
                    halfmoveClock = 0,
                    fullmoveNumber = prevPos.fullmoveNumber
                )
                if (candidatePos.isStructurallyValid()) {
                    position = candidatePos
                    trackedPlyCount++
                    return ReconcileOutcome.POSITION_UPDATED
                }
            }
        }

        return ReconcileOutcome.REJECTED
    }

    companion object {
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
         * using max RGB channel deviation so white-on-light and black-on-dark moves are detected reliably.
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
                    val dr = abs(((ca shr 16) and 0xFF) - ((cb shr 16) and 0xFF))
                    val dg = abs(((ca shr 8) and 0xFF) - ((cb shr 8) and 0xFF))
                    val db = abs((ca and 0xFF) - (cb and 0xFF))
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

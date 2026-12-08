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
    val flipped: Boolean = false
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
            flipped: Boolean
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
                flipped = flipped
            )
        }
    }
}

data class TrackingSnapshot(
    val fen: String,
    val whiteToMove: Boolean,
    val stableFrame: Boolean,
    val positionChanged: Boolean,
    val changedSquares: Set<String>
)

/**
 * Vision & differential FEN tracker:
 * 1. Crops calibrated board rectangle into an 8x8 grid (`a1`–`h8`, handling `flipped`).
 * 2. Filters out unstable animation frames over `stabilityPolls` reads.
 * 3. Computes per-square Mean Absolute Error (`MAE`) to reclassify only modified squares.
 * 4. Validates legal move transitions and maintains coherent `FEN` + active turn (`w`/`b`).
 */
class BoardTracker(
    private val classifier: PieceClassifier = HeuristicPieceClassifier(),
    private val squareDiffThreshold: Float = 12.0f,
    private val stabilityPolls: Int = 2,
    private val minConfidence: Float = 0.65f,
    initialFen: String = ChessPosition.STARTING_FEN
) {
    private var position: ChessPosition = ChessPosition.fromFen(initialFen)
    private var prevObservedGrid: Map<String, SquarePatch>? = null
    private var baselineStableGrid: Map<String, SquarePatch>? = null
    private var lastFlipped: Boolean? = null
    private var stableCount: Int = 0
    private var initialAnalysisEmitted: Boolean = false

    val currentFen: String
        get() = position.toFen()

    val isWhiteToMove: Boolean
        get() = position.whiteToMove

    fun resetGame(fen: String = ChessPosition.STARTING_FEN) {
        position = ChessPosition.fromFen(fen)
        prevObservedGrid = null
        baselineStableGrid = null
        stableCount = 0
        initialAnalysisEmitted = false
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
            flipped = calibration.flipped
        )
    }

    /**
     * Core pipeline operating on a cropped board ARGB pixel buffer (directly testable on JVM).
     */
    fun processBoardPixels(
        boardPixels: IntArray,
        boardWidth: Int,
        boardHeight: Int,
        flipped: Boolean = false
    ): TrackingSnapshot {
        if (lastFlipped != null && lastFlipped != flipped) {
            prevObservedGrid = null
            baselineStableGrid = null
            stableCount = 0
        }
        lastFlipped = flipped

        val currentGrid = split8x8(boardPixels, boardWidth, boardHeight, flipped)

        // 1. Anti-animation stability filter across consecutive captures
        val lastGrid = prevObservedGrid
        if (lastGrid == null) {
            prevObservedGrid = currentGrid
            stableCount = 1
        } else {
            val maxSquareMae = computeMaxSquareMae(currentGrid, lastGrid)
            prevObservedGrid = currentGrid
            if (maxSquareMae < squareDiffThreshold) {
                stableCount++
            } else {
                stableCount = 1
            }
        }

        if (stableCount < stabilityPolls) {
            return TrackingSnapshot(
                fen = position.toFen(),
                whiteToMove = position.whiteToMove,
                stableFrame = false,
                positionChanged = false,
                changedSquares = emptySet()
            )
        }

        // 2. Per-square MAE diffing against the last settled board state
        val referenceGrid = baselineStableGrid
        if (referenceGrid == null) {
            baselineStableGrid = currentGrid
            // Attempt full-board sync if classifier gives a coherent position, otherwise keep starting FEN
            val synced = tryReconcileModifiedSquares(currentGrid, currentGrid.keys)
            val emitFirst = !initialAnalysisEmitted
            initialAnalysisEmitted = true
            return TrackingSnapshot(
                fen = position.toFen(),
                whiteToMove = position.whiteToMove,
                stableFrame = true,
                positionChanged = synced || emitFirst,
                changedSquares = currentGrid.keys
            )
        }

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
                stableFrame = true,
                positionChanged = false,
                changedSquares = emptySet()
            )
        }

        val accepted = tryReconcileModifiedSquares(currentGrid, modifiedSquares)
        if (accepted) {
            baselineStableGrid = currentGrid
        }

        return TrackingSnapshot(
            fen = position.toFen(),
            whiteToMove = position.whiteToMove,
            stableFrame = true,
            positionChanged = accepted,
            changedSquares = modifiedSquares
        )
    }

    /**
     * Reclassify ONLY the modified squares and validate the resulting position transition.
     */
    private fun tryReconcileModifiedSquares(
        grid: Map<String, SquarePatch>,
        modifiedSquares: Set<String>
    ): Boolean {
        val prevPos = position
        val candidateSquares = prevPos.copySquares()

        for (sqName in modifiedSquares) {
            val patch = grid[sqName] ?: return false
            val result = classifier.classify(patch)
            if (result.confidence < minConfidence) {
                return false
            }
            val sqIdx = ChessPosition.algebraicToIndex(sqName)
            candidateSquares[sqIdx] = result.label
        }

        // Count actual logical changes relative to current tracked board
        var diffCount = 0
        for (i in 0 until 64) {
            if (candidateSquares[i] != prevPos.pieceAt(i)) {
                diffCount++
            }
        }
        if (diffCount == 0) {
            return false
        }

        val legalMoves = prevPos.generateLegalMoves()

        // Path 1: Exact 1-ply legal move match on all 64 piece classes
        for (move in legalMoves) {
            val next = prevPos.applyMove(move)
            if (next.matchesExactSquares(candidateSquares)) {
                position = next
                return true
            }
        }

        // Path 2: Unique 1-ply legal move match by color occupancy (supports HeuristicPieceClassifier)
        val occupancyMatches = legalMoves.filter { move ->
            // Prefer Queen on pawn promotion when matching purely by color occupancy
            val isDefaultPromo = move.promotion == null ||
                move.promotion == PieceLabel.WQ ||
                move.promotion == PieceLabel.BQ
            isDefaultPromo && prevPos.applyMove(move).matchesColorOccupancy(candidateSquares)
        }
        if (occupancyMatches.size == 1) {
            position = prevPos.applyMove(occupancyMatches[0])
            return true
        }

        // Path 3: Exact 2-ply legal sequence (handles fast premoves / instant recaptures)
        for (move1 in legalMoves) {
            val mid = prevPos.applyMove(move1)
            for (move2 in mid.generateLegalMoves()) {
                val next2 = mid.applyMove(move2)
                if (next2.matchesExactSquares(candidateSquares)) {
                    position = next2
                    return true
                }
            }
        }

        // Path 4: Out-of-sequence valid position fallback (requires >= 2 squares modified and exact piece counts)
        if (diffCount >= 2) {
            val isFullRefresh = modifiedSquares.size == 64
            val baseCastling = if (isFullRefresh) ChessPosition.CASTLE_ALL else prevPos.castlingMask
            val cleanedCastling = ChessPosition.cleanCastlingMask(candidateSquares, baseCastling)

            for (candidateTurn in booleanArrayOf(!prevPos.whiteToMove, prevPos.whiteToMove)) {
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
                    return true
                }
            }
        }

        return false
    }

    companion object {
        private val FILES = charArrayOf('a', 'b', 'c', 'd', 'e', 'f', 'g', 'h')
        private val RANKS = charArrayOf('1', '2', '3', '4', '5', '6', '7', '8')

        /**
         * Split a cropped square board pixel array into 64 algebraic patches (`a1`–`h8`).
         */
        fun split8x8(
            boardPixels: IntArray,
            boardWidth: Int,
            boardHeight: Int,
            flipped: Boolean
        ): Map<String, SquarePatch> {
            require(boardWidth >= 8 && boardHeight >= 8) {
                "Board image must be at least 8x8 pixels"
            }
            val map = LinkedHashMap<String, SquarePatch>(64)

            for (row in 0 until 8) {
                val y0 = (row * boardHeight) / 8
                val y1 = ((row + 1) * boardHeight) / 8
                val patchH = y1 - y0
                val rankChar = if (flipped) RANKS[row] else RANKS[7 - row]

                for (col in 0 until 8) {
                    val x0 = (col * boardWidth) / 8
                    val x1 = ((col + 1) * boardWidth) / 8
                    val patchW = x1 - x0
                    val fileChar = if (flipped) FILES[7 - col] else FILES[col]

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
                    map["$fileChar$rankChar"] = SquarePatch(patchW, patchH, patchPixels)
                }
            }
            return map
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

        private fun computeMaxSquareMae(
            a: Map<String, SquarePatch>,
            b: Map<String, SquarePatch>
        ): Float {
            var maxMae = 0f
            for ((sq, patchA) in a) {
                val patchB = b[sq] ?: return 255f
                val mae = computePatchMae(patchA, patchB)
                if (mae > maxMae) {
                    maxMae = mae
                }
            }
            return maxMae
        }
    }
}

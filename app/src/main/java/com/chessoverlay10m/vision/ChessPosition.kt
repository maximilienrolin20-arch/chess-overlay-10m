package com.chessoverlay10m.vision

import kotlin.math.abs

/**
 * 13 chess square classes used across vision classifiers and FEN reconstruction.
 */
enum class PieceLabel(
    val id: String,
    val fenChar: Char?,
    val colorSign: Int
) {
    EMPTY("empty", null, 0),
    WP("wP", 'P', 1),
    WN("wN", 'N', 1),
    WB("wB", 'B', 1),
    WR("wR", 'R', 1),
    WQ("wQ", 'Q', 1),
    WK("wK", 'K', 1),
    BP("bP", 'p', -1),
    BN("bN", 'n', -1),
    BB("bB", 'b', -1),
    BR("bR", 'r', -1),
    BQ("bQ", 'q', -1),
    BK("bK", 'k', -1);

    val isPawn: Boolean get() = this == WP || this == BP
    val isKing: Boolean get() = this == WK || this == BK

    companion object {
        fun fromFenChar(ch: Char): PieceLabel {
            return entries.firstOrNull { it.fenChar == ch }
                ?: throw IllegalArgumentException("Invalid FEN piece symbol: '$ch'")
        }
    }
}

data class ChessMove(
    val from: Int,
    val to: Int,
    val promotion: PieceLabel? = null,
    val isEnPassant: Boolean = false,
    val isCastleKingside: Boolean = false,
    val isCastleQueenside: Boolean = false
) {
    fun toUci(): String {
        val base = "${ChessPosition.indexToAlgebraic(from)}${ChessPosition.indexToAlgebraic(to)}"
        val promoSuffix = promotion?.fenChar?.lowercaseChar()?.toString() ?: ""
        return base + promoSuffix
    }
}

/**
 * Immutable chess board representation supporting FEN serialization and legal move validation.
 * Square index layout: 0 = a1, 7 = h1, 56 = a8, 63 = h8 (index = rank * 8 + file).
 */
class ChessPosition(
    private val squares: Array<PieceLabel>,
    val whiteToMove: Boolean,
    val castlingMask: Int,
    val epSquare: Int?,
    val halfmoveClock: Int,
    val fullmoveNumber: Int
) {
    init {
        require(squares.size == 64) { "ChessPosition requires 64 squares" }
    }

    fun pieceAt(index: Int): PieceLabel = squares[index]

    fun pieceAt(algebraic: String): PieceLabel = squares[algebraicToIndex(algebraic)]

    fun copySquares(): Array<PieceLabel> = squares.copyOf()

    fun boardFen(): String {
        val sb = StringBuilder(72)
        for (rank in 7 downTo 0) {
            var emptyRun = 0
            for (file in 0..7) {
                val piece = squares[rank * 8 + file]
                if (piece == PieceLabel.EMPTY) {
                    emptyRun++
                } else {
                    if (emptyRun > 0) {
                        sb.append(emptyRun)
                        emptyRun = 0
                    }
                    sb.append(piece.fenChar!!)
                }
            }
            if (emptyRun > 0) {
                sb.append(emptyRun)
            }
            if (rank > 0) {
                sb.append('/')
            }
        }
        return sb.toString()
    }

    fun toFen(): String {
        val side = if (whiteToMove) "w" else "b"
        val castling = buildString {
            if ((castlingMask and CASTLE_WK) != 0) append('K')
            if ((castlingMask and CASTLE_WQ) != 0) append('Q')
            if ((castlingMask and CASTLE_BK) != 0) append('k')
            if ((castlingMask and CASTLE_BQ) != 0) append('q')
        }.ifEmpty { "-" }
        val ep = epSquare?.let { indexToAlgebraic(it) } ?: "-"
        return "${boardFen()} $side $castling $ep $halfmoveClock $fullmoveNumber"
    }

    fun generateLegalMoves(): List<ChessMove> {
        val sideSign = if (whiteToMove) 1 else -1
        val pseudo = generatePseudoLegalMoves(sideSign)
        val legal = ArrayList<ChessMove>(pseudo.size)
        for (move in pseudo) {
            val next = applyMove(move)
            if (!next.isKingInCheck(sideSign)) {
                legal.add(move)
            }
        }
        return legal
    }

    fun applyMove(move: ChessMove): ChessPosition {
        val nextSquares = squares.copyOf()
        val movingPiece = nextSquares[move.from]
        val capturedOnTarget = nextSquares[move.to]

        nextSquares[move.from] = PieceLabel.EMPTY
        nextSquares[move.to] = move.promotion ?: movingPiece

        var wasCapture = capturedOnTarget != PieceLabel.EMPTY
        if (move.isEnPassant) {
            val capturedPawnRank = move.from / 8
            val capturedPawnFile = move.to % 8
            nextSquares[capturedPawnRank * 8 + capturedPawnFile] = PieceLabel.EMPTY
            wasCapture = true
        }

        if (move.isCastleKingside) {
            if (movingPiece == PieceLabel.WK) {
                nextSquares[7] = PieceLabel.EMPTY
                nextSquares[5] = PieceLabel.WR
            } else {
                nextSquares[63] = PieceLabel.EMPTY
                nextSquares[61] = PieceLabel.BR
            }
        } else if (move.isCastleQueenside) {
            if (movingPiece == PieceLabel.WK) {
                nextSquares[0] = PieceLabel.EMPTY
                nextSquares[3] = PieceLabel.WR
            } else {
                nextSquares[56] = PieceLabel.EMPTY
                nextSquares[59] = PieceLabel.BR
            }
        }

        var nextCastling = castlingMask
        when (move.from) {
            4 -> nextCastling = nextCastling and (CASTLE_WK or CASTLE_WQ).inv()
            60 -> nextCastling = nextCastling and (CASTLE_BK or CASTLE_BQ).inv()
            0 -> nextCastling = nextCastling and CASTLE_WQ.inv()
            7 -> nextCastling = nextCastling and CASTLE_WK.inv()
            56 -> nextCastling = nextCastling and CASTLE_BQ.inv()
            63 -> nextCastling = nextCastling and CASTLE_BK.inv()
        }
        when (move.to) {
            0 -> nextCastling = nextCastling and CASTLE_WQ.inv()
            7 -> nextCastling = nextCastling and CASTLE_WK.inv()
            56 -> nextCastling = nextCastling and CASTLE_BQ.inv()
            63 -> nextCastling = nextCastling and CASTLE_BK.inv()
        }

        val nextEp: Int? = if (movingPiece.isPawn && abs((move.to / 8) - (move.from / 8)) == 2) {
            val midRank = ((move.from / 8) + (move.to / 8)) / 2
            midRank * 8 + (move.from % 8)
        } else {
            null
        }

        val nextHalfmove = if (movingPiece.isPawn || wasCapture) 0 else halfmoveClock + 1
        val nextFullmove = if (whiteToMove) fullmoveNumber else fullmoveNumber + 1

        return ChessPosition(
            squares = nextSquares,
            whiteToMove = !whiteToMove,
            castlingMask = nextCastling,
            epSquare = nextEp,
            halfmoveClock = nextHalfmove,
            fullmoveNumber = nextFullmove
        )
    }

    fun matchesExactSquares(candidate: Array<PieceLabel>): Boolean {
        for (i in 0 until 64) {
            if (squares[i] != candidate[i]) return false
        }
        return true
    }

    fun matchesColorOccupancy(candidate: Array<PieceLabel>): Boolean {
        for (i in 0 until 64) {
            if (squares[i].colorSign != candidate[i].colorSign) return false
        }
        return true
    }

    fun isKingInCheck(kingColorSign: Int): Boolean {
        val targetKing = if (kingColorSign > 0) PieceLabel.WK else PieceLabel.BK
        val kingSq = squares.indexOfFirst { it == targetKing }
        if (kingSq == -1) return true
        return isSquareAttackedBy(kingSq, -kingColorSign)
    }

    fun isStructurallyValid(): Boolean {
        var wkCount = 0
        var bkCount = 0
        var wCount = 0
        var bCount = 0
        var wpCount = 0
        var bpCount = 0

        for (sq in 0 until 64) {
            val rank = sq / 8
            when (val p = squares[sq]) {
                PieceLabel.EMPTY -> Unit
                PieceLabel.WK -> {
                    wkCount++
                    wCount++
                }
                PieceLabel.BK -> {
                    bkCount++
                    bCount++
                }
                PieceLabel.WP -> {
                    if (rank == 0 || rank == 7) return false
                    wpCount++
                    wCount++
                }
                PieceLabel.BP -> {
                    if (rank == 0 || rank == 7) return false
                    bpCount++
                    bCount++
                }
                else -> if (p.colorSign > 0) wCount++ else bCount++
            }
        }

        if (wkCount != 1 || bkCount != 1) return false
        if (wCount > 16 || bCount > 16 || wpCount > 8 || bpCount > 8) return false

        // Side NOT to move must not currently be in check
        val inactiveSign = if (whiteToMove) -1 else 1
        return !isKingInCheck(inactiveSign)
    }

    private fun isSquareAttackedBy(targetSq: Int, attackerSign: Int): Boolean {
        val tRank = targetSq / 8
        val tFile = targetSq % 8

        // Pawn attacks
        val pawnSourceRank = if (attackerSign > 0) tRank - 1 else tRank + 1
        val attackerPawn = if (attackerSign > 0) PieceLabel.WP else PieceLabel.BP
        if (pawnSourceRank in 0..7) {
            if (tFile - 1 >= 0 && squares[pawnSourceRank * 8 + (tFile - 1)] == attackerPawn) return true
            if (tFile + 1 <= 7 && squares[pawnSourceRank * 8 + (tFile + 1)] == attackerPawn) return true
        }

        // Knight attacks
        val attackerKnight = if (attackerSign > 0) PieceLabel.WN else PieceLabel.BN
        for ((dr, df) in KNIGHT_DELTAS) {
            val r = tRank + dr
            val f = tFile + df
            if (r in 0..7 && f in 0..7 && squares[r * 8 + f] == attackerKnight) return true
        }

        // King attacks
        val attackerKing = if (attackerSign > 0) PieceLabel.WK else PieceLabel.BK
        for ((dr, df) in KING_DELTAS) {
            val r = tRank + dr
            val f = tFile + df
            if (r in 0..7 && f in 0..7 && squares[r * 8 + f] == attackerKing) return true
        }

        // Orthogonal rays (Rook / Queen)
        val attackerRook = if (attackerSign > 0) PieceLabel.WR else PieceLabel.BR
        val attackerQueen = if (attackerSign > 0) PieceLabel.WQ else PieceLabel.BQ
        for ((dr, df) in ORTHOGONAL_DIRS) {
            var r = tRank + dr
            var f = tFile + df
            while (r in 0..7 && f in 0..7) {
                val p = squares[r * 8 + f]
                if (p != PieceLabel.EMPTY) {
                    if (p == attackerRook || p == attackerQueen) return true
                    break
                }
                r += dr
                f += df
            }
        }

        // Diagonal rays (Bishop / Queen)
        val attackerBishop = if (attackerSign > 0) PieceLabel.WB else PieceLabel.BB
        for ((dr, df) in DIAGONAL_DIRS) {
            var r = tRank + dr
            var f = tFile + df
            while (r in 0..7 && f in 0..7) {
                val p = squares[r * 8 + f]
                if (p != PieceLabel.EMPTY) {
                    if (p == attackerBishop || p == attackerQueen) return true
                    break
                }
                r += dr
                f += df
            }
        }

        return false
    }

    private fun generatePseudoLegalMoves(sideSign: Int): List<ChessMove> {
        val moves = ArrayList<ChessMove>(48)
        for (sq in 0 until 64) {
            val piece = squares[sq]
            if (piece.colorSign != sideSign) continue
            val rank = sq / 8
            val file = sq % 8

            when (piece) {
                PieceLabel.WP, PieceLabel.BP -> generatePawnMoves(sq, rank, file, sideSign, moves)
                PieceLabel.WN, PieceLabel.BN -> {
                    for ((dr, df) in KNIGHT_DELTAS) {
                        val nr = rank + dr
                        val nf = file + df
                        if (nr in 0..7 && nf in 0..7) {
                            val dst = nr * 8 + nf
                            if (squares[dst].colorSign != sideSign) {
                                moves.add(ChessMove(sq, dst))
                            }
                        }
                    }
                }
                PieceLabel.WB, PieceLabel.BB -> generateSlidingMoves(sq, rank, file, sideSign, DIAGONAL_DIRS, moves)
                PieceLabel.WR, PieceLabel.BR -> generateSlidingMoves(sq, rank, file, sideSign, ORTHOGONAL_DIRS, moves)
                PieceLabel.WQ, PieceLabel.BQ -> {
                    generateSlidingMoves(sq, rank, file, sideSign, ORTHOGONAL_DIRS, moves)
                    generateSlidingMoves(sq, rank, file, sideSign, DIAGONAL_DIRS, moves)
                }
                PieceLabel.WK, PieceLabel.BK -> generateKingMoves(sq, rank, file, sideSign, moves)
                PieceLabel.EMPTY -> Unit
            }
        }
        return moves
    }

    private fun generatePawnMoves(
        sq: Int,
        rank: Int,
        file: Int,
        sideSign: Int,
        out: MutableList<ChessMove>
    ) {
        val dir = if (sideSign > 0) 1 else -1
        val startRank = if (sideSign > 0) 1 else 6
        val promoRank = if (sideSign > 0) 7 else 0
        val promoOptions = if (sideSign > 0) {
            arrayOf(PieceLabel.WQ, PieceLabel.WR, PieceLabel.WB, PieceLabel.WN)
        } else {
            arrayOf(PieceLabel.BQ, PieceLabel.BR, PieceLabel.BB, PieceLabel.BN)
        }

        val nextRank = rank + dir
        if (nextRank in 0..7) {
            val oneAhead = nextRank * 8 + file
            if (squares[oneAhead] == PieceLabel.EMPTY) {
                if (nextRank == promoRank) {
                    promoOptions.forEach { out.add(ChessMove(sq, oneAhead, promotion = it)) }
                } else {
                    out.add(ChessMove(sq, oneAhead))
                    if (rank == startRank) {
                        val twoAhead = (rank + 2 * dir) * 8 + file
                        if (squares[twoAhead] == PieceLabel.EMPTY) {
                            out.add(ChessMove(sq, twoAhead))
                        }
                    }
                }
            }

            for (df in intArrayOf(-1, 1)) {
                val nf = file + df
                if (nf !in 0..7) continue
                val capSq = nextRank * 8 + nf
                if (squares[capSq].colorSign == -sideSign) {
                    if (nextRank == promoRank) {
                        promoOptions.forEach { out.add(ChessMove(sq, capSq, promotion = it)) }
                    } else {
                        out.add(ChessMove(sq, capSq))
                    }
                } else if (epSquare != null && capSq == epSquare) {
                    out.add(ChessMove(sq, capSq, isEnPassant = true))
                }
            }
        }
    }

    private fun generateSlidingMoves(
        sq: Int,
        rank: Int,
        file: Int,
        sideSign: Int,
        dirs: Array<Pair<Int, Int>>,
        out: MutableList<ChessMove>
    ) {
        for ((dr, df) in dirs) {
            var r = rank + dr
            var f = file + df
            while (r in 0..7 && f in 0..7) {
                val dst = r * 8 + f
                val target = squares[dst]
                if (target == PieceLabel.EMPTY) {
                    out.add(ChessMove(sq, dst))
                } else {
                    if (target.colorSign == -sideSign) {
                        out.add(ChessMove(sq, dst))
                    }
                    break
                }
                r += dr
                f += df
            }
        }
    }

    private fun generateKingMoves(
        sq: Int,
        rank: Int,
        file: Int,
        sideSign: Int,
        out: MutableList<ChessMove>
    ) {
        for ((dr, df) in KING_DELTAS) {
            val nr = rank + dr
            val nf = file + df
            if (nr in 0..7 && nf in 0..7) {
                val dst = nr * 8 + nf
                if (squares[dst].colorSign != sideSign) {
                    out.add(ChessMove(sq, dst))
                }
            }
        }

        val oppSign = -sideSign
        if (sideSign > 0 && sq == 4 && !isSquareAttackedBy(4, oppSign)) {
            if ((castlingMask and CASTLE_WK) != 0 &&
                squares[5] == PieceLabel.EMPTY &&
                squares[6] == PieceLabel.EMPTY &&
                squares[7] == PieceLabel.WR &&
                !isSquareAttackedBy(5, oppSign) &&
                !isSquareAttackedBy(6, oppSign)
            ) {
                out.add(ChessMove(4, 6, isCastleKingside = true))
            }
            if ((castlingMask and CASTLE_WQ) != 0 &&
                squares[3] == PieceLabel.EMPTY &&
                squares[2] == PieceLabel.EMPTY &&
                squares[1] == PieceLabel.EMPTY &&
                squares[0] == PieceLabel.WR &&
                !isSquareAttackedBy(3, oppSign) &&
                !isSquareAttackedBy(2, oppSign)
            ) {
                out.add(ChessMove(4, 2, isCastleQueenside = true))
            }
        } else if (sideSign < 0 && sq == 60 && !isSquareAttackedBy(60, oppSign)) {
            if ((castlingMask and CASTLE_BK) != 0 &&
                squares[61] == PieceLabel.EMPTY &&
                squares[62] == PieceLabel.EMPTY &&
                squares[63] == PieceLabel.BR &&
                !isSquareAttackedBy(61, oppSign) &&
                !isSquareAttackedBy(62, oppSign)
            ) {
                out.add(ChessMove(60, 62, isCastleKingside = true))
            }
            if ((castlingMask and CASTLE_BQ) != 0 &&
                squares[59] == PieceLabel.EMPTY &&
                squares[58] == PieceLabel.EMPTY &&
                squares[57] == PieceLabel.EMPTY &&
                squares[56] == PieceLabel.BR &&
                !isSquareAttackedBy(59, oppSign) &&
                !isSquareAttackedBy(58, oppSign)
            ) {
                out.add(ChessMove(60, 58, isCastleQueenside = true))
            }
        }
    }

    companion object {
        const val STARTING_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

        const val CASTLE_WK = 1
        const val CASTLE_WQ = 2
        const val CASTLE_BK = 4
        const val CASTLE_BQ = 8
        const val CASTLE_ALL = CASTLE_WK or CASTLE_WQ or CASTLE_BK or CASTLE_BQ

        private val KNIGHT_DELTAS = arrayOf(
            -2 to -1, -2 to 1, -1 to -2, -1 to 2,
            1 to -2, 1 to 2, 2 to -1, 2 to 1
        )
        private val KING_DELTAS = arrayOf(
            -1 to -1, -1 to 0, -1 to 1,
            0 to -1, 0 to 1,
            1 to -1, 1 to 0, 1 to 1
        )
        private val ORTHOGONAL_DIRS = arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
        private val DIAGONAL_DIRS = arrayOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1)

        fun algebraicToIndex(square: String): Int {
            require(square.length == 2) { "Invalid square coordinate: $square" }
            val file = square[0] - 'a'
            val rank = square[1] - '1'
            require(file in 0..7 && rank in 0..7) { "Out of range square coordinate: $square" }
            return rank * 8 + file
        }

        fun indexToAlgebraic(index: Int): String {
            require(index in 0..63) { "Square index out of bounds: $index" }
            val fileChar = ('a'.code + (index % 8)).toChar()
            val rankChar = ('1'.code + (index / 8)).toChar()
            return "$fileChar$rankChar"
        }

        fun startingPosition(): ChessPosition = fromFen(STARTING_FEN)

        fun fromFen(fen: String): ChessPosition {
            val parts = fen.trim().split(Regex("\\s+"))
            require(parts.size >= 2) { "FEN must contain at least placement and active color: $fen" }

            val ranks = parts[0].split('/')
            require(ranks.size == 8) { "FEN board section must have 8 ranks: $fen" }

            val squares = Array(64) { PieceLabel.EMPTY }
            for ((fenRowIdx, rankStr) in ranks.withIndex()) {
                val rank = 7 - fenRowIdx
                var file = 0
                for (ch in rankStr) {
                    if (ch in '1'..'8') {
                        file += (ch - '0')
                    } else {
                        require(file < 8) { "Too many files in rank $rankStr" }
                        squares[rank * 8 + file] = PieceLabel.fromFenChar(ch)
                        file++
                    }
                }
                require(file == 8) { "Incomplete rank in FEN: $rankStr" }
            }

            val whiteToMove = when (parts[1]) {
                "w" -> true
                "b" -> false
                else -> throw IllegalArgumentException("Invalid active color in FEN: ${parts[1]}")
            }

            var castlingMask = 0
            val castlingField = parts.getOrElse(2) { "-" }
            if (castlingField != "-") {
                if ('K' in castlingField) castlingMask = castlingMask or CASTLE_WK
                if ('Q' in castlingField) castlingMask = castlingMask or CASTLE_WQ
                if ('k' in castlingField) castlingMask = castlingMask or CASTLE_BK
                if ('q' in castlingField) castlingMask = castlingMask or CASTLE_BQ
            }

            val epField = parts.getOrElse(3) { "-" }
            val epSquare = if (epField == "-") null else algebraicToIndex(epField)
            val halfmove = parts.getOrNull(4)?.toIntOrNull() ?: 0
            val fullmove = (parts.getOrNull(5)?.toIntOrNull() ?: 1).coerceAtLeast(1)

            return ChessPosition(
                squares = squares,
                whiteToMove = whiteToMove,
                castlingMask = cleanCastlingMask(squares, castlingMask),
                epSquare = epSquare,
                halfmoveClock = halfmove,
                fullmoveNumber = fullmove
            )
        }

        fun cleanCastlingMask(squares: Array<PieceLabel>, mask: Int): Int {
            var cleaned = mask
            if (squares[4] != PieceLabel.WK || squares[7] != PieceLabel.WR) {
                cleaned = cleaned and CASTLE_WK.inv()
            }
            if (squares[4] != PieceLabel.WK || squares[0] != PieceLabel.WR) {
                cleaned = cleaned and CASTLE_WQ.inv()
            }
            if (squares[60] != PieceLabel.BK || squares[63] != PieceLabel.BR) {
                cleaned = cleaned and CASTLE_BK.inv()
            }
            if (squares[60] != PieceLabel.BK || squares[56] != PieceLabel.BR) {
                cleaned = cleaned and CASTLE_BQ.inv()
            }
            return cleaned
        }

        /**
         * Canonical position identity (`<placement> <activeSide> <castling>`) ignoring move clocks
         * so repeated board states are detected accurately across plies.
         */
        fun canonicalPositionKey(fen: String): String {
            val tokens = fen.trim().split(Regex("\\s+"))
            val board = tokens.getOrElse(0) { "" }
            val side = tokens.getOrElse(1) { "w" }
            val castling = tokens.getOrElse(2) { "-" }
            return "$board $side $castling"
        }

        /**
         * Infer the UCI move (`e2e4`, `g1f3`, etc.) that transitioned `prevFen` to `nextFen`.
         */
        fun inferMoveUci(prevFen: String, nextFen: String): String? {
            val prev = runCatching { fromFen(prevFen) }.getOrNull() ?: return null
            val next = runCatching { fromFen(nextFen) }.getOrNull() ?: return null
            val nextSquares = next.copySquares()

            for (candidateStart in listOf(prev, prev.withTurn(!prev.whiteToMove))) {
                val inactiveSign = if (candidateStart.whiteToMove) -1 else 1
                if (candidateStart.isKingInCheck(inactiveSign)) continue
                for (move in candidateStart.generateLegalMoves()) {
                    if (candidateStart.applyMove(move).matchesExactSquares(nextSquares)) {
                        return move.toUci()
                    }
                }
            }

            // Fallback: single-piece relocation diff
            var vacatedIdx = -1
            var arrivedIdx = -1
            var vacatedCount = 0
            var arrivedCount = 0
            for (i in 0 until 64) {
                val p0 = prev.pieceAt(i)
                val p1 = next.pieceAt(i)
                if (p0 != PieceLabel.EMPTY && p1 == PieceLabel.EMPTY) {
                    vacatedIdx = i
                    vacatedCount++
                } else if (p1 != PieceLabel.EMPTY && p0 != p1) {
                    arrivedIdx = i
                    arrivedCount++
                }
            }
            return if (vacatedCount == 1 && arrivedCount == 1) {
                "${indexToAlgebraic(vacatedIdx)}${indexToAlgebraic(arrivedIdx)}"
            } else {
                null
            }
        }
    }

    fun withTurn(newWhiteToMove: Boolean): ChessPosition {
        if (newWhiteToMove == whiteToMove) return this
        return ChessPosition(
            squares = squares.copyOf(),
            whiteToMove = newWhiteToMove,
            castlingMask = castlingMask,
            epSquare = null,
            halfmoveClock = halfmoveClock,
            fullmoveNumber = fullmoveNumber
        )
    }
}

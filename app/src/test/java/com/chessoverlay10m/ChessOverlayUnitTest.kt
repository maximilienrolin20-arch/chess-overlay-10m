package com.chessoverlay10m

import com.chessoverlay10m.engine.EngineAnalysis
import com.chessoverlay10m.engine.PvLine
import com.chessoverlay10m.engine.UciEngineClient
import com.chessoverlay10m.overlay.OverlayEvalTracker
import com.chessoverlay10m.vision.BoardTracker
import com.chessoverlay10m.vision.ChessPosition
import com.chessoverlay10m.vision.ClassificationResult
import com.chessoverlay10m.vision.EvalBarBbox
import com.chessoverlay10m.vision.EvalBarReader
import com.chessoverlay10m.vision.EvalBarReading
import com.chessoverlay10m.vision.EvalSource
import com.chessoverlay10m.vision.HeuristicPieceClassifier
import com.chessoverlay10m.vision.PieceClassifier
import com.chessoverlay10m.vision.PieceLabel
import com.chessoverlay10m.vision.SquarePatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ChessOverlayUnitTest {

    private class EncodedSquareClassifier : PieceClassifier {
        override val name: String = "EncodedSquareClassifier"
        var classifyCalls: Int = 0

        override fun classify(patch: SquarePatch): ClassificationResult {
            classifyCalls++
            val centerPixel = patch.argbPixels[patch.argbPixels.size / 2]
            val idx = ((centerPixel shr 16) and 0xFF) / 15
            val label = PieceLabel.entries[idx.coerceIn(0, PieceLabel.entries.lastIndex)]
            return ClassificationResult(label, 0.96f)
        }
    }

    private fun renderEncodedBoard(position: ChessPosition, flipped: Boolean = false): IntArray {
        val size = 256
        val cell = size / 8
        val pixels = IntArray(size * size)

        for (row in 0 until 8) {
            val rank = if (flipped) row else 7 - row
            for (col in 0 until 8) {
                val file = if (flipped) 7 - col else col
                val piece = position.pieceAt(rank * 8 + file)
                val channelVal = piece.ordinal * 15
                val argb = (0xFF shl 24) or (channelVal shl 16) or (channelVal shl 8) or channelVal
                for (py in 0 until cell) {
                    val y = row * cell + py
                    for (px in 0 until cell) {
                        val x = col * cell + px
                        pixels[y * size + x] = argb
                    }
                }
            }
        }
        return pixels
    }

    private fun renderSynthetic2dBoard(position: ChessPosition, flipped: Boolean = false): IntArray {
        val size = 256
        val cell = size / 8
        val pixels = IntArray(size * size)
        val lightTile = (0xFF shl 24) or (238 shl 16) or (216 shl 8) or 184
        val darkTile = (0xFF shl 24) or (178 shl 16) or (134 shl 8) or 98
        val whiteBody = (0xFF shl 24) or (248 shl 16) or (248 shl 8) or 248
        val blackBody = (0xFF shl 24) or (24 shl 16) or (24 shl 8) or 24

        for (row in 0 until 8) {
            val rank = if (flipped) row else 7 - row
            for (col in 0 until 8) {
                val file = if (flipped) 7 - col else col
                val tileColor = if ((row + col) % 2 == 0) lightTile else darkTile
                val piece = position.pieceAt(rank * 8 + file)

                for (py in 0 until cell) {
                    val y = row * cell + py
                    for (px in 0 until cell) {
                        val x = col * cell + px
                        val inSilhouette = px in 9..22 && py in 10..25
                        pixels[y * size + x] = when {
                            piece == PieceLabel.EMPTY || !inSilhouette -> tileColor
                            piece.colorSign > 0 -> whiteBody
                            else -> blackBody
                        }
                    }
                }
            }
        }
        return pixels
    }

    private fun renderVerticalEvalBar(
        width: Int,
        height: Int,
        whiteBottomRatio: Float
    ): IntArray {
        val pixels = IntArray(width * height)
        val blackRows = ((1f - whiteBottomRatio) * height).toInt().coerceIn(0, height)
        val darkColor = (0xFF shl 24) or (34 shl 16) or (34 shl 8) or 34
        val lightColor = (0xFF shl 24) or (244 shl 16) or (244 shl 8) or 244

        for (y in 0 until height) {
            val c = if (y < blackRows) darkColor else lightColor
            for (x in 0 until width) {
                pixels[y * width + x] = c
            }
        }
        return pixels
    }

    @Test
    fun testUciInfoAndBestMoveParsing() {
        val pv1Cp = UciEngineClient.parseInfoLine(
            "info depth 14 seldepth 19 multipv 1 score cp 48 nodes 31000 pv e2e4 e7e5"
        )
        assertNotNull(pv1Cp)
        assertEquals(14, pv1Cp!!.depth)
        assertEquals(48, pv1Cp.evalCp)
        assertNull(pv1Cp.mateIn)

        val pv2Ignored = UciEngineClient.parseInfoLine(
            "info depth 14 seldepth 18 multipv 2 score cp 19 nodes 31000 pv d2d4 d7d5"
        )
        assertNull(pv2Ignored)

        val pv1Mate = UciEngineClient.parseInfoLine(
            "info depth 18 multipv 1 score mate -3 pv g1h1 d8h4"
        )
        assertNotNull(pv1Mate)
        assertNull(pv1Mate!!.evalCp)
        assertEquals(-3, pv1Mate.mateIn)

        val best = UciEngineClient.parseBestMoveLine("bestmove e2e4 ponder e7e5")
        assertNotNull(best)
        assertEquals("e2e4", best!!.first)
        assertEquals("e7e5", best.second)
    }

    @Test
    fun testUciSubprocessHandshakeAndAnalysis() {
        val tempDir = Files.createTempDirectory("uci_mock").toFile()
        try {
            val mockScript = File(tempDir, "mock_sf.sh")
            val recordedLog = File(tempDir, "commands.log")
            mockScript.writeText(
                """#!/usr/bin/env bash
                while IFS= read -r cmd; do
                  echo "${'$'}cmd" >> "${recordedLog.absolutePath}"
                  case "${'$'}cmd" in
                    uci)
                      echo "id name MockStockfish"
                      echo "uciok"
                      ;;
                    isready)
                      echo "readyok"
                      ;;
                    go\ movetime*)
                      echo "info depth 12 multipv 1 score cp 35 pv e2e4 e7e5"
                      echo "info depth 12 multipv 2 score cp 12 pv d2d4 d7d5"
                      echo "bestmove e2e4 ponder e7e5"
                      ;;
                    quit)
                      exit 0
                      ;;
                  esac
                done
                """.trimIndent()
            )
            mockScript.setExecutable(true, true)

            UciEngineClient(executableFile = mockScript).use { client ->
                val result = client.analyze(ChessPosition.STARTING_FEN, movetimeMs = 200)
                assertEquals("e2e4", result.bestMove)
                assertEquals("e7e5", result.ponder)
                assertEquals(35, result.evalCp)
                assertNull(result.mateIn)
                assertEquals(12, result.depth)
            }

            val logText = recordedLog.readText()
            assertTrue(logText.contains("setoption name Threads value 1"))
            assertTrue(logText.contains("setoption name Hash value 32"))
            assertTrue(logText.contains("setoption name MultiPV value 2"))
            assertTrue(logText.contains("setoption name UCI_LimitStrength value true"))
            assertTrue(logText.contains("setoption name UCI_Elo value 1600"))
            assertTrue(logText.contains("ucinewgame"))
            assertTrue(logText.contains("go movetime 200"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testBoardTrackerStabilityAndDifferentialFenUpdate() {
        val clf = EncodedSquareClassifier()
        val tracker = BoardTracker(
            classifier = clf,
            squareDiffThreshold = 12.0f,
            stabilityPolls = 2,
            minConfidence = 0.70f
        )

        val pos0 = ChessPosition.startingPosition()
        val frame0 = renderEncodedBoard(pos0)

        // Poll 1: unstable (needs 2 consecutive stable polls)
        val snap1 = tracker.processBoardPixels(frame0, 256, 256, flipped = false)
        assertFalse(snap1.stableFrame)

        // Poll 2: settled on starting position
        val snap2 = tracker.processBoardPixels(frame0, 256, 256, flipped = false)
        assertTrue(snap2.stableFrame)
        assertEquals(ChessPosition.STARTING_FEN, snap2.fen)
        assertFalse(snap2.detectedFlipped)

        // Play 1. e4 (e2 -> e4)
        val e2e4 = pos0.generateLegalMoves().first { it.toUci() == "e2e4" }
        val pos1 = pos0.applyMove(e2e4)
        val frame1 = renderEncodedBoard(pos1)

        clf.classifyCalls = 0
        val snapAnim = tracker.processBoardPixels(frame1, 256, 256, flipped = false)
        assertFalse(snapAnim.stableFrame)
        assertEquals(0, clf.classifyCalls)

        val snapMoved = tracker.processBoardPixels(frame1, 256, 256, flipped = false)
        assertTrue(snapMoved.stableFrame)
        assertTrue(snapMoved.positionChanged)
        assertEquals(setOf("e2", "e4"), snapMoved.changedSquares)
        // Verify ONLY the 2 modified squares were reclassified, not all 64
        assertEquals(2, clf.classifyCalls)
        assertEquals(pos1.toFen(), snapMoved.fen)
        assertFalse(snapMoved.whiteToMove)
    }

    @Test
    fun testHeuristicPieceClassifierWithBoardTracker() {
        val tracker = BoardTracker(
            classifier = HeuristicPieceClassifier(),
            squareDiffThreshold = 10.0f,
            stabilityPolls = 2
        )

        val pos0 = ChessPosition.startingPosition()
        val img0 = renderSynthetic2dBoard(pos0)
        tracker.processBoardPixels(img0, 256, 256, flipped = false)
        tracker.processBoardPixels(img0, 256, 256, flipped = false)
        assertEquals(ChessPosition.STARTING_FEN, tracker.currentFen)

        val e2e4 = pos0.generateLegalMoves().first { it.toUci() == "e2e4" }
        val pos1 = pos0.applyMove(e2e4)
        val img1 = renderSynthetic2dBoard(pos1)
        tracker.processBoardPixels(img1, 256, 256, flipped = false)
        val updated = tracker.processBoardPixels(img1, 256, 256, flipped = false)

        assertTrue(updated.positionChanged)
        assertEquals(pos1.toFen(), updated.fen)
    }

    @Test
    fun testRequirement1AutomaticCampDetectionWithoutManualSetting() {
        // User opens a game as Black (Black pieces on bottom rows 6-7, White on top rows 0-1),
        // while default manual `flipped` flag is still false.
        val tracker = BoardTracker(
            classifier = HeuristicPieceClassifier(),
            squareDiffThreshold = 10.0f,
            stabilityPolls = 2
        )

        val pos0 = ChessPosition.startingPosition()
        val blackAtBottomStart = renderSynthetic2dBoard(pos0, flipped = true)

        tracker.processBoardPixels(blackAtBottomStart, 256, 256, flipped = false, autoDetectSide = true)
        val initialSnap = tracker.processBoardPixels(
            blackAtBottomStart,
            256,
            256,
            flipped = false,
            autoDetectSide = true
        )

        assertTrue(initialSnap.stableFrame)
        assertTrue(initialSnap.detectedFlipped)
        assertFalse(initialSnap.userPlaysWhite)
        assertTrue(initialSnap.whiteToMove)
        assertEquals(ChessPosition.STARTING_FEN, initialSnap.fen)

        // Opponent (White, top of screen) plays 1. e4 -> trait switches to Black ('b')
        val pos1 = pos0.applyMove(pos0.generateLegalMoves().first { it.toUci() == "e2e4" })
        val blackAtBottomAfterE4 = renderSynthetic2dBoard(pos1, flipped = true)
        tracker.processBoardPixels(blackAtBottomAfterE4, 256, 256, flipped = false, autoDetectSide = true)
        val afterE4Snap = tracker.processBoardPixels(
            blackAtBottomAfterE4,
            256,
            256,
            flipped = false,
            autoDetectSide = true
        )

        assertTrue(afterE4Snap.positionChanged)
        assertTrue(afterE4Snap.detectedFlipped)
        assertFalse(afterE4Snap.whiteToMove)
        assertEquals(pos1.toFen(), afterE4Snap.fen)

        // User starts a new game right after, now playing White (White pieces at bottom)!
        val whiteAtBottomNewGame = renderSynthetic2dBoard(pos0, flipped = false)
        tracker.processBoardPixels(whiteAtBottomNewGame, 256, 256, flipped = false, autoDetectSide = true)
        val switchedGameSnap = tracker.processBoardPixels(
            whiteAtBottomNewGame,
            256,
            256,
            flipped = false,
            autoDetectSide = true
        )

        assertTrue(switchedGameSnap.positionChanged)
        assertFalse(switchedGameSnap.detectedFlipped)
        assertTrue(switchedGameSnap.userPlaysWhite)
        assertTrue(switchedGameSnap.whiteToMove)
        assertEquals(ChessPosition.STARTING_FEN, switchedGameSnap.fen)
    }

    @Test
    fun testRequirement2BestMoveUpdatedOnEveryHalfMove() {
        val tracker = BoardTracker(
            classifier = EncodedSquareClassifier(),
            squareDiffThreshold = 10.0f,
            stabilityPolls = 2
        )
        val evalTracker = OverlayEvalTracker(blunderDropCp = 150, showArrowsAlways = true)

        val plies = listOf(
            "e2e4" to EngineAnalysis(bestMove = "e7e5", evalCp = -30, depth = 12),
            "e7e5" to EngineAnalysis(bestMove = "g1f3", evalCp = 35, depth = 12),
            "g1f3" to EngineAnalysis(bestMove = "b8c6", evalCp = -28, depth = 13),
            "b8c6" to EngineAnalysis(bestMove = "f1b5", evalCp = 40, depth = 13)
        )

        var pos = ChessPosition.startingPosition()
        val startImg = renderEncodedBoard(pos, flipped = false)
        tracker.processBoardPixels(startImg, 256, 256)
        val snap0 = tracker.processBoardPixels(startImg, 256, 256)
        assertTrue(snap0.positionChanged)

        var prevBestMove: String? = "e2e4"
        var uiState = evalTracker.evaluate(
            fen = snap0.fen,
            analysis = EngineAnalysis(bestMove = "e2e4", evalCp = 32, depth = 12),
            flipped = snap0.detectedFlipped,
            overlayEnabled = true
        )
        assertEquals("e2e4", uiState.bestMoveUci)

        for ((playedUci, nextStockfishReply) in plies) {
            val legal = pos.generateLegalMoves().first { it.toUci() == playedUci }
            pos = pos.applyMove(legal)
            val img = renderEncodedBoard(pos, flipped = false)

            tracker.processBoardPixels(img, 256, 256)
            val snap = tracker.processBoardPixels(img, 256, 256)

            assertTrue("Expected positionChanged on half-move $playedUci", snap.positionChanged)
            assertEquals(pos.toFen(), snap.fen)

            uiState = evalTracker.evaluate(
                fen = snap.fen,
                analysis = nextStockfishReply,
                flipped = snap.detectedFlipped,
                overlayEnabled = true
            )
            assertEquals(nextStockfishReply.bestMove, uiState.bestMoveUci)
            assertNotEquals("Best move must not stay frozen on previous ply", prevBestMove, uiState.bestMoveUci)
            assertTrue(uiState.showArrow)
            prevBestMove = uiState.bestMoveUci
        }
    }

    @Test
    fun testRequirement3EvalBarReaderAndStockfishFallback() {
        val parsedBbox = EvalBarBbox.parse("12, 180, 28, 720")
        assertNotNull(parsedBbox)
        assertEquals(12, parsedBbox!!.left)
        assertEquals(720, parsedBbox.height)
        assertEquals("12,180,28,720", parsedBbox.serialize())

        val reader = EvalBarReader()

        // 1. Genuine vertical eval bar: 70% White (bottom), 30% Black (top)
        val bar70Px = renderVerticalEvalBar(width = 24, height = 200, whiteBottomRatio = 0.70f)
        val reading70 = reader.readFromPixels(bar70Px, 24, 200)
        assertTrue(reading70.detected)
        assertEquals(70, reading70.whitePercent)
        assertTrue(reading70.whiteEvalCp in 180..280)

        // 2. Absent/occluded eval bar (solid dark background) -> NOT_DETECTED
        val solidDark = IntArray(24 * 200) { (0xFF shl 24) or (30 shl 16) or (34 shl 8) or 42 }
        val hiddenReading = reader.readFromPixels(solidDark, 24, 200)
        assertFalse(hiddenReading.detected)

        // 3. Alternating 8-stripe chessboard pattern accidentally inside bbox -> rejected (not bimodal)
        val striped = IntArray(24 * 200)
        for (y in 0 until 200) {
            val band = (y * 8) / 200
            val c = if (band % 2 == 0) {
                (0xFF shl 24) or (240 shl 16) or (240 shl 8) or 240
            } else {
                (0xFF shl 24) or (30 shl 16) or (30 shl 8) or 30
            }
            for (x in 0 until 24) striped[y * 24 + x] = c
        }
        assertFalse(reader.readFromPixels(striped, 24, 200).detected)

        // 4. OverlayEvalTracker uses eval bar when detected, and flips sign when user plays Black
        val evalTracker = OverlayEvalTracker(blunderDropCp = 150, showArrowsAlways = true)
        val sfAnalysis = EngineAnalysis(bestMove = "e7e5", evalCp = -45, depth = 13)
        val blackTurnFen = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"

        val withBarForBlack = evalTracker.evaluate(
            fen = blackTurnFen,
            analysis = sfAnalysis,
            flipped = true,
            overlayEnabled = true,
            evalBarReading = reading70
        )
        assertEquals(EvalSource.EVAL_BAR, withBarForBlack.evalSource)
        assertEquals(70, withBarForBlack.evalBarWhitePercent)
        assertTrue(withBarForBlack.evalText.startsWith("-")) // White +2.30 -> Black user -2.30
        assertEquals("e7e5", withBarForBlack.bestMoveUci)

        // 5. Automatic fallback to Stockfish when bar is absent/hidden
        val withFallback = evalTracker.evaluate(
            fen = blackTurnFen,
            analysis = sfAnalysis,
            flipped = true,
            overlayEnabled = true,
            evalBarReading = EvalBarReading.NOT_DETECTED
        )
        assertEquals(EvalSource.STOCKFISH, withFallback.evalSource)
        assertNull(withFallback.evalBarWhitePercent)
        assertEquals("-0.45", withFallback.evalText)
        assertEquals("e7e5", withFallback.bestMoveUci)
    }

    @Test
    fun testOverlayFormattingAndBlunderAlert() {
        assertEquals("+0.45", OverlayEvalTracker.formatEvaluation(45, null))
        assertEquals("-1.80", OverlayEvalTracker.formatEvaluation(-180, null))
        assertEquals("M3", OverlayEvalTracker.formatEvaluation(null, 3))
        assertEquals("-M2", OverlayEvalTracker.formatEvaluation(null, -2))

        val evalTracker = OverlayEvalTracker(blunderDropCp = 150, showArrowsAlways = false)
        val s1 = evalTracker.evaluate(
            fen = ChessPosition.STARTING_FEN,
            analysis = EngineAnalysis(bestMove = "e2e4", evalCp = 40, depth = 12),
            flipped = false,
            overlayEnabled = true
        )
        assertFalse(s1.blunderAlert)
        assertFalse(s1.showArrow)
        assertEquals("+0.40", s1.evalText)

        // After White blunders, it is Black's turn ('b') and Black's UCI score is +170 cp (-170 cp for White -> 210 cp drop >= 150)
        val afterWhiteBlunderFen = "rnbqkbnr/pppppppp/8/8/8/5P2/PPPPP1PP/RNBQKBNR b KQkq - 0 1"
        val s2 = evalTracker.evaluate(
            fen = afterWhiteBlunderFen,
            analysis = EngineAnalysis(bestMove = "e7e5", evalCp = 170, depth = 13),
            flipped = false,
            overlayEnabled = true
        )
        assertTrue(s2.blunderAlert)
        assertTrue(s2.showArrow)
        assertEquals("-1.70", s2.evalText)
    }

    @Test
    fun testRule1AutomaticReevaluationOnEveryWhiteAndBlackMoveWithUci() {
        val tempDir = Files.createTempDirectory("uci_per_move").toFile()
        try {
            val mockScript = File(tempDir, "mock_sf_moves.sh")
            val recordedLog = File(tempDir, "uci_moves.log")
            mockScript.writeText(
                """#!/usr/bin/env bash
                last_fen=""
                while IFS= read -r cmd; do
                  echo "${'$'}cmd" >> "${recordedLog.absolutePath}"
                  case "${'$'}cmd" in
                    uci)
                      echo "id name MockStockfish"
                      echo "uciok"
                      ;;
                    isready)
                      echo "readyok"
                      ;;
                    position\ fen*)
                      last_fen="${'$'}{cmd#position fen }"
                      ;;
                    go\ movetime*)
                      if [[ "${'$'}last_fen" == *" b "* ]]; then
                        echo "info depth 12 multipv 1 score cp -30 pv e7e5 g1f3"
                        echo "info depth 12 multipv 2 score cp -40 pv c7c5 g1f3"
                        echo "bestmove e7e5 ponder g1f3"
                      else
                        echo "info depth 12 multipv 1 score cp 42 pv g1f3 b8c6"
                        echo "info depth 12 multipv 2 score cp 30 pv d2d4 d7d5"
                        echo "bestmove g1f3 ponder b8c6"
                      fi
                      ;;
                    quit)
                      exit 0
                      ;;
                  esac
                done
                """.trimIndent()
            )
            mockScript.setExecutable(true, true)

            val tracker = BoardTracker(
                classifier = HeuristicPieceClassifier(),
                squareDiffThreshold = 8.5f,
                stabilityPolls = 2
            )
            val evalTracker = OverlayEvalTracker(blunderDropCp = 150, showArrowsAlways = true)

            UciEngineClient(executableFile = mockScript).use { client ->
                var pos = ChessPosition.startingPosition()
                val f0 = renderSynthetic2dBoard(pos)
                tracker.processBoardPixels(f0, 256, 256)
                val s0 = tracker.processBoardPixels(f0, 256, 256)
                assertTrue(s0.positionChanged)
                assertTrue(s0.whiteToMove)

                // 1. White plays e2e4 -> full FEN rebuilt with trait 'b', Stockfish queried (go movetime 200)
                pos = pos.applyMove(pos.generateLegalMoves().first { it.toUci() == "e2e4" })
                val f1 = renderSynthetic2dBoard(pos)
                tracker.processBoardPixels(f1, 256, 256)
                val s1 = tracker.processBoardPixels(f1, 256, 256)
                assertTrue(s1.positionChanged)
                assertFalse(s1.whiteToMove)
                assertEquals("e2e4", s1.lastPlayedMoveUci)
                assertEquals(pos.toFen(), s1.fen)

                val a1 = client.analyze(s1.fen, movetimeMs = 200)
                val ui1 = evalTracker.evaluate(s1.fen, a1, s1.detectedFlipped, true, playedMoveUci = s1.lastPlayedMoveUci)
                assertEquals("e7e5", ui1.bestMoveUci)
                assertEquals("+0.30", ui1.evalText)

                // 2. Black plays e7e5 -> full FEN rebuilt with trait 'w', Stockfish queried (go movetime 200)
                pos = pos.applyMove(pos.generateLegalMoves().first { it.toUci() == "e7e5" })
                val f2 = renderSynthetic2dBoard(pos)
                tracker.processBoardPixels(f2, 256, 256)
                val s2 = tracker.processBoardPixels(f2, 256, 256)
                assertTrue(s2.positionChanged)
                assertTrue(s2.whiteToMove)
                assertEquals("e7e5", s2.lastPlayedMoveUci)
                assertEquals(pos.toFen(), s2.fen)

                val a2 = client.analyze(s2.fen, movetimeMs = 200)
                val ui2 = evalTracker.evaluate(s2.fen, a2, s2.detectedFlipped, true, playedMoveUci = s2.lastPlayedMoveUci)
                assertEquals("g1f3", ui2.bestMoveUci)
                assertEquals("+0.42", ui2.evalText)
            }

            val log = recordedLog.readText()
            assertTrue(log.contains("position fen rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1"))
            assertTrue(log.contains("position fen rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq e6 0 2"))
            assertEquals(2, Regex("go movetime 200").findAll(log).count())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testRule2Persistent64SquareMemoryPreservesUnmodifiedPiecesAcrossHighlights() {
        val tracker = BoardTracker(
            classifier = HeuristicPieceClassifier(),
            squareDiffThreshold = 8.5f,
            stabilityPolls = 2
        )

        fun renderWithHighlightsAndOverlayArrow(
            position: ChessPosition,
            highlightedSquares: Set<String>,
            arrowSquare: String?
        ): IntArray {
            val base = renderSynthetic2dBoard(position, flipped = false)
            val size = 256
            val cell = size / 8
            val yellowHighlightLight = (0xFF shl 24) or (246 shl 16) or (246 shl 8) or 112
            val electricCyanOverlay = (0xFF shl 24) or (0 shl 16) or (229 shl 8) or 255

            for (sq in highlightedSquares) {
                val idx = ChessPosition.algebraicToIndex(sq)
                val rank = idx / 8
                val file = idx % 8
                val row = 7 - rank
                val col = file
                val piece = position.pieceAt(idx)
                for (py in 0 until cell) {
                    val y = row * cell + py
                    for (px in 0 until cell) {
                        val x = col * cell + px
                        val inSilhouette = px in 9..22 && py in 10..25
                        if (piece == PieceLabel.EMPTY || !inSilhouette) {
                            base[y * size + x] = yellowHighlightLight
                        }
                    }
                }
            }

            // Simulate our own BoardArrowCanvasView electric-cyan stroke crossing an empty/occupied square
            if (arrowSquare != null) {
                val idx = ChessPosition.algebraicToIndex(arrowSquare)
                val row = 7 - (idx / 8)
                val col = idx % 8
                for (d in 6..25) {
                    base[(row * cell + d) * size + (col * cell + d)] = electricCyanOverlay
                    base[(row * cell + d) * size + (col * cell + (d + 1).coerceAtMost(31))] = electricCyanOverlay
                }
            }
            return base
        }

        var pos = ChessPosition.startingPosition()
        val f0 = renderWithHighlightsAndOverlayArrow(pos, emptySet(), "e4")
        tracker.processBoardPixels(f0, 256, 256)
        tracker.processBoardPixels(f0, 256, 256)
        assertEquals(64, tracker.squareMemorySnapshot().size)

        val movesSequence = listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "g8f6")
        for (uci in movesSequence) {
            val fromSq = uci.substring(0, 2)
            val toSq = uci.substring(2, 4)
            pos = pos.applyMove(pos.generateLegalMoves().first { it.toUci() == uci })
            val frame = renderWithHighlightsAndOverlayArrow(pos, setOf(fromSq, toSq), "d4")
            tracker.processBoardPixels(frame, 256, 256)
            val snap = tracker.processBoardPixels(frame, 256, 256)

            assertTrue("Move $uci must be detected", snap.positionChanged)
            assertEquals("Complete FEN must preserve all 64 squares after $uci", pos.toFen(), snap.fen)
        }

        // Verify persistent 64-square memory kept exact identities of untouched pieces
        val mem = tracker.squareMemorySnapshot()
        assertEquals(64, mem.size)
        assertEquals(PieceLabel.WR, mem["a1"])
        assertEquals(PieceLabel.WQ, mem["d1"])
        assertEquals(PieceLabel.WK, mem["e1"])
        assertEquals(PieceLabel.WR, mem["h1"])
        assertEquals(PieceLabel.BR, mem["a8"])
        assertEquals(PieceLabel.BQ, mem["d8"])
        assertEquals(PieceLabel.BK, mem["e8"])
        assertEquals(PieceLabel.BR, mem["h8"])
        assertEquals(PieceLabel.WB, mem["c4"])
        assertEquals(PieceLabel.BN, mem["f6"])
        assertEquals(movesSequence, tracker.moveHistoryUci)
    }

    @Test
    fun testRule3AntiRepetitionPrefersNextMultiPvAndSignalsWhenNoAlternative() {
        // Verify MultiPV info line parser extracts both multipv 1 and multipv 2 moves
        val pv2Parsed = UciEngineClient.parseMultiPvInfoLine(
            "info depth 14 seldepth 18 multipv 2 score cp 24 nodes 31000 pv d2d4 d7d5"
        )
        assertNotNull(pv2Parsed)
        assertEquals(2, pv2Parsed!!.multipv)
        assertEquals("d2d4", pv2Parsed.move)
        assertEquals("d7d5", pv2Parsed.ponder)
        assertEquals(24, pv2Parsed.evalCp)

        val evalTracker = OverlayEvalTracker(blunderDropCp = 150, showArrowsAlways = true)
        var pos = ChessPosition.startingPosition()

        // Step 0: Starting position
        evalTracker.evaluate(
            fen = pos.toFen(),
            analysis = EngineAnalysis(
                bestMove = "g1f3",
                evalCp = 30,
                depth = 12,
                multiPvLines = listOf(
                    PvLine(1, "g1f3", "b8c6", evalCp = 30, depth = 12),
                    PvLine(2, "e2e4", "e7e5", evalCp = 28, depth = 12)
                )
            ),
            flipped = false,
            overlayEnabled = true
        )

        // Step 1: White plays 1. Nf3 (g1f3)
        pos = pos.applyMove(pos.generateLegalMoves().first { it.toUci() == "g1f3" })
        evalTracker.evaluate(
            fen = pos.toFen(),
            analysis = EngineAnalysis(
                bestMove = "a7a6",
                evalCp = -25,
                depth = 12,
                multiPvLines = listOf(PvLine(1, "a7a6", "e2e4", evalCp = -25, depth = 12))
            ),
            flipped = false,
            overlayEnabled = true,
            playedMoveUci = "g1f3"
        )

        // Step 2: Black plays 1... a6 (a7a6). Now on White's turn, suppose PV1 recommends
        // immediate back-and-forth "f3g1" while MultiPV 2 offers "e2e4".
        pos = pos.applyMove(pos.generateLegalMoves().first { it.toUci() == "a7a6" })
        val antiBackAndForthState = evalTracker.evaluate(
            fen = pos.toFen(),
            analysis = EngineAnalysis(
                bestMove = "f3g1",
                evalCp = 20,
                depth = 12,
                multiPvLines = listOf(
                    PvLine(1, "f3g1", "b8c6", evalCp = 20, depth = 12),
                    PvLine(2, "e2e4", "e7e5", evalCp = 18, depth = 12)
                )
            ),
            flipped = false,
            overlayEnabled = true,
            playedMoveUci = "a7a6"
        )

        assertEquals("e2e4", antiBackAndForthState.bestMoveUci)
        assertTrue(antiBackAndForthState.antiRepetitionApplied)
        assertEquals(2, antiBackAndForthState.selectedPvRank)
        assertEquals("f3g1", antiBackAndForthState.avoidedMoveUci)
        assertFalse(antiBackAndForthState.repetitionWarning)

        // Step 3: Position loop test with NO MultiPV 2 alternative -> must signal repetitionWarning
        evalTracker.reset()
        var loopPos = ChessPosition.startingPosition()
        evalTracker.evaluate(loopPos.toFen(), EngineAnalysis(bestMove = "g1f3", evalCp = 25, depth = 10), false, true)
        loopPos = loopPos.applyMove(loopPos.generateLegalMoves().first { it.toUci() == "g1f3" })
        evalTracker.evaluate(loopPos.toFen(), EngineAnalysis(bestMove = "g8f6", evalCp = -25, depth = 10), false, true, playedMoveUci = "g1f3")
        loopPos = loopPos.applyMove(loopPos.generateLegalMoves().first { it.toUci() == "g8f6" })
        evalTracker.evaluate(loopPos.toFen(), EngineAnalysis(bestMove = "d2d4", evalCp = 25, depth = 10), false, true, playedMoveUci = "g8f6")
        loopPos = loopPos.applyMove(loopPos.generateLegalMoves().first { it.toUci() == "f3g1" })

        // Black to move: f6g8 repeats the exact starting position (already in history), and no PV2 is supplied
        val warningState = evalTracker.evaluate(
            fen = loopPos.toFen(),
            analysis = EngineAnalysis(bestMove = "f6g8", evalCp = 0, depth = 12),
            flipped = false,
            overlayEnabled = true,
            playedMoveUci = "f3g1"
        )
        assertEquals("f6g8", warningState.bestMoveUci)
        assertTrue(warningState.repetitionWarning)
        assertFalse(warningState.antiRepetitionApplied)
    }
}

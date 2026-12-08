package com.chessoverlay10m

import com.chessoverlay10m.engine.EngineAnalysis
import com.chessoverlay10m.engine.UciEngineClient
import com.chessoverlay10m.overlay.OverlayEvalTracker
import com.chessoverlay10m.vision.BoardTracker
import com.chessoverlay10m.vision.ChessPosition
import com.chessoverlay10m.vision.ClassificationResult
import com.chessoverlay10m.vision.HeuristicPieceClassifier
import com.chessoverlay10m.vision.PieceClassifier
import com.chessoverlay10m.vision.PieceLabel
import com.chessoverlay10m.vision.SquarePatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun renderSynthetic2dBoard(position: ChessPosition): IntArray {
        val size = 256
        val cell = size / 8
        val pixels = IntArray(size * size)
        val lightTile = (0xFF shl 24) or (238 shl 16) or (216 shl 8) or 184
        val darkTile = (0xFF shl 24) or (178 shl 16) or (134 shl 8) or 98
        val whiteBody = (0xFF shl 24) or (248 shl 16) or (248 shl 8) or 248
        val blackBody = (0xFF shl 24) or (24 shl 16) or (24 shl 8) or 24

        for (row in 0 until 8) {
            val rank = 7 - row
            for (col in 0 until 8) {
                val file = col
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
}

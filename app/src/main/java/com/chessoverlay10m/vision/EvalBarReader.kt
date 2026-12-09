package com.chessoverlay10m.vision

import android.graphics.Bitmap
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Screen-space bounding box (`eval_bar_bbox`) for the optional evaluation bar region.
 */
data class EvalBarBbox(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int
) {
    val isValid: Boolean
        get() = width >= 4 && height >= 4 && left >= 0 && top >= 0

    fun serialize(): String = "$left,$top,$width,$height"

    companion object {
        fun parse(serialized: String?): EvalBarBbox? {
            if (serialized.isNullOrBlank()) return null
            val parts = serialized.split(',')
            if (parts.size != 4) return null
            val l = parts[0].trim().toIntOrNull() ?: return null
            val t = parts[1].trim().toIntOrNull() ?: return null
            val w = parts[2].trim().toIntOrNull() ?: return null
            val h = parts[3].trim().toIntOrNull() ?: return null
            return EvalBarBbox(l, t, w, h).takeIf { it.isValid }
        }

        /**
         * Compute pixel `eval_bar_bbox` from screen percentages.
         */
        fun fromScreenPercentages(
            screenWidth: Int,
            screenHeight: Int,
            leftPercent: Int,
            topPercent: Int,
            widthPercent: Int,
            heightPercent: Int
        ): EvalBarBbox {
            val w = ((screenWidth * widthPercent.coerceIn(1, 100)) / 100).coerceAtLeast(6)
            val h = ((screenHeight * heightPercent.coerceIn(1, 100)) / 100).coerceAtLeast(6)
            val l = ((screenWidth * leftPercent.coerceIn(0, 99)) / 100)
                .coerceIn(0, (screenWidth - w).coerceAtLeast(0))
            val t = ((screenHeight * topPercent.coerceIn(0, 99)) / 100)
                .coerceIn(0, (screenHeight - h).coerceAtLeast(0))
            return EvalBarBbox(left = l, top = t, width = w, height = h)
        }
    }
}

enum class EvalSource {
    EVAL_BAR,
    STOCKFISH
}

/**
 * Result of reading the evaluation bar inside `eval_bar_bbox` on a given frame.
 *
 * @property detected True if a genuine bimodal light/dark evaluation bar was recognized;
 *                    False if absent, occluded, or hidden (triggers automatic Stockfish fallback).
 * @property whiteProportion Fraction of the bar filled by the White segment in [0.0f..1.0f].
 * @property whiteEvalCp Estimated evaluation in centipawns from White's perspective.
 * @property formattedWhiteEval Formatted string (`+X.XX` / `-X.XX`) from White's perspective.
 */
data class EvalBarReading(
    val detected: Boolean,
    val whiteProportion: Float = 0.5f,
    val whiteEvalCp: Int = 0,
    val formattedWhiteEval: String = "+0.00"
) {
    val whitePercent: Int
        get() = (whiteProportion * 100f).roundToInt().coerceIn(0, 100)

    companion object {
        val NOT_DETECTED = EvalBarReading(detected = false)
    }
}

/**
 * Reads the White/Black fill ratio from a calibrated vertical or horizontal evaluation bar.
 * Automatically rejects solid app backgrounds, board textures, or hidden bars so the caller
 * falls back cleanly to local Stockfish UCI evaluation.
 */
class EvalBarReader(
    private val whiteLumaMin: Float = 170f,
    private val blackLumaMax: Float = 90f,
    private val maxAchromaticSaturation: Float = 58f,
    private val minValidSliceCoverage: Float = 0.72f,
    private val minContrastDelta: Float = 105f
) {

    fun readFromBitmap(frameBitmap: Bitmap, bbox: EvalBarBbox?): EvalBarReading {
        if (bbox == null || !bbox.isValid) {
            return EvalBarReading.NOT_DETECTED
        }
        if (bbox.left >= frameBitmap.width || bbox.top >= frameBitmap.height) {
            return EvalBarReading.NOT_DETECTED
        }

        val cropW = min(bbox.width, frameBitmap.width - bbox.left)
        val cropH = min(bbox.height, frameBitmap.height - bbox.top)
        if (cropW < 4 || cropH < 4) {
            return EvalBarReading.NOT_DETECTED
        }

        val pixels = IntArray(cropW * cropH)
        frameBitmap.getPixels(pixels, 0, cropW, bbox.left, bbox.top, cropW, cropH)
        return readFromPixels(pixels, cropW, cropH)
    }

    /**
     * Analyze a cropped ARGB pixel buffer of `eval_bar_bbox` (vertical if height >= width,
     * horizontal if width > height).
     */
    fun readFromPixels(pixels: IntArray, width: Int, height: Int): EvalBarReading {
        if (width < 4 || height < 4 || pixels.size < width * height) {
            return EvalBarReading.NOT_DETECTED
        }

        val isVertical = height >= width
        val majorLen = if (isVertical) height else width
        val minorLen = if (isVertical) width else height
        if (majorLen < 12) {
            return EvalBarReading.NOT_DETECTED
        }

        // Sample inner 60% across minor axis to avoid 1-2px border strokes
        val minorStart = (minorLen * 0.20f).toInt().coerceAtLeast(0)
        val minorEnd = (minorLen * 0.80f).toInt().coerceAtLeast(minorStart + 1)
        val minorCount = minorEnd - minorStart

        // Slice classification: 1 = white fill, -1 = black fill, 0 = other/text
        val sliceKinds = IntArray(majorLen)
        var whiteSlices = 0
        var blackSlices = 0
        var whiteLumaSum = 0f
        var blackLumaSum = 0f

        for (major in 0 until majorLen) {
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (minor in minorStart until minorEnd) {
                val c = if (isVertical) {
                    pixels[major * width + minor]
                } else {
                    pixels[minor * width + major]
                }
                sumR += (c shr 16) and 0xFF
                sumG += (c shr 8) and 0xFF
                sumB += c and 0xFF
            }

            val r = sumR.toFloat() / minorCount
            val g = sumG.toFloat() / minorCount
            val b = sumB.toFloat() / minorCount
            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            val sat = maxOf(r, g, b) - minOf(r, g, b)

            if (sat <= maxAchromaticSaturation) {
                if (luma >= whiteLumaMin) {
                    sliceKinds[major] = 1
                    whiteSlices++
                    whiteLumaSum += luma
                } else if (luma <= blackLumaMax) {
                    sliceKinds[major] = -1
                    blackSlices++
                    blackLumaSum += luma
                }
            }
        }

        val classifiedSlices = whiteSlices + blackSlices
        val coverage = classifiedSlices.toFloat() / majorLen
        if (coverage < minValidSliceCoverage || classifiedSlices < 8) {
            return EvalBarReading.NOT_DETECTED
        }

        // Require both light and dark segments (>= 2.5% each) so a solid dark-mode background
        // or solid white margin when the bar is hidden is never mistaken for a 100% eval bar.
        val minSideSlices = (majorLen * 0.025f).toInt().coerceAtLeast(1)
        if (whiteSlices < minSideSlices || blackSlices < minSideSlices) {
            return EvalBarReading.NOT_DETECTED
        }

        val meanWhiteLuma = whiteLumaSum / whiteSlices
        val meanBlackLuma = blackLumaSum / blackSlices
        if ((meanWhiteLuma - meanBlackLuma) < minContrastDelta) {
            return EvalBarReading.NOT_DETECTED
        }

        // Verify structural coherence: an evaluation bar consists of two opposing contiguous
        // segments (at most one primary boundary; small text labels inside the bar are tolerated).
        if (!hasSingleBimodalPartition(sliceKinds)) {
            return EvalBarReading.NOT_DETECTED
        }

        val whiteProportion = (whiteSlices.toFloat() / classifiedSlices).coerceIn(0.01f, 0.99f)
        val whiteEvalCp = proportionToCentipawns(whiteProportion)
        val pawns = whiteEvalCp / 100.0
        val formatted = String.format(Locale.US, "%+.2f", pawns)

        return EvalBarReading(
            detected = true,
            whiteProportion = whiteProportion,
            whiteEvalCp = whiteEvalCp,
            formattedWhiteEval = formatted
        )
    }

    /**
     * Check that non-zero slices (+1 and -1) form two clean opposing regions rather than
     * alternating stripes (such as 8x8 chessboard squares or multiline text).
     */
    private fun hasSingleBimodalPartition(sliceKinds: IntArray): Boolean {
        val nonZero = sliceKinds.filter { it != 0 }
        if (nonZero.size < 8) return false

        // Test best split index k where [0..k) is color A and [k..N) is color B
        val n = nonZero.size
        var prefixPlus = 0
        val totalPlus = nonZero.count { it == 1 }
        val totalMinus = n - totalPlus

        var bestErrors = n
        for (k in 0..n) {
            if (k > 0 && nonZero[k - 1] == 1) {
                prefixPlus++
            }
            val prefixMinus = k - prefixPlus
            val suffixPlus = totalPlus - prefixPlus
            val suffixMinus = totalMinus - prefixMinus

            // Option A: [+1 on first side, -1 on second side]
            val errWhiteThenBlack = prefixMinus + suffixPlus
            // Option B: [-1 on first side, +1 on second side]
            val errBlackThenWhite = prefixPlus + suffixMinus

            val minErr = min(errWhiteThenBlack, errBlackThenWhite)
            if (minErr < bestErrors) {
                bestErrors = minErr
            }
        }

        // Allow <= 10% outlier slices (e.g. anti-aliased numeric label digits inside the bar)
        return bestErrors.toFloat() / n <= 0.10f
    }

    companion object {
        // Lichess / Stockfish logistic win-probability constant: p = 1 / (1 + exp(-0.00368208 * cp))
        private const val LOGISTIC_CP_SCALE = 271.58f
        private const val MAX_BAR_ABS_CP = 1500

        /**
         * Convert White's fill proportion (0.01..0.99) into centipawns from White's perspective.
         */
        fun proportionToCentipawns(whiteProportion: Float): Int {
            val clamped = whiteProportion.coerceIn(0.005f, 0.995f)
            if (abs(clamped - 0.5f) < 0.004f) {
                return 0
            }
            val odds = (clamped / (1f - clamped)).toDouble()
            val rawCp = (LOGISTIC_CP_SCALE * ln(odds)).roundToInt()
            return rawCp.coerceIn(-MAX_BAR_ABS_CP, MAX_BAR_ABS_CP)
        }
    }
}

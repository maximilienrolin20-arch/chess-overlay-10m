package com.chessoverlay10m.vision

import android.content.Context
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Cropped ARGB pixel buffer for a single chessboard square.
 */
class SquarePatch(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray
) {
    init {
        require(width > 0 && height > 0 && argbPixels.size == width * height) {
            "Invalid SquarePatch dimensions ($width x $height) for buffer size ${argbPixels.size}"
        }
    }
}

data class ClassificationResult(
    val label: PieceLabel,
    val confidence: Float
)

/**
 * Common contract for square piece classifiers (13 classes: empty, wP..wK, bP..bK).
 */
interface PieceClassifier : Closeable {
    val name: String
    fun classify(patch: SquarePatch): ClassificationResult
    override fun close() {}
}

/**
 * Recognizes high-saturation electric-cyan (`#00E5FF`) and neon-magenta (`#FF00C8`) pixels
 * drawn by `BoardArrowCanvasView` so screen-captured overlay arrows never pollute piece vision.
 */
object OverlayChromaFilter {
    fun isOverlayArrowPixel(r: Int, g: Int, b: Int): Boolean {
        val isElectricCyan = (b >= 155 && g >= 145 && (b - r) >= 80 && (g - r) >= 70)
        val isNeonMagenta = (r >= 165 && b >= 135 && (r - g) >= 115 && (b - g) >= 90)
        return isElectricCyan || isNeonMagenta
    }
}

/**
 * Immediate model-free fallback classifier operating on 2D mobile chessboards.
 *
 * Compares outer square border pixels (board tile background color) against the
 * central silhouette region to detect empty squares vs white/black pieces and
 * estimate piece geometry.
 */
class HeuristicPieceClassifier(
    private val foregroundDeltaThreshold: Float = 24f,
    private val minOccupancyRatio: Float = 0.11f
) : PieceClassifier {

    override val name: String = "HeuristicPieceClassifier (repli intégré)"

    override fun classify(patch: SquarePatch): ClassificationResult {
        val w = patch.width
        val h = patch.height
        val px = patch.argbPixels

        val borderX = (w * 0.16f).toInt().coerceAtLeast(1)
        val borderY = (h * 0.16f).toInt().coerceAtLeast(1)

        var bgSumR = 0L
        var bgSumG = 0L
        var bgSumB = 0L
        var bgCount = 0

        for (y in 0 until h) {
            val isOuterY = y < borderY || y >= h - borderY
            for (x in 0 until w) {
                val isOuterX = x < borderX || x >= w - borderX
                if (isOuterX || isOuterY) {
                    val c = px[y * w + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (!OverlayChromaFilter.isOverlayArrowPixel(r, g, b)) {
                        bgSumR += r
                        bgSumG += g
                        bgSumB += b
                        bgCount++
                    }
                }
            }
        }

        if (bgCount == 0) {
            return ClassificationResult(PieceLabel.EMPTY, 0.80f)
        }

        val bgR = bgSumR.toFloat() / bgCount
        val bgG = bgSumG.toFloat() / bgCount
        val bgB = bgSumB.toFloat() / bgCount

        val innerX0 = (w * 0.20f).toInt()
        val innerX1 = (w * 0.80f).toInt().coerceAtLeast(innerX0 + 1)
        val innerY0 = (h * 0.16f).toInt()
        val innerY1 = (h * 0.86f).toInt().coerceAtLeast(innerY0 + 1)

        var innerTotal = 0
        var fgCount = 0
        var topBandFg = 0
        var midBandFg = 0
        var botBandFg = 0
        var lumaSum = 0f
        var brightPixels = 0
        var darkPixels = 0

        val bandSplit1 = innerY0 + (innerY1 - innerY0) / 3
        val bandSplit2 = innerY0 + (2 * (innerY1 - innerY0)) / 3

        for (y in innerY0 until innerY1) {
            for (x in innerX0 until innerX1) {
                val c = px[y * w + x]
                val ri = (c shr 16) and 0xFF
                val gi = (c shr 8) and 0xFF
                val bi = c and 0xFF
                if (OverlayChromaFilter.isOverlayArrowPixel(ri, gi, bi)) {
                    continue
                }

                innerTotal++
                val r = ri.toFloat()
                val g = gi.toFloat()
                val b = bi.toFloat()
                val luma = 0.299f * r + 0.587f * g + 0.114f * b

                val maxChannelDelta = maxOf(abs(r - bgR), abs(g - bgG), abs(b - bgB))
                if (maxChannelDelta >= foregroundDeltaThreshold) {
                    fgCount++
                    lumaSum += luma
                    if (luma >= 145f) brightPixels++
                    if (luma <= 110f) darkPixels++

                    when {
                        y < bandSplit1 -> topBandFg++
                        y < bandSplit2 -> midBandFg++
                        else -> botBandFg++
                    }
                }
            }
        }

        val occupancy = if (innerTotal > 0) fgCount.toFloat() / innerTotal else 0f
        if (occupancy < minOccupancyRatio || fgCount == 0) {
            val emptyConf = (0.96f - occupancy * 2.0f).coerceIn(0.75f, 0.98f)
            return ClassificationResult(PieceLabel.EMPTY, emptyConf)
        }

        val meanFgLuma = lumaSum / fgCount
        val isWhitePiece = if (brightPixels != darkPixels) {
            brightPixels > darkPixels
        } else {
            meanFgLuma >= 128f
        }

        val topRatio = topBandFg.toFloat() / fgCount
        val midRatio = midBandFg.toFloat() / fgCount
        val botRatio = botBandFg.toFloat() / fgCount

        val pieceLabel = when {
            // Compact low silhouette characteristic of pawns
            topRatio < 0.14f && occupancy < 0.36f ->
                if (isWhitePiece) PieceLabel.WP else PieceLabel.BP
            // Wide uniform column characteristic of rooks
            abs(topRatio - botRatio) < 0.10f && midRatio > 0.30f && occupancy < 0.48f ->
                if (isWhitePiece) PieceLabel.WR else PieceLabel.BR
            // Tall dense crown silhouette characteristic of queens / kings
            occupancy >= 0.50f && topRatio >= 0.26f ->
                if (isWhitePiece) PieceLabel.WK else PieceLabel.BK
            occupancy >= 0.44f && topRatio >= 0.22f ->
                if (isWhitePiece) PieceLabel.WQ else PieceLabel.BQ
            // Asymmetric mid-heavy silhouette characteristic of knights / bishops
            midRatio >= 0.36f ->
                if (isWhitePiece) PieceLabel.WN else PieceLabel.BN
            else ->
                if (isWhitePiece) PieceLabel.WB else PieceLabel.BB
        }

        val confidence = (0.74f + min(0.22f, occupancy * 0.4f)).coerceIn(0.74f, 0.96f)
        return ClassificationResult(pieceLabel, confidence)
    }
}

/**
 * TensorFlow Lite piece classifier loading `app/src/main/assets/piece_classifier.tflite`
 * when packaged in the APK. Supports float32 and quantized uint8 input/output tensors.
 */
class TflitePieceClassifier(
    context: Context,
    assetModelName: String = DEFAULT_TFLITE_ASSET_NAME
) : PieceClassifier {

    override val name: String = "TflitePieceClassifier ($assetModelName)"

    private val interpreter: Interpreter
    private val inputHeight: Int
    private val inputWidth: Int
    private val inputType: DataType
    private val outputType: DataType

    init {
        val modelBuffer = loadMappedAsset(context, assetModelName)
        val options = Interpreter.Options().apply {
            setNumThreads(1)
        }
        interpreter = Interpreter(modelBuffer, options)

        val inTensor = interpreter.getInputTensor(0)
        val inShape = inTensor.shape() // Expected [1, H, W, 3]
        inputHeight = if (inShape.size >= 3 && inShape[1] > 0) inShape[1] else 64
        inputWidth = if (inShape.size >= 3 && inShape[2] > 0) inShape[2] else 64
        inputType = inTensor.dataType()

        val outTensor = interpreter.getOutputTensor(0)
        outputType = outTensor.dataType()
    }

    override fun classify(patch: SquarePatch): ClassificationResult {
        val resizedRgb = resizeBilinearRgb(patch, inputWidth, inputHeight)

        val inputBuffer: ByteBuffer = if (inputType == DataType.UINT8) {
            ByteBuffer.allocateDirect(inputWidth * inputHeight * 3).apply {
                order(ByteOrder.nativeOrder())
                for (v in resizedRgb) {
                    put(v.roundToInt().coerceIn(0, 255).toByte())
                }
                rewind()
            }
        } else {
            ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * 4).apply {
                order(ByteOrder.nativeOrder())
                for (v in resizedRgb) {
                    putFloat((v / 255f).coerceIn(0f, 1f))
                }
                rewind()
            }
        }

        val rawScores = FloatArray(13)
        if (outputType == DataType.UINT8) {
            val outBytes = Array(1) { ByteArray(13) }
            interpreter.run(inputBuffer, outBytes)
            val quantParams = interpreter.getOutputTensor(0).quantizationParams()
            val scale = if (quantParams.scale > 0f) quantParams.scale else (1f / 255f)
            val zp = quantParams.zeroPoint
            for (i in 0 until 13) {
                val u = outBytes[0][i].toInt() and 0xFF
                rawScores[i] = (u - zp) * scale
            }
        } else {
            val outFloats = Array(1) { FloatArray(13) }
            interpreter.run(inputBuffer, outFloats)
            System.arraycopy(outFloats[0], 0, rawScores, 0, 13)
        }

        val probs = normalizeProbabilities(rawScores)
        var bestIdx = 0
        var bestProb = probs[0]
        for (i in 1 until 13) {
            if (probs[i] > bestProb) {
                bestProb = probs[i]
                bestIdx = i
            }
        }

        return ClassificationResult(PieceLabel.entries[bestIdx], bestProb)
    }

    override fun close() {
        interpreter.close()
    }

    companion object {
        /**
         * Canonical location inside `app/src/main/assets/` for an optional 13-class `.tflite` model.
         */
        const val DEFAULT_TFLITE_ASSET_NAME = "piece_classifier.tflite"

        private fun loadMappedAsset(context: Context, assetName: String): ByteBuffer {
            context.assets.openFd(assetName).use { afd ->
                FileInputStream(afd.fileDescriptor).channel.use { channel ->
                    return channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        afd.startOffset,
                        afd.declaredLength
                    )
                }
            }
        }

        private fun resizeBilinearRgb(
            patch: SquarePatch,
            dstW: Int,
            dstH: Int
        ): FloatArray {
            val srcW = patch.width
            val srcH = patch.height
            val px = patch.argbPixels
            val out = FloatArray(dstW * dstH * 3)

            for (dy in 0 until dstH) {
                val fy = ((dy + 0.5f) * (srcH.toFloat() / dstH) - 0.5f).coerceIn(0f, (srcH - 1).toFloat())
                val y0 = floor(fy).toInt()
                val y1 = min(y0 + 1, srcH - 1)
                val wy = fy - y0

                for (dx in 0 until dstW) {
                    val fx = ((dx + 0.5f) * (srcW.toFloat() / dstW) - 0.5f).coerceIn(0f, (srcW - 1).toFloat())
                    val x0 = floor(fx).toInt()
                    val x1 = min(x0 + 1, srcW - 1)
                    val wx = fx - x0

                    val c00 = px[y0 * srcW + x0]
                    val c01 = px[y0 * srcW + x1]
                    val c10 = px[y1 * srcW + x0]
                    val c11 = px[y1 * srcW + x1]

                    val outBase = (dy * dstW + dx) * 3
                    for (ch in 0..2) {
                        val shift = (2 - ch) * 8
                        val v00 = ((c00 shr shift) and 0xFF).toFloat()
                        val v01 = ((c01 shr shift) and 0xFF).toFloat()
                        val v10 = ((c10 shr shift) and 0xFF).toFloat()
                        val v11 = ((c11 shr shift) and 0xFF).toFloat()

                        val top = (1f - wx) * v00 + wx * v01
                        val bot = (1f - wx) * v10 + wx * v11
                        out[outBase + ch] = (1f - wy) * top + wy * bot
                    }
                }
            }
            return out
        }

        private fun normalizeProbabilities(scores: FloatArray): FloatArray {
            var sum = 0f
            var allBounded = true
            for (s in scores) {
                if (s < -1e-3f || s > 1.001f) {
                    allBounded = false
                    break
                }
                sum += s
            }
            if (allBounded && abs(sum - 1f) <= 0.05f && sum > 0f) {
                return FloatArray(scores.size) { i -> (scores[i].coerceAtLeast(0f)) / sum }
            }

            val maxScore = scores.maxOrNull() ?: 0f
            val exps = FloatArray(scores.size)
            var expSum = 0f
            for (i in scores.indices) {
                val e = exp((scores[i] - maxScore).toDouble()).toFloat()
                exps[i] = e
                expSum += e
            }
            return if (expSum > 0f) {
                FloatArray(scores.size) { i -> exps[i] / expSum }
            } else {
                FloatArray(scores.size) { 1f / scores.size }
            }
        }
    }
}

object PieceClassifierFactory {
    fun hasBundledTfliteModel(
        context: Context,
        assetName: String = TflitePieceClassifier.DEFAULT_TFLITE_ASSET_NAME
    ): Boolean {
        return try {
            context.assets.list("")?.contains(assetName) == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Automatically loads `app/src/main/assets/piece_classifier.tflite` if present,
     * otherwise returns the immediate `HeuristicPieceClassifier` fallback.
     */
    fun create(context: Context): PieceClassifier {
        if (hasBundledTfliteModel(context)) {
            return try {
                TflitePieceClassifier(context)
            } catch (_: Exception) {
                HeuristicPieceClassifier()
            }
        }
        return HeuristicPieceClassifier()
    }
}

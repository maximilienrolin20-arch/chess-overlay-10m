package com.chessoverlay10m.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.chessoverlay10m.engine.EngineAnalysis
import com.chessoverlay10m.engine.MoveHistoryAdvisor
import com.chessoverlay10m.vision.BoardCalibration
import com.chessoverlay10m.vision.EvalBarBbox
import com.chessoverlay10m.vision.EvalBarReading
import com.chessoverlay10m.vision.EvalSource
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Immutable UI model rendered by FloatingOverlayView and BoardArrowCanvasView.
 */
data class OverlayUiState(
    val overlayEnabled: Boolean = true,
    val evalText: String = "+0.00",
    val evalSource: EvalSource = EvalSource.STOCKFISH,
    val evalBarWhitePercent: Int? = null,
    val bestMoveUci: String? = null,
    val selectedPvRank: Int = 1,
    val antiRepetitionApplied: Boolean = false,
    val repetitionWarning: Boolean = false,
    val avoidedMoveUci: String? = null,
    val blunderAlert: Boolean = false,
    val dropCp: Int = 0,
    val showArrow: Boolean = false,
    val whiteToMove: Boolean = true,
    val depth: Int = 0,
    val flipped: Boolean = false,
    val isRecalculating: Boolean = false
)

/**
 * Combines live evaluation bar readings (`eval_bar_bbox`, with automatic fallback to Stockfish),
 * fresh Stockfish `go movetime 200` best-move results on every White and Black move,
 * `MoveHistoryAdvisor` anti-repetition filtering (`MultiPV`), and blunder drop alerts.
 */
class OverlayEvalTracker(
    var blunderDropCp: Int = DEFAULT_BLUNDER_DROP_CP,
    var showArrowsAlways: Boolean = true,
    val historyAdvisor: MoveHistoryAdvisor = MoveHistoryAdvisor()
) {
    private var previousPlayerScoreCp: Int? = null

    fun reset() {
        previousPlayerScoreCp = null
        historyAdvisor.reset()
    }

    fun evaluate(
        fen: String,
        analysis: EngineAnalysis,
        flipped: Boolean,
        overlayEnabled: Boolean,
        evalBarReading: EvalBarReading? = null,
        playedMoveUci: String? = null
    ): OverlayUiState {
        val tokens = fen.trim().split(Regex("\\s+"))
        val whiteToMove = tokens.getOrNull(1) != "b"
        val playerIsWhite = !flipped
        val uciSign = if (whiteToMove == playerIsWhite) 1 else -1

        // Anti-repetition move selection across recent played moves & recent evaluated FENs
        val selection = historyAdvisor.selectBestMove(
            fen = fen,
            analysis = analysis,
            explicitPlayedMoveUci = playedMoveUci
        )

        val chosenEvalCp = selection.evalCp ?: analysis.evalCp
        val chosenMateIn = selection.mateIn ?: analysis.mateIn

        val sfPositionPlayerCp = analysis.evalCp?.let { it * uciSign }
        val sfPositionPlayerMate = analysis.mateIn?.let { it * uciSign }
        val sfDisplayPlayerCp = chosenEvalCp?.let { it * uciSign }
        val sfDisplayPlayerMate = chosenMateIn?.let { it * uciSign }

        val useEvalBar = evalBarReading != null && evalBarReading.detected
        val activeSource: EvalSource
        val formattedEval: String
        val positionCpForBlunder: Int?
        val barWhitePct: Int?

        if (useEvalBar && evalBarReading != null) {
            activeSource = EvalSource.EVAL_BAR
            val barPlayerCp = if (flipped) -evalBarReading.whiteEvalCp else evalBarReading.whiteEvalCp
            formattedEval = sfDisplayPlayerMate?.let { formatEvaluation(null, it) }
                ?: formatEvaluation(barPlayerCp, null)
            positionCpForBlunder = toUnifiedCentipawns(barPlayerCp, sfPositionPlayerMate)
            barWhitePct = evalBarReading.whitePercent
        } else {
            activeSource = EvalSource.STOCKFISH
            formattedEval = formatEvaluation(sfDisplayPlayerCp, sfDisplayPlayerMate)
            positionCpForBlunder = toUnifiedCentipawns(sfPositionPlayerCp, sfPositionPlayerMate)
            barWhitePct = null
        }

        var isBlunder = false
        var computedDrop = 0
        if (positionCpForBlunder != null) {
            val prev = previousPlayerScoreCp
            if (prev != null) {
                computedDrop = (prev - positionCpForBlunder).coerceAtLeast(0)
                if (computedDrop >= blunderDropCp) {
                    isBlunder = true
                }
            }
            previousPlayerScoreCp = positionCpForBlunder
        }

        val chosenMove = selection.recommendedMove
        val shouldShowArrow = overlayEnabled &&
            !chosenMove.isNullOrBlank() &&
            (showArrowsAlways || isBlunder)

        return OverlayUiState(
            overlayEnabled = overlayEnabled,
            evalText = formattedEval,
            evalSource = activeSource,
            evalBarWhitePercent = barWhitePct,
            bestMoveUci = chosenMove,
            selectedPvRank = selection.selectedPvRank,
            antiRepetitionApplied = selection.antiRepetitionApplied,
            repetitionWarning = selection.repetitionWarning,
            avoidedMoveUci = selection.avoidedMove,
            blunderAlert = overlayEnabled && isBlunder,
            dropCp = computedDrop,
            showArrow = shouldShowArrow,
            whiteToMove = whiteToMove,
            depth = analysis.depth,
            flipped = flipped,
            isRecalculating = false
        )
    }

    /**
     * Refresh the displayed evaluation in real time if the visual evaluation bar finishes
     * animating right after a move, without losing the freshly calculated best move.
     */
    fun refreshWithLiveEvalBar(
        current: OverlayUiState,
        evalBarReading: EvalBarReading?
    ): OverlayUiState {
        if (evalBarReading == null || !evalBarReading.detected) {
            return current
        }
        val barPlayerCp = if (current.flipped) -evalBarReading.whiteEvalCp else evalBarReading.whiteEvalCp
        val keepMateText = current.evalText.startsWith("M") || current.evalText.startsWith("-M")
        return current.copy(
            evalText = if (keepMateText) current.evalText else formatEvaluation(barPlayerCp, null),
            evalSource = EvalSource.EVAL_BAR,
            evalBarWhitePercent = evalBarReading.whitePercent
        )
    }

    /**
     * Pure fallback to the latest Stockfish evaluation when the visual evaluation bar becomes
     * hidden or occluded mid-poll, without mutating `previousPlayerScoreCp`.
     */
    fun fallbackToStockfish(
        current: OverlayUiState,
        fen: String,
        analysis: EngineAnalysis
    ): OverlayUiState {
        val tokens = fen.trim().split(Regex("\\s+"))
        val whiteToMove = tokens.getOrNull(1) != "b"
        val playerIsWhite = !current.flipped
        val uciSign = if (whiteToMove == playerIsWhite) 1 else -1
        val sfPlayerCp = analysis.evalCp?.let { it * uciSign }
        val sfPlayerMate = analysis.mateIn?.let { it * uciSign }
        return current.copy(
            evalText = formatEvaluation(sfPlayerCp, sfPlayerMate),
            evalSource = EvalSource.STOCKFISH,
            evalBarWhitePercent = null
        )
    }

    companion object {
        const val DEFAULT_BLUNDER_DROP_CP = 150
        private const val MATE_SCORE_BASE_CP = 10_000

        /**
         * Format engine or eval-bar evaluation into compact `+X.XX` / `-X.XX` or `MX` / `-MX`.
         */
        fun formatEvaluation(evalCp: Int?, mateIn: Int?): String {
            if (mateIn != null) {
                return if (mateIn < 0) "-M${abs(mateIn)}" else "M$mateIn"
            }
            if (evalCp != null) {
                val pawns = evalCp / 100.0
                return String.format(Locale.US, "%+.2f", pawns)
            }
            return "+0.00"
        }

        fun formatMoveArrowText(uciMove: String?): String {
            if (uciMove == null || uciMove.length < 4) return "--"
            val from = uciMove.substring(0, 2)
            val to = uciMove.substring(2, 4)
            val promo = if (uciMove.length > 4) "=${uciMove.substring(4).uppercase(Locale.US)}" else ""
            return "$from\u2192$to$promo"
        }

        private fun toUnifiedCentipawns(evalCp: Int?, mateIn: Int?): Int? {
            if (mateIn != null) {
                return if (mateIn > 0) {
                    MATE_SCORE_BASE_CP - mateIn
                } else {
                    -MATE_SCORE_BASE_CP - mateIn
                }
            }
            return evalCp
        }
    }
}

/**
 * Draggable floating HUD bar displaying ON/OFF switch, compact evaluation (`+X.XX` / `MX`
 * with real-time Eval Bar or Stockfish indicator), auto-detected camp (`Blancs` / `Noirs`),
 * recalculated best move on every ply, blunder alert, and quick game reset control.
 */
@SuppressLint("ViewConstructor")
class FloatingOverlayView(
    context: Context,
    private val onToggleEnabled: (Boolean) -> Unit,
    private val onResetRequested: () -> Unit
) : LinearLayout(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val pillBackground = GradientDrawable().apply {
        cornerRadius = dp(20f)
        setColor(COLOR_BG_NORMAL)
        setStroke(dp(1.5f).roundToInt(), COLOR_BORDER_NORMAL)
    }

    private val btnOnOff: TextView
    private val tvEvalBadge: TextView
    private val tvDetailStatus: TextView
    private val btnReset: TextView

    private var isOverlayEnabledState: Boolean = true
    private var dragListener: ((dx: Int, dy: Int) -> Unit)? = null
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var isDragging = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = pillBackground
        val padH = dp(12f).roundToInt()
        val padV = dp(8f).roundToInt()
        setPadding(padH, padV, padH, padV)
        elevation = dp(8f)

        btnOnOff = TextView(context).apply {
            text = "ON"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12f)
                setColor(COLOR_BTN_ON)
            }
            setPadding(dp(10f).roundToInt(), dp(4f).roundToInt(), dp(10f).roundToInt(), dp(4f).roundToInt())
            setOnClickListener {
                isOverlayEnabledState = !isOverlayEnabledState
                applyToggleButtonStyle(isOverlayEnabledState)
                onToggleEnabled(isOverlayEnabledState)
            }
        }
        addView(btnOnOff)

        tvEvalBadge = TextView(context).apply {
            text = "+0.00"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10f).roundToInt(), 0, dp(8f).roundToInt(), 0)
        }
        addView(tvEvalBadge)

        tvDetailStatus = TextView(context).apply {
            text = "Auto • Prêt"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(COLOR_TEXT_SUBTLE)
            setPadding(0, 0, dp(10f).roundToInt(), 0)
        }
        addView(tvDetailStatus)

        btnReset = TextView(context).apply {
            text = "\u21BA"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12f)
                setColor(COLOR_BTN_NEUTRAL)
            }
            setPadding(dp(8f).roundToInt(), dp(2f).roundToInt(), dp(8f).roundToInt(), dp(2f).roundToInt())
            setOnClickListener {
                onResetRequested()
            }
        }
        addView(btnReset)
    }

    fun setOnDragDeltaListener(listener: (dx: Int, dy: Int) -> Unit) {
        dragListener = listener
    }

    fun renderState(state: OverlayUiState) {
        isOverlayEnabledState = state.overlayEnabled
        applyToggleButtonStyle(state.overlayEnabled)

        if (!state.overlayEnabled) {
            pillBackground.setColor(COLOR_BG_PAUSED)
            pillBackground.setStroke(dp(1.5f).roundToInt(), COLOR_BORDER_NORMAL)
            tvEvalBadge.text = "OFF"
            tvEvalBadge.setTextColor(COLOR_TEXT_SUBTLE)
            tvDetailStatus.text = "Overlay en pause"
            tvDetailStatus.setTextColor(COLOR_TEXT_SUBTLE)
            return
        }

        val campBadge = if (state.flipped) "N" else "B"
        val turnBadge = if (state.whiteToMove) "trait B" else "trait N"
        val sourceTag = if (state.evalSource == EvalSource.EVAL_BAR && state.evalBarWhitePercent != null) {
            "Barre ${state.evalBarWhitePercent}%"
        } else {
            "SF"
        }

        tvEvalBadge.text = state.evalText

        if (state.isRecalculating) {
            pillBackground.setColor(COLOR_BG_NORMAL)
            pillBackground.setStroke(dp(1.5f).roundToInt(), COLOR_BORDER_NORMAL)
            tvEvalBadge.setTextColor(Color.WHITE)
            tvDetailStatus.text = "[$campBadge|$turnBadge] Calcul 200ms..."
            tvDetailStatus.setTextColor(COLOR_TEXT_SUBTLE)
            return
        }

        val moveArrow = OverlayEvalTracker.formatMoveArrowText(state.bestMoveUci)
        val repSuffix = when {
            state.antiRepetitionApplied -> " \u2022 PV${state.selectedPvRank} anti-rép."
            state.repetitionWarning -> " \u2022 \u26A0 Répétition"
            else -> ""
        }

        if (state.blunderAlert) {
            pillBackground.setColor(COLOR_BG_BLUNDER)
            pillBackground.setStroke(dp(2f).roundToInt(), COLOR_ACCENT_BLUNDER)
            tvEvalBadge.setTextColor(COLOR_ACCENT_AMBER)
            tvDetailStatus.text = "GAFFE (-${state.dropCp}cp) \u2022 $moveArrow [$sourceTag]$repSuffix"
            tvDetailStatus.setTextColor(Color.WHITE)
        } else {
            pillBackground.setColor(COLOR_BG_NORMAL)
            pillBackground.setStroke(dp(1.5f).roundToInt(), COLOR_BORDER_NORMAL)
            tvEvalBadge.setTextColor(Color.WHITE)

            if (!state.bestMoveUci.isNullOrBlank()) {
                tvDetailStatus.text = "[$campBadge|$turnBadge] Coup: $moveArrow \u2022 $sourceTag$repSuffix"
                tvDetailStatus.setTextColor(
                    if (state.repetitionWarning) COLOR_ACCENT_AMBER else COLOR_ACCENT_GREEN_TEXT
                )
            } else {
                tvDetailStatus.text = "[$campBadge|$turnBadge] $sourceTag \u2022 P${state.depth}"
                tvDetailStatus.setTextColor(COLOR_TEXT_SUBTLE)
            }
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawX = ev.rawX
                lastRawY = ev.rawY
                isDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dist = hypot(ev.rawX - downRawX, ev.rawY - downRawY)
                if (dist > touchSlop) {
                    isDragging = true
                    return true
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                isDragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val totalDist = hypot(event.rawX - downRawX, event.rawY - downRawY)
                if (isDragging || totalDist > touchSlop) {
                    isDragging = true
                    val dx = (event.rawX - lastRawX).roundToInt()
                    val dy = (event.rawY - lastRawY).roundToInt()
                    if (dx != 0 || dy != 0) {
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                        dragListener?.invoke(dx, dy)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun applyToggleButtonStyle(enabled: Boolean) {
        btnOnOff.text = if (enabled) "ON" else "OFF"
        val bg = btnOnOff.background as? GradientDrawable
        bg?.setColor(if (enabled) COLOR_BTN_ON else COLOR_BTN_OFF)
    }

    private fun dp(value: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )
    }

    companion object {
        private val COLOR_BG_NORMAL = Color.parseColor("#E6161C28")
        private val COLOR_BG_PAUSED = Color.parseColor("#CC1F242D")
        private val COLOR_BG_BLUNDER = Color.parseColor("#F05E1420")
        private val COLOR_BORDER_NORMAL = Color.parseColor("#558ECAE6")
        private val COLOR_ACCENT_BLUNDER = Color.parseColor("#FF4D6D")
        private val COLOR_ACCENT_AMBER = Color.parseColor("#FFD166")
        private val COLOR_ACCENT_GREEN_TEXT = Color.parseColor("#80ED99")
        private val COLOR_TEXT_SUBTLE = Color.parseColor("#B8C1EC")
        private val COLOR_BTN_ON = Color.parseColor("#2D936C")
        private val COLOR_BTN_OFF = Color.parseColor("#5C677D")
        private val COLOR_BTN_NEUTRAL = Color.parseColor("#2B3A55")
    }
}

/**
 * Non-touch-blocking (`FLAG_NOT_TOUCHABLE`) board canvas overlay that draws
 * the best-move arrow directly over the calibrated 8x8 chessboard squares.
 * Uses electric-cyan (`#00E5FF`) / neon-magenta (`#FF00C8`) hues matched by `OverlayChromaFilter`
 * and hollow ring endpoints so piece silhouettes stay completely visible to vision & player.
 */
class BoardArrowCanvasView(context: Context) : View(context) {

    private var moveUci: String? = null
    private var isBlunderAlert: Boolean = false
    private var flipped: Boolean = false
    private var visibleOverlay: Boolean = true

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.parseColor("#4400E5FF")
    }

    private val shaftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 14f
    }

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val originRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val arrowHeadPath = Path()

    fun updateArrow(
        uciMove: String?,
        showArrow: Boolean,
        blunderAlert: Boolean,
        isFlipped: Boolean,
        overlayEnabled: Boolean
    ) {
        moveUci = if (showArrow) uciMove else null
        isBlunderAlert = blunderAlert
        flipped = isFlipped
        visibleOverlay = overlayEnabled
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!visibleOverlay) return

        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 16f || h < 16f) return

        canvas.drawRect(1.5f, 1.5f, w - 1.5f, h - 1.5f, borderPaint)

        val uci = moveUci
        if (uci == null || uci.length < 4) return

        val fromPt = squareCenter(uci.substring(0, 2), w, h, flipped) ?: return
        val toPt = squareCenter(uci.substring(2, 4), w, h, flipped) ?: return

        val arrowColor = if (isBlunderAlert) {
            Color.parseColor("#D0FF00C8")
        } else {
            Color.parseColor("#C800E5FF")
        }

        val cellSize = w / 8f
        shaftPaint.color = arrowColor
        shaftPaint.strokeWidth = (cellSize * 0.14f).coerceIn(7f, 20f)
        headPaint.color = arrowColor
        originRingPaint.color = arrowColor
        originRingPaint.strokeWidth = (cellSize * 0.065f).coerceIn(3.5f, 9f)

        val ringRadius = cellSize * 0.34f
        canvas.drawCircle(fromPt.first, fromPt.second, ringRadius, originRingPaint)
        canvas.drawCircle(toPt.first, toPt.second, ringRadius, originRingPaint)

        val dx = toPt.first - fromPt.first
        val dy = toPt.second - fromPt.second
        val dist = hypot(dx, dy)
        val angle = atan2(dy, dx)

        val startOffset = minOf(ringRadius, dist * 0.25f)
        val tipOffset = minOf(cellSize * 0.22f, dist * 0.22f)
        val shaftStartX = fromPt.first + cos(angle) * startOffset
        val shaftStartY = fromPt.second + sin(angle) * startOffset
        val tipX = toPt.first - cos(angle) * tipOffset
        val tipY = toPt.second - sin(angle) * tipOffset

        val headLength = (cellSize * 0.36f).coerceAtLeast(15f)
        val headWingAngle = 0.55f

        val shaftEndX = tipX - cos(angle) * (headLength * 0.65f)
        val shaftEndY = tipY - sin(angle) * (headLength * 0.65f)
        if (dist > startOffset + tipOffset + headLength * 0.4f) {
            canvas.drawLine(shaftStartX, shaftStartY, shaftEndX, shaftEndY, shaftPaint)
        }

        val leftX = tipX - headLength * cos(angle - headWingAngle)
        val leftY = tipY - headLength * sin(angle - headWingAngle)
        val rightX = tipX - headLength * cos(angle + headWingAngle)
        val rightY = tipY - headLength * sin(angle + headWingAngle)

        arrowHeadPath.reset()
        arrowHeadPath.moveTo(tipX, tipY)
        arrowHeadPath.lineTo(leftX, leftY)
        arrowHeadPath.lineTo(rightX, rightY)
        arrowHeadPath.close()
        canvas.drawPath(arrowHeadPath, headPaint)
    }

    private fun squareCenter(
        sq: String,
        boardW: Float,
        boardH: Float,
        isFlipped: Boolean
    ): Pair<Float, Float>? {
        if (sq.length != 2) return null
        val file = sq[0] - 'a'
        val rank = sq[1] - '1'
        if (file !in 0..7 || rank !in 0..7) return null

        val col = if (isFlipped) 7 - file else file
        val row = if (isFlipped) rank else 7 - rank

        val cx = (col + 0.5f) * (boardW / 8f)
        val cy = (row + 0.5f) * (boardH / 8f)
        return cx to cy
    }
}

/**
 * Non-touch-blocking (`FLAG_NOT_TOUCHABLE`) outline showing the calibrated `eval_bar_bbox` zone.
 */
class EvalBarGuideView(context: Context) : View(context) {
    private var visibleGuide: Boolean = true
    private var barDetected: Boolean = false

    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    fun updateStatus(overlayEnabled: Boolean, detected: Boolean) {
        visibleGuide = overlayEnabled
        barDetected = detected
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!visibleGuide) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 4f || h < 4f) return
        guidePaint.color = if (barDetected) {
            Color.parseColor("#6680ED99")
        } else {
            Color.parseColor("#33FFB703")
        }
        canvas.drawRect(1.5f, 1.5f, w - 1.5f, h - 1.5f, guidePaint)
    }
}

/**
 * Attaches, repositions, updates, and removes the floating HUD, board arrow canvas,
 * and `eval_bar_bbox` guide on Android's WindowManager (`TYPE_APPLICATION_OVERLAY`).
 */
class OverlayWindowController(
    context: Context,
    onToggleEnabled: (Boolean) -> Unit,
    onResetRequested: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val hudView = FloatingOverlayView(context, onToggleEnabled, onResetRequested)
    private val arrowView = BoardArrowCanvasView(context)
    private val evalGuideView = EvalBarGuideView(context)

    private var hudAttached = false
    private var arrowAttached = false
    private var evalGuideAttached = false

    private val overlayWindowType: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private val hudParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        overlayWindowType,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = 32
        y = 110
    }

    private val arrowParams = WindowManager.LayoutParams(
        256,
        256,
        overlayWindowType,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    private val evalGuideParams = WindowManager.LayoutParams(
        24,
        256,
        overlayWindowType,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    init {
        hudView.setOnDragDeltaListener { dx, dy ->
            if (hudAttached) {
                hudParams.x = (hudParams.x + dx).coerceAtLeast(0)
                hudParams.y = (hudParams.y + dy).coerceAtLeast(0)
                try {
                    windowManager.updateViewLayout(hudView, hudParams)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun show(calibration: BoardCalibration, evalBarBbox: EvalBarBbox? = null) {
        updateBoardCalibration(calibration)
        updateEvalBarCalibration(evalBarBbox)
        if (!arrowAttached) {
            windowManager.addView(arrowView, arrowParams)
            arrowAttached = true
        }
        if (!hudAttached) {
            windowManager.addView(hudView, hudParams)
            hudAttached = true
        }
    }

    fun updateBoardCalibration(calibration: BoardCalibration) {
        arrowParams.x = calibration.left
        arrowParams.y = calibration.top
        arrowParams.width = calibration.size
        arrowParams.height = calibration.size
        if (arrowAttached) {
            try {
                windowManager.updateViewLayout(arrowView, arrowParams)
            } catch (_: Exception) {
            }
        }
    }

    fun updateEvalBarCalibration(evalBarBbox: EvalBarBbox?) {
        if (evalBarBbox == null || !evalBarBbox.isValid) {
            if (evalGuideAttached) {
                try {
                    windowManager.removeView(evalGuideView)
                } catch (_: Exception) {
                }
                evalGuideAttached = false
            }
            return
        }

        evalGuideParams.x = evalBarBbox.left
        evalGuideParams.y = evalBarBbox.top
        evalGuideParams.width = evalBarBbox.width
        evalGuideParams.height = evalBarBbox.height

        if (!evalGuideAttached) {
            try {
                windowManager.addView(evalGuideView, evalGuideParams)
                evalGuideAttached = true
            } catch (_: Exception) {
            }
        } else {
            try {
                windowManager.updateViewLayout(evalGuideView, evalGuideParams)
            } catch (_: Exception) {
            }
        }
    }

    fun render(state: OverlayUiState) {
        hudView.renderState(state)
        arrowView.updateArrow(
            uciMove = state.bestMoveUci,
            showArrow = state.showArrow && !state.isRecalculating,
            blunderAlert = state.blunderAlert,
            isFlipped = state.flipped,
            overlayEnabled = state.overlayEnabled
        )
        evalGuideView.updateStatus(
            overlayEnabled = state.overlayEnabled,
            detected = state.evalSource == EvalSource.EVAL_BAR
        )
    }

    fun dismiss() {
        if (hudAttached) {
            try {
                windowManager.removeView(hudView)
            } catch (_: Exception) {
            }
            hudAttached = false
        }
        if (arrowAttached) {
            try {
                windowManager.removeView(arrowView)
            } catch (_: Exception) {
            }
            arrowAttached = false
        }
        if (evalGuideAttached) {
            try {
                windowManager.removeView(evalGuideView)
            } catch (_: Exception) {
            }
            evalGuideAttached = false
        }
    }
}

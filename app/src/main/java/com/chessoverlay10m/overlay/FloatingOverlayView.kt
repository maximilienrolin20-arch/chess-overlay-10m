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
import com.chessoverlay10m.vision.BoardCalibration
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
    val bestMoveUci: String? = null,
    val blunderAlert: Boolean = false,
    val dropCp: Int = 0,
    val showArrow: Boolean = false,
    val whiteToMove: Boolean = true,
    val depth: Int = 0,
    val flipped: Boolean = false
)

/**
 * Stateless formatting and stateful centipawn drop tracker (>= blunderDropCp).
 */
class OverlayEvalTracker(
    var blunderDropCp: Int = DEFAULT_BLUNDER_DROP_CP,
    var showArrowsAlways: Boolean = false
) {
    private var previousPlayerScoreCp: Int? = null

    fun reset() {
        previousPlayerScoreCp = null
    }

    fun evaluate(
        fen: String,
        analysis: EngineAnalysis,
        flipped: Boolean,
        overlayEnabled: Boolean
    ): OverlayUiState {
        val tokens = fen.trim().split(Regex("\\s+"))
        val whiteToMove = tokens.getOrNull(1) != "b"
        val playerIsWhite = !flipped
        val sign = if (whiteToMove == playerIsWhite) 1 else -1

        val playerCp = analysis.evalCp?.let { it * sign }
        val playerMate = analysis.mateIn?.let { it * sign }

        val formattedEval = formatEvaluation(playerCp, playerMate)
        val effectiveCp = toUnifiedCentipawns(playerCp, playerMate)

        var isBlunder = false
        var computedDrop = 0
        if (effectiveCp != null) {
            val prev = previousPlayerScoreCp
            if (prev != null) {
                computedDrop = (prev - effectiveCp).coerceAtLeast(0)
                if (computedDrop >= blunderDropCp) {
                    isBlunder = true
                }
            }
            previousPlayerScoreCp = effectiveCp
        }

        val shouldShowArrow = overlayEnabled &&
            !analysis.bestMove.isNullOrBlank() &&
            (showArrowsAlways || isBlunder)

        return OverlayUiState(
            overlayEnabled = overlayEnabled,
            evalText = formattedEval,
            bestMoveUci = analysis.bestMove,
            blunderAlert = overlayEnabled && isBlunder,
            dropCp = computedDrop,
            showArrow = shouldShowArrow,
            whiteToMove = whiteToMove,
            depth = analysis.depth,
            flipped = flipped
        )
    }

    companion object {
        const val DEFAULT_BLUNDER_DROP_CP = 150
        private const val MATE_SCORE_BASE_CP = 10_000

        /**
         * Format engine evaluation into compact `+X.XX` / `-X.XX` or `MX` / `-MX`.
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
 * Draggable floating HUD bar displaying ON/OFF switch, compact evaluation (`+X.XX` / `MX`),
 * best-move / blunder alert indicator, and quick game reset control.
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10f).roundToInt(), 0, dp(8f).roundToInt(), 0)
        }
        addView(tvEvalBadge)

        tvDetailStatus = TextView(context).apply {
            text = "Prêt • 10m"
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

        tvEvalBadge.text = state.evalText
        if (state.blunderAlert) {
            pillBackground.setColor(COLOR_BG_BLUNDER)
            pillBackground.setStroke(dp(2f).roundToInt(), COLOR_ACCENT_BLUNDER)
            tvEvalBadge.setTextColor(COLOR_ACCENT_AMBER)
            val moveArrow = OverlayEvalTracker.formatMoveArrowText(state.bestMoveUci)
            tvDetailStatus.text = "GAFFE (-${state.dropCp} cp) \u2022 $moveArrow"
            tvDetailStatus.setTextColor(Color.WHITE)
        } else {
            pillBackground.setColor(COLOR_BG_NORMAL)
            pillBackground.setStroke(dp(1.5f).roundToInt(), COLOR_BORDER_NORMAL)
            tvEvalBadge.setTextColor(Color.WHITE)

            if (state.showArrow && !state.bestMoveUci.isNullOrBlank()) {
                val moveArrow = OverlayEvalTracker.formatMoveArrowText(state.bestMoveUci)
                tvDetailStatus.text = "Meilleur: $moveArrow (P${state.depth})"
                tvDetailStatus.setTextColor(COLOR_ACCENT_GREEN_TEXT)
            } else {
                val sideLabel = if (state.whiteToMove) "Blancs" else "Noirs"
                tvDetailStatus.text = "Trait: $sideLabel \u2022 P${state.depth}"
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
 */
class BoardArrowCanvasView(context: Context) : View(context) {

    private var moveUci: String? = null
    private var isBlunderAlert: Boolean = false
    private var flipped: Boolean = false
    private var visibleOverlay: Boolean = true

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.parseColor("#444EA8DE")
    }

    private val shaftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 16f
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

        // Subtle frame border confirming calibrated board alignment
        canvas.drawRect(1.5f, 1.5f, w - 1.5f, h - 1.5f, borderPaint)

        val uci = moveUci
        if (uci == null || uci.length < 4) return

        val fromPt = squareCenter(uci.substring(0, 2), w, h, flipped) ?: return
        val toPt = squareCenter(uci.substring(2, 4), w, h, flipped) ?: return

        val arrowColor = if (isBlunderAlert) {
            Color.parseColor("#D9FF4D6D")
        } else {
            Color.parseColor("#CC38B000")
        }

        val cellSize = w / 8f
        shaftPaint.color = arrowColor
        shaftPaint.strokeWidth = (cellSize * 0.16f).coerceIn(8f, 24f)
        headPaint.color = arrowColor
        originRingPaint.color = arrowColor
        originRingPaint.strokeWidth = (cellSize * 0.07f).coerceIn(4f, 10f)

        canvas.drawCircle(fromPt.first, fromPt.second, cellSize * 0.22f, originRingPaint)

        val angle = atan2(toPt.second - fromPt.second, toPt.first - fromPt.first)
        val headLength = (cellSize * 0.42f).coerceAtLeast(18f)
        val headWingAngle = 0.55f

        val shaftEndX = toPt.first - cos(angle) * (headLength * 0.65f)
        val shaftEndY = toPt.second - sin(angle) * (headLength * 0.65f)
        canvas.drawLine(fromPt.first, fromPt.second, shaftEndX, shaftEndY, shaftPaint)

        val leftX = toPt.first - headLength * cos(angle - headWingAngle)
        val leftY = toPt.second - headLength * sin(angle - headWingAngle)
        val rightX = toPt.first - headLength * cos(angle + headWingAngle)
        val rightY = toPt.second - headLength * sin(angle + headWingAngle)

        arrowHeadPath.reset()
        arrowHeadPath.moveTo(toPt.first, toPt.second)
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
 * Attaches, repositions, updates, and removes the floating HUD and board arrow canvas
 * on Android's WindowManager (`TYPE_APPLICATION_OVERLAY`).
 */
class OverlayWindowController(
    context: Context,
    onToggleEnabled: (Boolean) -> Unit,
    onResetRequested: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val hudView = FloatingOverlayView(context, onToggleEnabled, onResetRequested)
    private val arrowView = BoardArrowCanvasView(context)

    private var hudAttached = false
    private var arrowAttached = false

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

    fun show(calibration: BoardCalibration) {
        updateBoardCalibration(calibration)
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

    fun render(state: OverlayUiState) {
        hudView.renderState(state)
        arrowView.updateArrow(
            uciMove = state.bestMoveUci,
            showArrow = state.showArrow,
            blunderAlert = state.blunderAlert,
            isFlipped = state.flipped,
            overlayEnabled = state.overlayEnabled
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
    }
}

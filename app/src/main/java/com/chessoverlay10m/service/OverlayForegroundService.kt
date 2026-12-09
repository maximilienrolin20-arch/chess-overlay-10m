package com.chessoverlay10m.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.chessoverlay10m.R
import com.chessoverlay10m.engine.EngineAnalysis
import com.chessoverlay10m.engine.UciEngineClient
import com.chessoverlay10m.overlay.OverlayEvalTracker
import com.chessoverlay10m.overlay.OverlayUiState
import com.chessoverlay10m.overlay.OverlayWindowController
import com.chessoverlay10m.ui.MainActivity
import com.chessoverlay10m.ui.OverlayConfigSnapshot
import com.chessoverlay10m.ui.OverlaySettings
import com.chessoverlay10m.vision.BoardCalibration
import com.chessoverlay10m.vision.BoardTracker
import com.chessoverlay10m.vision.ChessPosition
import com.chessoverlay10m.vision.EvalBarBbox
import com.chessoverlay10m.vision.EvalBarReader
import com.chessoverlay10m.vision.EvalBarReading
import com.chessoverlay10m.vision.EvalSource
import com.chessoverlay10m.vision.PieceClassifier
import com.chessoverlay10m.vision.PieceClassifierFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service coordinating MediaProjection screen capture, differential BoardTracker,
 * local ARM64 Stockfish UCI evaluation, and FloatingOverlayView updates.
 */
class OverlayForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var overlaySettings: OverlaySettings

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var pieceClassifier: PieceClassifier? = null
    private var boardTracker: BoardTracker? = null
    private var uciClient: UciEngineClient? = null
    private var overlayController: OverlayWindowController? = null
    private val evalTracker = OverlayEvalTracker()
    private val evalBarReader = EvalBarReader()

    private var captureLoopJob: Job? = null
    private var overlayEnabled: Boolean = true
    private var lastAnalyzedFen: String? = null
    private var lastAnalysis: EngineAnalysis? = null
    private var currentUiState: OverlayUiState = OverlayUiState()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCaptureAndService()
        }
    }

    override fun onCreate() {
        super.onCreate()
        overlaySettings = OverlaySettings(this)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_CAPTURE -> {
                stopCaptureAndService()
                return START_NOT_STICKY
            }
            ACTION_START_CAPTURE -> {
                promoteToForeground()

                if (!Settings.canDrawOverlays(this)) {
                    stopCaptureAndService()
                    return START_NOT_STICKY
                }

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = IntentCompat.getParcelableExtra(
                    intent,
                    EXTRA_RESULT_DATA,
                    Intent::class.java
                )
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopCaptureAndService()
                    return START_NOT_STICKY
                }

                startSession(resultCode, resultData)
                return START_NOT_STICKY
            }
            else -> {
                stopCaptureAndService()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        releaseSessionResources()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = buildForegroundNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun startSession(resultCode: Int, resultData: Intent) {
        releaseSessionResources()

        val cfg = overlaySettings.snapshot()
        evalTracker.blunderDropCp = cfg.blunderDropCp
        evalTracker.showArrowsAlways = cfg.showArrowsAlways
        evalTracker.reset()

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            stopCaptureAndService()
            return
        }
        projection.registerCallback(projectionCallback, mainHandler)
        mediaProjection = projection

        val (screenW, screenH, densityDpi) = queryScreenDimensions()
        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "ChessOverlay10mCapture",
            screenW,
            screenH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )

        val classifier = PieceClassifierFactory.create(this)
        pieceClassifier = classifier
        boardTracker = BoardTracker(
            classifier = classifier,
            squareDiffThreshold = 8.5f,
            stabilityPolls = 2,
            minConfidence = 0.65f,
            initialFen = ChessPosition.STARTING_FEN
        )

        val stockfishBin = UciEngineClient.resolveStockfishExecutable(this)
        uciClient = UciEngineClient(
            executableFile = stockfishBin,
            threads = 1,
            hashMb = 32,
            multiPv = 2,
            limitStrength = true,
            elo = cfg.elo,
            defaultMovetimeMs = cfg.movetimeMs
        )

        val initialCalibration = BoardCalibration.fromScreenPercentages(
            screenWidth = screenW,
            screenHeight = screenH,
            topPercent = cfg.boardTopPercent,
            sideMarginPercent = cfg.boardMarginPercent,
            flipped = cfg.flipped,
            autoDetectSide = cfg.autoDetectSide
        )
        val initialEvalBarBbox = cfg.resolveEvalBarBbox(screenW, screenH)
        currentUiState = OverlayUiState(
            overlayEnabled = overlayEnabled,
            evalText = "+0.00",
            flipped = cfg.flipped,
            whiteToMove = true
        )

        val controller = OverlayWindowController(
            context = this,
            onToggleEnabled = { enabled ->
                overlayEnabled = enabled
                currentUiState = if (lastAnalysis != null && enabled) {
                    currentUiState.copy(
                        overlayEnabled = true,
                        showArrow = !currentUiState.bestMoveUci.isNullOrBlank() &&
                            (overlaySettings.showArrowsAlways || currentUiState.blunderAlert)
                    )
                } else {
                    currentUiState.copy(
                        overlayEnabled = enabled,
                        showArrow = false,
                        blunderAlert = false
                    )
                }
                overlayController?.render(currentUiState)
            },
            onResetRequested = {
                resetTrackedGame()
            }
        )
        controller.show(initialCalibration, initialEvalBarBbox)
        controller.render(currentUiState)
        overlayController = controller

        isRunningFlag = true
        captureLoopJob = serviceScope.launch {
            runCapturePipelineLoop(screenW, screenH)
        }
    }

    private fun resetTrackedGame() {
        boardTracker?.resetGame(ChessPosition.STARTING_FEN)
        evalTracker.reset()
        lastAnalyzedFen = null
        lastAnalysis = null
        serviceScope.launch(Dispatchers.IO) {
            runCatching { uciClient?.newGame() }
        }
        val trackedFlipped = boardTracker?.isFlipped ?: overlaySettings.flipped
        currentUiState = OverlayUiState(
            overlayEnabled = overlayEnabled,
            evalText = "+0.00",
            flipped = trackedFlipped,
            whiteToMove = true
        )
        overlayController?.render(currentUiState)
    }

    /**
     * Main per-poll pipeline:
     * capture -> stability gate -> automatic camp detection -> per-square MAE diff -> FEN
     * -> Stockfish `go movetime` relaunched on EVERY validated half-move -> overlay refresh,
     * plus a real-time `eval_bar_bbox` reading on every poll (Stockfish fallback when hidden).
     */
    private suspend fun runCapturePipelineLoop(screenW: Int, screenH: Int) {
        var lastEvalBarBbox: EvalBarBbox? = null
        var evalBarCalibrationApplied = false

        while (serviceScope.isActive) {
            val cfg = overlaySettings.snapshot()
            evalTracker.blunderDropCp = cfg.blunderDropCp
            evalTracker.showArrowsAlways = cfg.showArrowsAlways

            val calibration = BoardCalibration.fromScreenPercentages(
                screenWidth = screenW,
                screenHeight = screenH,
                topPercent = cfg.boardTopPercent,
                sideMarginPercent = cfg.boardMarginPercent,
                flipped = cfg.flipped,
                autoDetectSide = cfg.autoDetectSide
            )
            overlayController?.updateBoardCalibration(calibration)

            val evalBarBbox = cfg.resolveEvalBarBbox(screenW, screenH)
            if (!evalBarCalibrationApplied || evalBarBbox != lastEvalBarBbox) {
                overlayController?.updateEvalBarCalibration(evalBarBbox)
                lastEvalBarBbox = evalBarBbox
                evalBarCalibrationApplied = true
            }

            if (overlayEnabled) {
                val frameBitmap = acquireFrameBitmap()
                if (frameBitmap != null) {
                    try {
                        processCapturedFrame(frameBitmap, calibration, evalBarBbox, cfg)
                    } finally {
                        frameBitmap.recycle()
                    }
                }
            }

            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun processCapturedFrame(
        frameBitmap: Bitmap,
        calibration: BoardCalibration,
        evalBarBbox: EvalBarBbox?,
        cfg: OverlayConfigSnapshot
    ) {
        val tracker = boardTracker ?: return

        val (snapshot, barReading) = withContext(Dispatchers.Default) {
            val trackingSnapshot = tracker.processFrame(frameBitmap, calibration)
            val reading = if (evalBarBbox != null) {
                evalBarReader.readFromBitmap(frameBitmap, evalBarBbox)
            } else {
                EvalBarReading.NOT_DETECTED
            }
            trackingSnapshot to reading
        }

        // 1. Automatic camp detection: persist detected orientation (pieces at bottom = user)
        if (cfg.autoDetectSide && snapshot.stableFrame &&
            snapshot.detectedFlipped != overlaySettings.flipped
        ) {
            overlaySettings.flipped = snapshot.detectedFlipped
        }

        // Reset move/FEN anti-repetition history and Stockfish hash when a new game starts on screen
        if (snapshot.newGameDetected) {
            evalTracker.reset()
            lastAnalyzedFen = null
            lastAnalysis = null
            withContext(Dispatchers.IO) {
                runCatching { uciClient?.newGame() }
            }
        }

        val needsAnalysis = snapshot.stableFrame &&
            (snapshot.positionChanged || snapshot.fen != lastAnalyzedFen)

        if (needsAnalysis) {
            // 2. Every validated White or Black move: clear previous recommendation immediately,
            //    send `position fen ...` and `go movetime 200` to Stockfish, and update HUD/arrow.
            currentUiState = currentUiState.copy(
                isRecalculating = true,
                bestMoveUci = null,
                antiRepetitionApplied = false,
                repetitionWarning = false,
                avoidedMoveUci = null,
                showArrow = false,
                blunderAlert = false,
                flipped = snapshot.detectedFlipped,
                whiteToMove = snapshot.whiteToMove
            )
            overlayController?.render(currentUiState)

            val engine = uciClient
            val analysis = withContext(Dispatchers.IO) {
                runCatching {
                    engine?.analyze(snapshot.fen, cfg.movetimeMs)
                }.getOrNull()
            } ?: EngineAnalysis(
                bestMove = null,
                ponder = null,
                evalCp = null,
                mateIn = null,
                depth = 0
            )

            lastAnalyzedFen = snapshot.fen
            lastAnalysis = analysis

            // 3. Evaluate with eval_bar_bbox (Stockfish fallback) + MultiPV anti-repetition history
            currentUiState = evalTracker.evaluate(
                fen = snapshot.fen,
                analysis = analysis,
                flipped = snapshot.detectedFlipped,
                overlayEnabled = overlayEnabled,
                evalBarReading = barReading,
                playedMoveUci = snapshot.lastPlayedMoveUci
            )
            overlayController?.render(currentUiState)
            return
        }

        // 3b. No new move: keep the eval bar value updated in real time (bar animations settle
        //     a few hundred ms after the move) without discarding the computed best move.
        if (barReading.detected) {
            if (currentUiState.evalSource != EvalSource.EVAL_BAR ||
                currentUiState.evalBarWhitePercent != barReading.whitePercent
            ) {
                currentUiState = evalTracker.refreshWithLiveEvalBar(currentUiState, barReading)
                overlayController?.render(currentUiState)
            }
        } else if (currentUiState.evalSource == EvalSource.EVAL_BAR) {
            // Bar disappeared / got masked: fall back cleanly to the last Stockfish evaluation.
            val latest = lastAnalysis
            val fen = lastAnalyzedFen
            currentUiState = if (latest != null && fen != null) {
                evalTracker.fallbackToStockfish(currentUiState, fen, latest)
            } else {
                currentUiState.copy(
                    evalSource = EvalSource.STOCKFISH,
                    evalBarWhitePercent = null
                )
            }
            overlayController?.render(currentUiState)
        }
    }

    private fun acquireFrameBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image: Image = try {
            reader.acquireLatestImage() ?: return null
        } catch (_: Exception) {
            return null
        }

        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0 || pixelStride <= 0) {
                return null
            }

            val rowPaddingBytes = rowStride - pixelStride * width
            val paddedWidth = width + (rowPaddingBytes / pixelStride).coerceAtLeast(0)

            buffer.rewind()
            val paddedBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            paddedBitmap.copyPixelsFromBuffer(buffer)

            if (paddedWidth == width) {
                paddedBitmap
            } else {
                val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
                paddedBitmap.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun queryScreenDimensions(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val densityDpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(256), bounds.height().coerceAtLeast(256), densityDpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels.coerceAtLeast(256), dm.heightPixels.coerceAtLeast(256), dm.densityDpi)
        }
    }

    private fun stopCaptureAndService() {
        releaseSessionResources()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseSessionResources() {
        isRunningFlag = false
        captureLoopJob?.cancel()
        captureLoopJob = null

        overlayController?.dismiss()
        overlayController = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            try {
                proj.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                proj.stop()
            } catch (_: Exception) {
            }
        }

        val engine = uciClient
        uciClient = null
        if (engine != null) {
            Thread({
                runCatching { engine.close() }
            }, "stockfish-uci-shutdown").start()
        }

        runCatching { pieceClassifier?.close() }
        pieceClassifier = null
        boardTracker = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            1,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, OverlayForegroundService::class.java).apply {
            action = ACTION_STOP_CAPTURE
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_chess_knight)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_body))
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(0, getString(R.string.notif_action_stop), stopPending)
            .build()
    }

    companion object {
        const val ACTION_START_CAPTURE = "com.chessoverlay10m.action.START_CAPTURE"
        const val ACTION_STOP_CAPTURE = "com.chessoverlay10m.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "chess_overlay_10m_channel"
        private const val NOTIFICATION_ID = 1010
        private const val POLL_INTERVAL_MS = 250L

        @Volatile
        var isRunningFlag: Boolean = false
            private set
    }
}

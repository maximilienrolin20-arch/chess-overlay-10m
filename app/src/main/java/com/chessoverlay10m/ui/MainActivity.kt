package com.chessoverlay10m.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.chessoverlay10m.R
import com.chessoverlay10m.engine.UciEngineClient
import com.chessoverlay10m.service.OverlayForegroundService
import com.chessoverlay10m.vision.PieceClassifierFactory
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Home activity handling SYSTEM_ALERT_WINDOW permission, MediaProjection authorization,
 * automatic camp detection & board calibration, `eval_bar_bbox` calibration, and
 * OverlayForegroundService lifecycle.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var settings: OverlaySettings

    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvEngineStatus: TextView
    private lateinit var tvClassifierStatus: TextView
    private lateinit var tvDetectedSide: TextView
    private lateinit var tvBoardTopLabel: TextView
    private lateinit var tvBoardMarginLabel: TextView
    private lateinit var tvEloLabel: TextView
    private lateinit var tvBlunderLabel: TextView
    private lateinit var tvEvalBarBboxSpec: TextView
    private lateinit var tvEvalBarLeftLabel: TextView
    private lateinit var tvEvalBarTopLabel: TextView
    private lateinit var tvEvalBarWidthLabel: TextView
    private lateinit var tvEvalBarHeightLabel: TextView
    private lateinit var tvServiceHint: TextView

    private lateinit var switchAutoDetectSide: MaterialSwitch
    private lateinit var switchFlipped: MaterialSwitch
    private lateinit var switchEvalBarEnabled: MaterialSwitch
    private lateinit var seekEvalBarLeft: SeekBar
    private lateinit var seekEvalBarTop: SeekBar
    private lateinit var seekEvalBarWidth: SeekBar
    private lateinit var seekEvalBarHeight: SeekBar

    private lateinit var btnGrantOverlay: Button
    private lateinit var btnStartService: Button
    private lateinit var btnStopService: Button

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshDiagnosticsUi()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Foreground service works regardless; notification visibility is enhanced when granted
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(this, OverlayForegroundService::class.java).apply {
                action = OverlayForegroundService.ACTION_START_CAPTURE
                putExtra(OverlayForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayForegroundService.EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(
                this,
                "Overlay 10m démarré (camp auto + recalcul par coup + barre d'éval).",
                Toast.LENGTH_SHORT
            ).show()
            refreshDiagnosticsUi()
        } else {
            Toast.makeText(
                this,
                "Capture d'écran refusée.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        settings = OverlaySettings(this)
        bindViews()
        requestNotificationPermissionIfNeeded()
        refreshDiagnosticsUi()
    }

    override fun onResume() {
        super.onResume()
        syncSideControlsFromSettings()
        refreshDiagnosticsUi()
    }

    private fun bindViews() {
        tvOverlayStatus = findViewById(R.id.tvOverlayPermissionStatus)
        tvEngineStatus = findViewById(R.id.tvEngineStatus)
        tvClassifierStatus = findViewById(R.id.tvClassifierStatus)
        tvDetectedSide = findViewById(R.id.tvDetectedSide)
        tvBoardTopLabel = findViewById(R.id.tvBoardTopLabel)
        tvBoardMarginLabel = findViewById(R.id.tvBoardMarginLabel)
        tvEloLabel = findViewById(R.id.tvEloLabel)
        tvBlunderLabel = findViewById(R.id.tvBlunderLabel)
        tvEvalBarBboxSpec = findViewById(R.id.tvEvalBarBboxSpec)
        tvEvalBarLeftLabel = findViewById(R.id.tvEvalBarLeftLabel)
        tvEvalBarTopLabel = findViewById(R.id.tvEvalBarTopLabel)
        tvEvalBarWidthLabel = findViewById(R.id.tvEvalBarWidthLabel)
        tvEvalBarHeightLabel = findViewById(R.id.tvEvalBarHeightLabel)
        tvServiceHint = findViewById(R.id.tvServiceHint)

        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        btnStartService = findViewById(R.id.btnStartService)
        btnStopService = findViewById(R.id.btnStopService)

        switchAutoDetectSide = findViewById(R.id.switchAutoDetectSide)
        switchFlipped = findViewById(R.id.switchFlipped)
        val switchArrowsAlways = findViewById<MaterialSwitch>(R.id.switchShowArrowsAlways)
        val seekBoardTop = findViewById<SeekBar>(R.id.seekBoardTopPercent)
        val seekBoardMargin = findViewById<SeekBar>(R.id.seekBoardMarginPercent)
        val seekElo = findViewById<SeekBar>(R.id.seekElo)
        val seekBlunder = findViewById<SeekBar>(R.id.seekBlunderCp)

        switchEvalBarEnabled = findViewById(R.id.switchEvalBarEnabled)
        seekEvalBarLeft = findViewById(R.id.seekEvalBarLeft)
        seekEvalBarTop = findViewById(R.id.seekEvalBarTop)
        seekEvalBarWidth = findViewById(R.id.seekEvalBarWidth)
        seekEvalBarHeight = findViewById(R.id.seekEvalBarHeight)

        syncSideControlsFromSettings()
        switchAutoDetectSide.setOnCheckedChangeListener { _, isChecked ->
            settings.autoDetectSide = isChecked
            switchFlipped.isEnabled = !isChecked
            updateDetectedSideLabel()
        }

        switchFlipped.setOnCheckedChangeListener { _, isChecked ->
            if (!settings.autoDetectSide) {
                settings.flipped = isChecked
                updateDetectedSideLabel()
            }
        }

        switchArrowsAlways.isChecked = settings.showArrowsAlways
        switchArrowsAlways.setOnCheckedChangeListener { _, isChecked ->
            settings.showArrowsAlways = isChecked
        }

        seekBoardTop.progress = settings.boardTopPercent
        updateTopLabel(settings.boardTopPercent)
        seekBoardTop.setOnSeekBarChangeListener(SimpleSeekListener { progress ->
            settings.boardTopPercent = progress
            updateTopLabel(progress)
        })

        seekBoardMargin.progress = settings.boardMarginPercent
        updateMarginLabel(settings.boardMarginPercent)
        seekBoardMargin.setOnSeekBarChangeListener(SimpleSeekListener { progress ->
            settings.boardMarginPercent = progress
            updateMarginLabel(progress)
        })

        val initialEloOffset = (settings.elo - MIN_UCI_ELO).coerceIn(0, 1530)
        seekElo.progress = initialEloOffset
        updateEloLabel(settings.elo)
        seekElo.setOnSeekBarChangeListener(SimpleSeekListener { progress ->
            val elo = MIN_UCI_ELO + progress
            settings.elo = elo
            updateEloLabel(elo)
        })

        val initialBlunderOffset = (settings.blunderDropCp - MIN_BLUNDER_CP).coerceIn(0, 250)
        seekBlunder.progress = initialBlunderOffset
        updateBlunderLabel(settings.blunderDropCp)
        seekBlunder.setOnSeekBarChangeListener(SimpleSeekListener { progress ->
            val dropCp = MIN_BLUNDER_CP + progress
            settings.blunderDropCp = dropCp
            updateBlunderLabel(dropCp)
        })

        // Evaluation bar (eval_bar_bbox) controls
        switchEvalBarEnabled.isChecked = settings.evalBarEnabled
        seekEvalBarLeft.progress = settings.evalBarLeftPercent.coerceIn(0, 96)
        seekEvalBarTop.progress = settings.evalBarTopPercent.coerceIn(0, 85)
        seekEvalBarWidth.progress = (settings.evalBarWidthPercent - MIN_EVAL_BAR_WIDTH_PCT).coerceIn(0, 94)
        seekEvalBarHeight.progress = (settings.evalBarHeightPercent - MIN_EVAL_BAR_HEIGHT_PCT).coerceIn(0, 88)
        refreshEvalBarLabels()

        switchEvalBarEnabled.setOnCheckedChangeListener { _, isChecked ->
            settings.evalBarEnabled = isChecked
            refreshEvalBarLabels()
        }

        seekEvalBarLeft.setOnSeekBarChangeListener(SimpleSeekListener { progress ->
            settings.evalBarLeftPercent = progress
            refreshEvalBarLabels()
        })

        seekEvalBarTop.setOnSeekBarChangeListener(SimpleSeekListener { progress ->
            settings.evalBarTopPercent = progress
            refreshEvalBarLabels()
        })

        seekEvalBarWidth.setOnSeekBarChangeListener(SimpleSeekListener { progress ->
            settings.evalBarWidthPercent = MIN_EVAL_BAR_WIDTH_PCT + progress
            refreshEvalBarLabels()
        })

        seekEvalBarHeight.setOnSeekBarChangeListener(SimpleSeekListener { progress ->
            settings.evalBarHeightPercent = MIN_EVAL_BAR_HEIGHT_PCT + progress
            refreshEvalBarLabels()
        })

        btnGrantOverlay.setOnClickListener {
            openOverlayPermissionSettings()
        }

        btnStartService.setOnClickListener {
            handleStartCaptureClicked()
        }

        btnStopService.setOnClickListener {
            val stopIntent = Intent(this, OverlayForegroundService::class.java).apply {
                action = OverlayForegroundService.ACTION_STOP_CAPTURE
            }
            startService(stopIntent)
            Toast.makeText(this, "Overlay arrêté.", Toast.LENGTH_SHORT).show()
            refreshDiagnosticsUi()
        }
    }

    private fun syncSideControlsFromSettings() {
        if (!::switchAutoDetectSide.isInitialized) return
        val auto = settings.autoDetectSide
        switchAutoDetectSide.isChecked = auto
        switchFlipped.isChecked = settings.flipped
        switchFlipped.isEnabled = !auto
        updateDetectedSideLabel()
    }

    private fun updateDetectedSideLabel() {
        val sideName = if (settings.flipped) "Noirs (flipped = true)" else "Blancs (flipped = false)"
        tvDetectedSide.text = if (settings.autoDetectSide) {
            "Mode auto actif (rangées 1-2 vs 7-8) • Dernier camp détecté : $sideName"
        } else {
            "Mode manuel actif • Camp sélectionné : $sideName"
        }
    }

    private fun refreshEvalBarLabels() {
        val enabled = settings.evalBarEnabled
        seekEvalBarLeft.isEnabled = enabled
        seekEvalBarTop.isEnabled = enabled
        seekEvalBarWidth.isEnabled = enabled
        seekEvalBarHeight.isEnabled = enabled

        val l = settings.evalBarLeftPercent
        val t = settings.evalBarTopPercent
        val w = settings.evalBarWidthPercent
        val h = settings.evalBarHeightPercent

        tvEvalBarBboxSpec.text = if (enabled) {
            "eval_bar_bbox = \"${settings.evalBarBbox}\" (gauche $l%, haut $t%, larg. $w%, haut. $h%)"
        } else {
            "eval_bar_bbox : Désactivée (repli direct sur l'évaluation Stockfish)"
        }
        tvEvalBarLeftLabel.text = "Position horizontale (gauche) : $l% de la largeur"
        tvEvalBarTopLabel.text = "Position verticale (haut) : $t% de la hauteur"
        tvEvalBarWidthLabel.text = "Largeur de la barre : $w% de la largeur"
        tvEvalBarHeightLabel.text = "Hauteur de la barre : $h% de la hauteur"
    }

    private fun handleStartCaptureClicked() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Veuillez d'abord accorder la permission de superposition.",
                Toast.LENGTH_LONG
            ).show()
            openOverlayPermissionSettings()
            return
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayPermissionLauncher.launch(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun refreshDiagnosticsUi() {
        val canOverlay = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = if (canOverlay) {
            "Superposition (SYSTEM_ALERT_WINDOW) : Accordée"
        } else {
            "Superposition (SYSTEM_ALERT_WINDOW) : Requise"
        }
        tvOverlayStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (canOverlay) R.color.accent_green else R.color.accent_amber
            )
        )
        btnGrantOverlay.isEnabled = !canOverlay

        val stockfishReady = UciEngineClient.isBinaryAvailable(this)
        tvEngineStatus.text = if (stockfishReady) {
            "Stockfish ARM64 (libstockfish.so) : Prêt • go movetime 200 ms à chaque demi-coup"
        } else {
            "Stockfish ARM64 : Absent (placez libstockfish.so dans jniLibs/arm64-v8a/)"
        }

        val hasTflite = PieceClassifierFactory.hasBundledTfliteModel(this)
        tvClassifierStatus.text = if (hasTflite) {
            "Vision : TflitePieceClassifier (assets/piece_classifier.tflite) + camp auto"
        } else {
            "Vision : HeuristicPieceClassifier + détection auto du camp & barre d'éval"
        }

        tvServiceHint.text = if (OverlayForegroundService.isRunningFlag) {
            "Statut : OverlayForegroundService actif (camp auto + recalcul par coup + barre d'éval)."
        } else {
            "Astuce : Alignez l'échiquier et (optionnel) la zone eval_bar_bbox sur la barre d'évaluation."
        }
    }

    private fun updateTopLabel(percent: Int) {
        tvBoardTopLabel.text = "Position verticale du plateau : $percent% de la hauteur d'écran"
    }

    private fun updateMarginLabel(percent: Int) {
        tvBoardMarginLabel.text = "Marge latérale du plateau : $percent%"
    }

    private fun updateEloLabel(elo: Int) {
        tvEloLabel.text = "Force d'entraînement Stockfish (UCI_Elo) : $elo Elo"
    }

    private fun updateBlunderLabel(dropCp: Int) {
        tvBlunderLabel.text = "Seuil d'alerte de gaffe (blunderDropCp) : $dropCp cp"
    }

    private class SimpleSeekListener(
        private val onChanged: (Int) -> Unit
    ) : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) {
                onChanged(progress)
            }
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    companion object {
        private const val MIN_UCI_ELO = 1320
        private const val MIN_BLUNDER_CP = 50
        private const val MIN_EVAL_BAR_WIDTH_PCT = 1
        private const val MIN_EVAL_BAR_HEIGHT_PCT = 2
    }
}

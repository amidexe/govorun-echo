package com.govorun.echo.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import com.govorun.echo.AppEntry
import com.govorun.echo.AppSettings
import com.govorun.echo.CapturePurpose
import com.govorun.echo.R
import com.govorun.echo.record.*

/** A real recording card for shortcuts and keyguard; never an invisible microphone bootstrap. */
class TileRecordingActivity : ComponentActivity() {
    private var fromTile by mutableStateOf(false)
    private var closing by mutableStateOf(false)
    private var session by mutableStateOf<CaptureSession?>(null)
    private var fromLockedTile = false
    private var waitingForShadeMicrophone by mutableStateOf(false)
    private val requestMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (waitingForShadeMicrophone && !granted) return@registerForActivityResult
        waitingForShadeMicrophone = false
        openSession(false)
        if (window.decorView.hasWindowFocus()) beginFocusedSession()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fromLockedTile = intent.getBooleanExtra(AppEntry.TILE_RECORDING_EXTRA, false) &&
            getSystemService(KeyguardManager::class.java).isKeyguardLocked
        prepareCaptureTransition()
        setShowWhenLocked(intent.getBooleanExtra(AppEntry.TILE_RECORDING_EXTRA, false))
        val canAskForMicrophone = intent.getBooleanExtra(AppEntry.WIDGET_RECORDING_EXTRA, false) ||
            (!intent.getBooleanExtra(AppEntry.TILE_RECORDING_EXTRA, false) &&
                CapturePurpose.of(intent.getStringExtra(CapturePurpose.FIELD)) == CapturePurpose.COMMAND)
        val needsMicrophone = canAskForMicrophone &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        val fromLockedShade = intent.getBooleanExtra(AppEntry.LOCKED_SHADE_RECORDING_EXTRA, false)
        waitingForShadeMicrophone = fromLockedShade &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        if (!waitingForShadeMicrophone) {
            if (savedInstanceState == null && needsMicrophone) {
                requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            } else if (fromLockedShade || savedInstanceState?.getBoolean("awaitingMicrophone") != true) {
                openSession(savedInstanceState?.getBoolean("attempted") ?: false, savedInstanceState?.getString("replacement_request"))
            }
        }
        setContent {
            EchoTheme(AppSettings.themeMode(this), AppSettings.dynamicColors(this), updateSystemBars = false) {
                val state by RecordingBus.state.collectAsState()
                val stopping by RecordingBus.stopping.collectAsState()
                val pausedAt by RecordingBus.pausedAt.collectAsState()
                if (waitingForShadeMicrophone) {
                    CaptureStage(
                        label = stringResource(R.string.onb_perm_mic),
                        detail = stringResource(R.string.action_allow),
                        onClose = ::finishAndRemoveTask,
                        animateEntrance = false,
                        showBackdrop = false,
                        fromLockedTile = fromLockedTile,
                        onRequestMicrophone = { requestMicrophone.launch(Manifest.permission.RECORD_AUDIO) },
                    )
                }
                session?.let { capture ->
                    val captureState = if (capture.attempted && capture.replacementRequest == null) state else RecordingState.Starting
                    TileRecordingCard(captureState, stopping, capture.failed,
                        capture::stop, ::finishAndRemoveTask, capture.result, closeRequested = closing, systemTransition = fromTile,
                        purpose = capture.purpose, onOpenNote = { openCaptureNote(it) },
                        fromLockedTile = fromLockedTile, paused = pausedAt != null, onContinue = capture::resume)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val requested = CapturePurpose.of(intent.getStringExtra(CapturePurpose.FIELD))
        if (session != null && (session?.purpose != requested || session?.failed == true ||
            (canReplacePause(requested) && RecordingBus.pausedNote() != null) ||
            canStartTileCapture(RecordingBus.state.value, RecordingBus.stopping.value))) {
            session?.close(); openSession(false)
        }
        if (window.decorView.hasWindowFocus()) beginFocusedSession()
    }

    private fun canReplacePause(purpose: CapturePurpose): Boolean =
        purpose == CapturePurpose.NOTE && intent.getBooleanExtra(AppEntry.WIDGET_RECORDING_EXTRA, false)

    private fun openSession(attempted: Boolean, replacement: String? = null) {
        closing = false
        fromTile = intent.getBooleanExtra(AppEntry.TILE_RECORDING_EXTRA, false)
        setShowWhenLocked(fromTile)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val purpose = CapturePurpose.of(intent.getStringExtra(CapturePurpose.FIELD))
        session = CaptureSession(this, lifecycleScope, intent.getBooleanExtra("recording_existing_only", false),
            intent.getStringExtra("recording_mode")?.takeIf { it == RecordingService.MODE_NOTE } ?: RecordingService.MODE_LONG, attempted,
            onSettled = { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) },
            onFinished = { closing = true },
            purpose = purpose, replacePaused = canReplacePause(purpose), restoredReplacement = replacement)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) beginFocusedSession()
    }

    private fun beginFocusedSession() {
        session?.begin()
        releaseTileRequest()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) releaseTileRequest()
        super.onDestroy()
    }

    private fun releaseTileRequest() {
        val request = intent.getLongExtra(AppEntry.LOCKED_SHADE_REQUEST_EXTRA, 0L)
        if (request != 0L) TilePresentation.releaseLockedStart(request)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("attempted", session?.attempted ?: false)
        outState.putBoolean("awaitingMicrophone", session == null)
        outState.putString("replacement_request", session?.replacementRequest)
        super.onSaveInstanceState(outState)
    }

}

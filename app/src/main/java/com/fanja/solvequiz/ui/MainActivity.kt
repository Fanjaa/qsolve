package com.fanja.solvequiz.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fanja.solvequiz.data.QuizStateBus
import com.fanja.solvequiz.ocr.ScreenCaptureManager
import com.fanja.solvequiz.service.OverlayService
import com.fanja.solvequiz.ui.theme.SolveQuizTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshPermissions()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ScreenCaptureManager.setProjectionToken(result.resultCode, result.data!!)
            if (QuizStateBus.overlayRunning.value) {
                startForegroundService(
                    Intent(this, OverlayService::class.java).apply {
                        action = OverlayService.ACTION_ACTIVATE_CAPTURE
                    }
                )
            }
        }
        viewModel.refreshPermissions()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        startOverlayService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            SolveQuizTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()

                MainScreen(
                    state = state,
                    onSelectProvider = viewModel::selectProvider,
                    onSelectSavedKey = viewModel::selectSavedKey,
                    onDeleteSavedKey = viewModel::deleteSavedKey,
                    onAddApiKey = viewModel::addApiKey,
                    onTestConnection = viewModel::testConnection,
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onRequestOverlayPermission = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        overlayPermissionLauncher.launch(intent)
                    },
                    onRequestScreenCapture = {
                        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
                    },
                    onSelectTargetApp = viewModel::selectTargetApp,
                    onSelectTriggerMode = viewModel::selectTriggerMode,
                    onSelectReadMode = viewModel::selectReadMode,
                    onToggleOverlay = {
                        if (state.overlayRunning) {
                            stopService(Intent(this, OverlayService::class.java))
                        } else {
                            requestNotificationThenStartOverlay()
                        }
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissions()
    }

    private fun requestNotificationThenStartOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startOverlayService()
    }

    private fun startOverlayService() {
        val intent = Intent(this, OverlayService::class.java)
        startForegroundService(intent)
    }
}

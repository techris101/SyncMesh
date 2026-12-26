package com.syncmesh.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import com.syncmesh.app.protocol.AppMode
import com.syncmesh.app.protocol.LeadSourceType
import com.syncmesh.app.ui.FollowScreen
import com.syncmesh.app.ui.HomeScreen
import com.syncmesh.app.ui.LeadScreen
import com.syncmesh.app.ui.SyncMeshViewModel
import com.syncmesh.app.ui.theme.SyncMeshTheme

class MainActivity : ComponentActivity() {

    private val viewModel: SyncMeshViewModel by lazy {
        ViewModelProvider(this)[SyncMeshViewModel::class.java]
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Foreground service continues even if notification permission is declined;
        // granting it on Android 13+ allows the live playback status notification to show.
    }

    private val openAudioDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Temporary read grant is still valid for the active session.
            }
            val displayName = resolveDisplayName(uri)
            viewModel.setLocalFileSource(applicationContext, uri, displayName)
        }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            viewModel.enableSystemAudioCapture(applicationContext, result.resultCode, data)
        } else {
            viewModel.showBannerMessage("System audio capture permission was cancelled.")
        }
    }

    private var pendingRecordAudioAction: (() -> Unit)? = null
    private var pendingRecordAudioDeniedMsg: String =
        "RECORD_AUDIO permission is required for this feature."

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingRecordAudioAction
        val deniedMsg = pendingRecordAudioDeniedMsg
        pendingRecordAudioAction = null
        if (granted) {
            action?.invoke()
        } else {
            viewModel.showBannerMessage(deniedMsg)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        viewModel.loadCustomPresets(applicationContext)
        requestNotificationPermissionIfNeeded()

        setContent {
            SyncMeshTheme {
                SyncMeshRoot(
                    viewModel = viewModel,
                    onStartLead = { viewModel.startLead(applicationContext) },
                    onStartFollow = { viewModel.startFollow(applicationContext) },
                    onStopAll = { viewModel.stopAll(applicationContext) },
                    onPickLocalFile = { openAudioDocumentLauncher.launch(arrayOf("audio/*")) },
                    onRequestSystemAudio = { requestSystemAudioCapture() },
                    onRequestRoomCalibration = { requestRoomCalibration() },
                    onSaveCustomPreset = { name ->
                        viewModel.saveCustomPreset(applicationContext, name)
                    },
                    onDeleteCustomPreset = { name ->
                        viewModel.deleteCustomPreset(applicationContext, name)
                    }
                )
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val currentState = viewModel.uiState.value
        if (currentState.mode == AppMode.LEAD &&
            currentState.leadSourceType != LeadSourceType.SYSTEM_AUDIO &&
            !currentState.calibrating
        ) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    viewModel.adjustMasterVolumeBy(0.05f)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    viewModel.adjustMasterVolumeBy(-0.05f)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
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

    private fun requestSystemAudioCapture() {
        val hasRecordAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasRecordAudio) {
            launchMediaProjectionPrompt()
        } else {
            pendingRecordAudioAction = { launchMediaProjectionPrompt() }
            pendingRecordAudioDeniedMsg =
                "RECORD_AUDIO permission is required to capture Android system audio."
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun requestRoomCalibration() {
        val hasRecordAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasRecordAudio) {
            viewModel.startRoomCalibration(applicationContext)
        } else {
            pendingRecordAudioAction = { viewModel.startRoomCalibration(applicationContext) }
            pendingRecordAudioDeniedMsg =
                "Microphone permission is required for Auto-Calibrate Room."
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun launchMediaProjectionPrompt() {
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (projectionManager == null) {
            viewModel.showBannerMessage("MediaProjection service is unavailable on this device.")
            return
        }
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun resolveDisplayName(uri: Uri): String {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
        try {
            contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && cursor.moveToFirst()) {
                    val name = cursor.getString(nameIdx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        } catch (_: Exception) {
            // Fall back to URI segment if provider does not support OpenableColumns.
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "Local Audio File"
    }
}

@Composable
private fun SyncMeshRoot(
    viewModel: SyncMeshViewModel,
    onStartLead: () -> Unit,
    onStartFollow: () -> Unit,
    onStopAll: () -> Unit,
    onPickLocalFile: () -> Unit,
    onRequestSystemAudio: () -> Unit,
    onRequestRoomCalibration: () -> Unit,
    onSaveCustomPreset: (String) -> Unit,
    onDeleteCustomPreset: (String) -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    val selectedNodeId by viewModel.selectedNodeId.collectAsState()
    val manualIp by viewModel.manualIpInput.collectAsState()
    val bannerMessage by viewModel.bannerMessage.collectAsState()

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Crossfade(
            targetState = state.mode,
            label = "syncmesh_mode_transition"
        ) { mode ->
            when (mode) {
                AppMode.IDLE -> HomeScreen(
                    state = state,
                    onStartLead = onStartLead,
                    onStartFollow = onStartFollow
                )

                AppMode.LEAD -> LeadScreen(
                    state = state,
                    selectedNodeId = selectedNodeId,
                    bannerMessage = bannerMessage,
                    onDismissBanner = viewModel::clearBannerMessage,
                    onSelectNode = viewModel::selectNode,
                    onBackStop = onStopAll,
                    onPickLocalFile = onPickLocalFile,
                    onRequestSystemAudio = onRequestSystemAudio,
                    onDisableSystemAudio = viewModel::disableSystemAudioCapture,
                    onSelectTestTone = viewModel::setTestToneSource,
                    onTogglePlayPause = viewModel::togglePlayPause,
                    onApplyPreset = viewModel::applyPreset,
                    onSaveCustomPreset = onSaveCustomPreset,
                    onDeleteCustomPreset = onDeleteCustomPreset,
                    onUpdateNodeDsp = viewModel::updateNodeDsp,
                    onUpdateNodeDelay = viewModel::updateNodeDelay,
                    onUpdateNodeVolume = viewModel::updateNodeVolume,
                    onSetMasterVolume = viewModel::setMasterVolume,
                    onSetMasterTone = viewModel::setMasterTone,
                    onRequestRoomCalibration = onRequestRoomCalibration,
                    onCancelRoomCalibration = viewModel::cancelRoomCalibration,
                    onClearCalibrationAlert = viewModel::clearCalibrationAlert
                )

                AppMode.FOLLOW -> FollowScreen(
                    state = state,
                    manualIp = manualIp,
                    onManualIpChange = viewModel::updateManualIp,
                    onConnectLeader = viewModel::connectToLeader,
                    onDisconnect = viewModel::disconnectFollower,
                    onBackStop = onStopAll
                )
            }
        }
    }
}

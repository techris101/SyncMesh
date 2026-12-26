package com.syncmesh.app.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.syncmesh.app.R
import com.syncmesh.app.audio.AudioSourceStreamer
import com.syncmesh.app.audio.SyncAudioPlayer
import com.syncmesh.app.calibration.RoomCalibrator
import com.syncmesh.app.network.ClockSync
import com.syncmesh.app.network.FollowerClient
import com.syncmesh.app.network.LeaderServer
import com.syncmesh.app.protocol.AppMode
import com.syncmesh.app.protocol.CONTROL_PORT
import com.syncmesh.app.protocol.CalibrationResult
import com.syncmesh.app.protocol.ChannelMode
import com.syncmesh.app.protocol.CustomPreset
import com.syncmesh.app.protocol.DiscoveredLeader
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.LeadSourceType
import com.syncmesh.app.protocol.NodeUiState
import com.syncmesh.app.protocol.SyncMeshPresets
import com.syncmesh.app.protocol.VolumeHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

data class SyncMeshState(
    val mode: AppMode = AppMode.IDLE,
    val deviceName: String = defaultDeviceName(),
    val localIp: String = "",
    val isPlaying: Boolean = false,
    val leadSourceType: LeadSourceType = LeadSourceType.TEST_TONE,
    val leadSourceLabel: String = "Calibration Groove",
    val hasSystemAudioPermission: Boolean = false,
    val activePresetId: String = "flat",
    val swap21Roles: Boolean = false,
    val wooferLpHz: Float = 250f,
    val nodes: List<NodeUiState> = emptyList(),
    val customPresets: List<CustomPreset> = emptyList(),
    val discoveredLeaders: List<DiscoveredLeader> = emptyList(),
    val followConnected: Boolean = false,
    val followLeaderIp: String = "",
    val followLeaderName: String = "",
    val clockSynced: Boolean = false,
    val clockOffsetMs: Long = 0L,
    val rttMs: Float = 0f,
    val followDelayMs: Int = 0,
    val followVolume: Float = 1.0f,
    val followDsp: DspConfig = DspConfig(),
    val rxPackets: Long = 0L,
    val droppedLate: Long = 0L,
    val silenceFrames: Long = 0L,
    val rmsL: Float = 0f,
    val rmsR: Float = 0f,
    val masterVolume: Float = 1.0f,
    val masterBassDb: Float = 0f,
    val masterTrebleDb: Float = 0f,
    val calibrating: Boolean = false,
    val calibrationProgress: Float = 0f,
    val calibrationStepLabel: String = "",
    val calibrationResult: CalibrationResult? = null,
    val statusMessage: String = "Ready"
)

private fun defaultDeviceName(): String {
    val model = try {
        Build.MODEL
    } catch (_: Throwable) {
        null
    }
    return model?.trim()?.takeIf { it.isNotEmpty() } ?: "Android Device"
}

/**
 * Process-wide SyncMesh engine coordinator shared between [SyncMeshService] and Compose UI.
 */
object SyncMeshController {
    private const val TAG = "SyncMeshController"
    private const val PREFS_NAME = "syncmesh_prefs"
    private const val KEY_CUSTOM_PRESETS = "custom_presets_json"
    const val LEADER_NODE_ID = "leader"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engineLock = Any()

    private val _state = MutableStateFlow(SyncMeshState(localIp = detectLocalIpv4()))
    val state: StateFlow<SyncMeshState> = _state.asStateFlow()

    @Volatile private var appContext: Context? = null
    private var localPlayer: SyncAudioPlayer? = null
    private var sourceStreamer: AudioSourceStreamer? = null
    private var leaderServer: LeaderServer? = null
    private var followerClient: FollowerClient? = null
    private var clockSync: ClockSync? = null
    private var activeProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var telemetryJob: Job? = null
    private var calibrationJob: Job? = null

    private val roomCalibrator = RoomCalibrator()
    private val pendingCalAckLock = Any()
    private var pendingAckNodeId: String? = null
    private var pendingAckDeferred: CompletableDeferred<Long>? = null
    private val appliedRoomEqOffsets = ConcurrentHashMap<String, List<Float>>()

    // Leader local node settings
    @Volatile private var leaderDelayMs: Int = 0
    @Volatile private var leaderVolume: Float = 1.0f
    @Volatile private var leaderCalibrationTrim: Float = 1.0f
    @Volatile private var leaderVolumeHealth: VolumeHealth = VolumeHealth.OK
    @Volatile private var leaderCalibrationNote: String = ""
    @Volatile private var leaderBaseDsp: DspConfig = DspConfig()
    @Volatile private var leaderDsp: DspConfig = DspConfig()

    // Master unified control state
    @Volatile private var masterVolumeValue: Float = 1.0f
    @Volatile private var masterBassValue: Float = 0f
    @Volatile private var masterTrebleValue: Float = 0f

    // Remembered non-projection source so disabling system audio restores cleanly
    @Volatile private var lastFileUri: Uri? = null
    @Volatile private var lastFileLabel: String = "Calibration Groove"

    fun startLead(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        loadCustomPresets(appCtx)

        synchronized(engineLock) {
            stopEnginesLocked()

            val localIp = detectLocalIpv4()
            val devName = _state.value.deviceName

            leaderDsp = applyMasterToneTilt(leaderBaseDsp, masterBassValue, masterTrebleValue)
            leaderVolume = (masterVolumeValue * leaderCalibrationTrim).coerceIn(0f, 1f)

            val player = SyncAudioPlayer(clockOffsetProvider = { 0.0 }).apply {
                setDelayMs(leaderDelayMs)
                setVolume(leaderVolume)
                setDsp(leaderDsp)
                setPlaying(false)
                start()
            }
            localPlayer = player

            val server = LeaderServer(
                leaderName = devName,
                initialPlayingProvider = { _state.value.isPlaying },
                initialFollowerDspProvider = { idx -> computeFollowerDspForActivePreset(idx) },
                initialFollowerVolumeProvider = { masterVolumeValue },
                dspTiltApplier = { base -> applyMasterToneTilt(base, masterBassValue, masterTrebleValue) },
                onFollowersChanged = { refreshLeaderNodes() },
                onError = { err -> _state.update { it.copy(statusMessage = err) } }
            ).apply {
                calibrateAckListener = { nodeId, _, leaderEstMs, _ ->
                    synchronized(pendingCalAckLock) {
                        if (pendingAckNodeId == nodeId) {
                            pendingAckDeferred?.complete(leaderEstMs)
                            pendingAckDeferred = null
                            pendingAckNodeId = null
                        }
                    }
                }
                start()
            }
            leaderServer = server

            val streamer = AudioSourceStreamer(
                onFrameReady = { seq, playAtLeaderMs, pcmBytes ->
                    // In SYSTEM_AUDIO capture mode, the source app (Spotify/YouTube/etc.) already
                    // outputs directly to the phone's speaker; replaying locally would create a
                    // 250ms echo and feedback loop into AudioPlaybackCapture.
                    if (_state.value.leadSourceType != LeadSourceType.SYSTEM_AUDIO) {
                        player.enqueueFrame(seq, playAtLeaderMs, pcmBytes)
                    }
                    server.broadcastAudioFrame(seq, playAtLeaderMs, pcmBytes)
                },
                onStatusError = { msg ->
                    _state.update { it.copy(statusMessage = msg) }
                }
            ).apply {
                val uri = lastFileUri
                if (_state.value.leadSourceType == LeadSourceType.FILE && uri != null) {
                    setLocalFileSource(appCtx, uri)
                } else {
                    setTestToneSource()
                }
                setPlaying(false)
                start()
            }
            sourceStreamer = streamer

            _state.update {
                it.copy(
                    mode = AppMode.LEAD,
                    localIp = localIp,
                    isPlaying = false,
                    hasSystemAudioPermission = false,
                    leadSourceType = if (it.leadSourceType == LeadSourceType.FILE && lastFileUri != null) {
                        LeadSourceType.FILE
                    } else {
                        LeadSourceType.TEST_TONE
                    },
                    leadSourceLabel = if (it.leadSourceType == LeadSourceType.FILE && lastFileUri != null) {
                        lastFileLabel
                    } else {
                        "Calibration Groove"
                    },
                    followConnected = false,
                    followLeaderIp = "",
                    followLeaderName = "",
                    clockSynced = false,
                    clockOffsetMs = 0L,
                    rttMs = 0f,
                    discoveredLeaders = emptyList(),
                    rxPackets = 0L,
                    droppedLate = 0L,
                    silenceFrames = 0L,
                    rmsL = 0f,
                    rmsR = 0f,
                    statusMessage = if (localIp.isNotBlank()) {
                        "Leading on $localIp • Waiting for speakers"
                    } else {
                        "Leading • Connect Wi-Fi or Hotspot for speakers"
                    }
                )
            }
            refreshLeaderNodes()
            startTelemetryLocked()
        }

        SyncMeshService.startPlaybackForeground(appCtx, "Leader active • ${_state.value.localIp}")
    }

    fun startFollow(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        loadCustomPresets(appCtx)

        synchronized(engineLock) {
            stopEnginesLocked()

            val localIp = detectLocalIpv4()
            val devName = _state.value.deviceName
            val sync = ClockSync(windowSize = 10)
            clockSync = sync

            val player = SyncAudioPlayer(clockOffsetProvider = { sync.offsetMs }).apply {
                setDelayMs(_state.value.followDelayMs)
                setVolume(_state.value.followVolume)
                setDsp(_state.value.followDsp)
                setPlaying(false)
                start()
            }
            localPlayer = player

            val client = FollowerClient(
                deviceName = devName,
                audioPlayer = player,
                clockSync = sync,
                callbacks = object : FollowerClient.Callbacks {
                    override fun onLeadersChanged(leaders: List<DiscoveredLeader>) {
                        _state.update { it.copy(discoveredLeaders = leaders) }
                    }

                    override fun onConnectionChanged(
                        connected: Boolean,
                        leaderIp: String,
                        leaderName: String,
                        status: String
                    ) {
                        _state.update {
                            it.copy(
                                followConnected = connected,
                                followLeaderIp = leaderIp,
                                followLeaderName = leaderName,
                                statusMessage = status
                            )
                        }
                        appContext?.let { ctx ->
                            if (_state.value.mode == AppMode.FOLLOW) {
                                SyncMeshService.updateNotification(ctx, status)
                            }
                        }
                    }

                    override fun onClockUpdated(synced: Boolean, offsetMs: Long, rttMs: Float) {
                        _state.update {
                            it.copy(
                                clockSynced = synced,
                                clockOffsetMs = offsetMs,
                                rttMs = rttMs
                            )
                        }
                    }

                    override fun onDelayUpdated(delayMs: Int) {
                        _state.update { it.copy(followDelayMs = delayMs) }
                    }

                    override fun onVolumeUpdated(volume: Float) {
                        _state.update { it.copy(followVolume = volume) }
                    }

                    override fun onDspUpdated(dsp: DspConfig) {
                        _state.update { it.copy(followDsp = dsp) }
                    }

                    override fun onPlayStateUpdated(playing: Boolean) {
                        _state.update { it.copy(isPlaying = playing) }
                    }
                }
            ).apply {
                startDiscovery()
            }
            followerClient = client

            _state.update {
                it.copy(
                    mode = AppMode.FOLLOW,
                    localIp = localIp,
                    isPlaying = false,
                    hasSystemAudioPermission = false,
                    nodes = emptyList(),
                    discoveredLeaders = emptyList(),
                    followConnected = false,
                    followLeaderIp = "",
                    followLeaderName = "",
                    clockSynced = false,
                    clockOffsetMs = 0L,
                    rttMs = 0f,
                    rxPackets = 0L,
                    droppedLate = 0L,
                    silenceFrames = 0L,
                    rmsL = 0f,
                    rmsR = 0f,
                    statusMessage = "Scanning LAN for SyncMesh Leader..."
                )
            }
            startTelemetryLocked()
        }

        SyncMeshService.startPlaybackForeground(appCtx, "Follower scanning LAN...")
    }

    fun stopAll(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        synchronized(engineLock) {
            stopEnginesLocked()
            _state.update {
                it.copy(
                    mode = AppMode.IDLE,
                    localIp = detectLocalIpv4(),
                    isPlaying = false,
                    hasSystemAudioPermission = false,
                    nodes = emptyList(),
                    discoveredLeaders = emptyList(),
                    followConnected = false,
                    followLeaderIp = "",
                    followLeaderName = "",
                    clockSynced = false,
                    clockOffsetMs = 0L,
                    rttMs = 0f,
                    rxPackets = 0L,
                    droppedLate = 0L,
                    silenceFrames = 0L,
                    rmsL = 0f,
                    rmsR = 0f,
                    calibrating = false,
                    calibrationProgress = 0f,
                    calibrationStepLabel = "",
                    statusMessage = "Stopped"
                )
            }
        }
        SyncMeshService.stopService(appCtx)
    }

    fun setLocalFileSource(context: Context, uri: Uri, displayName: String) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val cleanLabel = displayName.trim().ifEmpty { "Local Audio File" }
        lastFileUri = uri
        lastFileLabel = cleanLabel

        synchronized(engineLock) {
            releaseProjectionLocked(downgradeForeground = true)
            sourceStreamer?.setLocalFileSource(appCtx, uri)
            _state.update {
                it.copy(
                    leadSourceType = LeadSourceType.FILE,
                    leadSourceLabel = cleanLabel,
                    hasSystemAudioPermission = false,
                    statusMessage = "Source: $cleanLabel"
                )
            }
        }
    }

    fun setTestToneSource() {
        synchronized(engineLock) {
            releaseProjectionLocked(downgradeForeground = true)
            sourceStreamer?.setTestToneSource()
            _state.update {
                it.copy(
                    leadSourceType = LeadSourceType.TEST_TONE,
                    leadSourceLabel = "Calibration Groove",
                    hasSystemAudioPermission = false,
                    statusMessage = "Source: Calibration Groove"
                )
            }
        }
    }

    /**
     * Enables Android 10+ system audio capture after MediaProjection consent is granted.
     * Routes through [SyncMeshService] so Android 14/15 upgrades the foreground service type
     * to `mediaPlayback|mediaProjection` BEFORE calling `getMediaProjection(...)`.
     */
    fun enableSystemAudioCapture(context: Context, resultCode: Int, data: Intent) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (resultCode != Activity.RESULT_OK) {
            _state.update { it.copy(statusMessage = "System audio capture permission denied") }
            return
        }
        if (_state.value.mode != AppMode.LEAD) {
            startLead(appCtx)
        }
        SyncMeshService.startProjectionForeground(appCtx, resultCode, data)
    }

    fun disableSystemAudioCapture() {
        synchronized(engineLock) {
            releaseProjectionLocked(downgradeForeground = true)
            val uri = lastFileUri
            val ctx = appContext
            if (uri != null && ctx != null && lastFileLabel != "Calibration Groove") {
                sourceStreamer?.setLocalFileSource(ctx, uri)
                _state.update {
                    it.copy(
                        leadSourceType = LeadSourceType.FILE,
                        leadSourceLabel = lastFileLabel,
                        hasSystemAudioPermission = false,
                        statusMessage = "System audio stopped • Source: $lastFileLabel"
                    )
                }
            } else {
                sourceStreamer?.setTestToneSource()
                _state.update {
                    it.copy(
                        leadSourceType = LeadSourceType.TEST_TONE,
                        leadSourceLabel = "Calibration Groove",
                        hasSystemAudioPermission = false,
                        statusMessage = "System audio stopped"
                    )
                }
            }
        }
    }

    internal fun attachMediaProjection(context: Context, projection: MediaProjection) {
        val appCtx = context.applicationContext
        appContext = appCtx

        synchronized(engineLock) {
            releaseProjectionLocked(downgradeForeground = false)

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped by system")
                    disableSystemAudioCapture()
                }
            }
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            activeProjection = projection
            projectionCallback = callback

            sourceStreamer?.setSystemAudioSource(appCtx, projection)
            _state.update {
                it.copy(
                    leadSourceType = LeadSourceType.SYSTEM_AUDIO,
                    leadSourceLabel = "System Audio (Spotify / YouTube)",
                    hasSystemAudioPermission = true,
                    statusMessage = "Capturing System Audio"
                )
            }
        }

        if (!_state.value.isPlaying) {
            setPlaying(true)
        }
    }

    fun togglePlayPause() {
        setPlaying(!_state.value.isPlaying)
    }

    fun setPlaying(playing: Boolean) {
        synchronized(engineLock) {
            when (_state.value.mode) {
                AppMode.LEAD -> {
                    localPlayer?.setPlaying(playing)
                    sourceStreamer?.setPlaying(playing)
                    leaderServer?.broadcastPlayState(playing)
                    _state.update {
                        it.copy(
                            isPlaying = playing,
                            statusMessage = if (playing) {
                                "Streaming ${_state.value.leadSourceLabel}"
                            } else {
                                "Paused • ${_state.value.localIp}"
                            }
                        )
                    }
                    appContext?.let { ctx ->
                        SyncMeshService.updateNotification(
                            ctx,
                            if (playing) "Streaming: ${_state.value.leadSourceLabel}" else "Leader paused"
                        )
                    }
                }
                AppMode.FOLLOW -> {
                    localPlayer?.setPlaying(playing)
                    _state.update { it.copy(isPlaying = playing) }
                }
                AppMode.IDLE -> Unit
            }
        }
    }

    fun connectToLeader(ip: String, tcpPort: Int = CONTROL_PORT) {
        val cleanIp = ip.trim()
        if (cleanIp.isEmpty()) return
        synchronized(engineLock) {
            val client = followerClient ?: return
            val knownName = _state.value.discoveredLeaders.firstOrNull { it.ip == cleanIp }?.name
            client.connect(cleanIp, tcpPort, knownName)
        }
    }

    fun disconnectFollower() {
        synchronized(engineLock) {
            followerClient?.disconnect()
        }
    }

    fun updateNodeDsp(nodeId: String, dsp: DspConfig) {
        val norm = dsp.normalized()
        synchronized(engineLock) {
            when {
                _state.value.mode == AppMode.FOLLOW -> {
                    localPlayer?.setDsp(norm)
                    _state.update { it.copy(followDsp = norm) }
                }
                nodeId == LEADER_NODE_ID -> {
                    leaderBaseDsp = stripMasterToneTilt(norm, masterBassValue, masterTrebleValue)
                    leaderDsp = norm
                    localPlayer?.setDsp(norm)
                    refreshLeaderNodes()
                }
                else -> {
                    val unTilted = stripMasterToneTilt(norm, masterBassValue, masterTrebleValue)
                    leaderServer?.updateDsp(nodeId, effectiveDsp = norm, baseDsp = unTilted)
                }
            }
        }
    }

    fun updateNodeDelay(nodeId: String, delayMs: Int) {
        val clamped = delayMs.coerceIn(-300, 300)
        synchronized(engineLock) {
            when {
                _state.value.mode == AppMode.FOLLOW -> {
                    localPlayer?.setDelayMs(clamped)
                    _state.update { it.copy(followDelayMs = clamped) }
                }
                nodeId == LEADER_NODE_ID -> {
                    leaderDelayMs = clamped
                    localPlayer?.setDelayMs(clamped)
                    refreshLeaderNodes()
                }
                else -> {
                    leaderServer?.updateDelay(nodeId, clamped)
                }
            }
        }
    }

    fun updateNodeVolume(nodeId: String, volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        synchronized(engineLock) {
            when {
                _state.value.mode == AppMode.FOLLOW -> {
                    localPlayer?.setVolume(clamped)
                    _state.update { it.copy(followVolume = clamped) }
                }
                nodeId == LEADER_NODE_ID -> {
                    leaderVolume = clamped
                    leaderCalibrationTrim = if (masterVolumeValue > 0.05f) {
                        (clamped / masterVolumeValue).coerceIn(0f, 1f)
                    } else {
                        clamped
                    }
                    localPlayer?.setVolume(clamped)
                    refreshLeaderNodes()
                }
                else -> {
                    leaderServer?.updateVolume(nodeId, clamped, masterVolumeValue)
                }
            }
        }
    }

    fun setMasterVolume(volume: Float) {
        val master = volume.coerceIn(0f, 1f)
        synchronized(engineLock) {
            masterVolumeValue = master
            if (_state.value.mode == AppMode.LEAD) {
                leaderVolume = (master * leaderCalibrationTrim).coerceIn(0f, 1f)
                localPlayer?.setVolume(leaderVolume)
                leaderServer?.applyMasterVolume(master)
                _state.update { it.copy(masterVolume = master) }
                refreshLeaderNodes()
            } else {
                _state.update { it.copy(masterVolume = master) }
            }
        }
    }

    fun adjustMasterVolumeBy(delta: Float) {
        val next = (masterVolumeValue + delta).coerceIn(0f, 1f)
        val snapped = (next * 100f).roundToInt() / 100f
        setMasterVolume(snapped)
    }

    fun setMasterTone(bassDb: Float, trebleDb: Float) {
        val bass = (bassDb.coerceIn(-6f, 6f) * 2f).roundToInt() / 2f
        val treble = (trebleDb.coerceIn(-6f, 6f) * 2f).roundToInt() / 2f
        synchronized(engineLock) {
            masterBassValue = bass
            masterTrebleValue = treble
            _state.update {
                it.copy(
                    masterBassDb = bass,
                    masterTrebleDb = treble
                )
            }
            if (_state.value.mode == AppMode.LEAD) {
                leaderDsp = applyMasterToneTilt(leaderBaseDsp, bass, treble)
                localPlayer?.setDsp(leaderDsp)
                leaderServer?.applyMasterToneToAllFollowers()
                refreshLeaderNodes()
            }
        }
    }

    fun startRoomCalibration(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (_state.value.mode != AppMode.LEAD) return
        if (_state.value.calibrating) return

        val wasPlaying = _state.value.isPlaying

        calibrationJob?.cancel()
        calibrationJob = scope.launch {
            try {
                // Temporarily pause streaming so room acoustic measurement is clean
                if (wasPlaying) {
                    setPlaying(false)
                }
                _state.update {
                    it.copy(
                        calibrating = true,
                        calibrationProgress = 0.02f,
                        calibrationStepLabel = "Preparing acoustic room probe...",
                        statusMessage = "Auto-Calibrating Room..."
                    )
                }

                val server = leaderServer
                val player = localPlayer
                if (player == null) {
                    _state.update {
                        it.copy(
                            calibrating = false,
                            calibrationProgress = 0f,
                            calibrationStepLabel = "",
                            calibrationResult = CalibrationResult(
                                success = false,
                                summary = "Audio engine is not active."
                            )
                        )
                    }
                    return@launch
                }

                val followerTargets = server?.getFollowerNodes().orEmpty().map { node ->
                    RoomCalibrator.FollowerProbeTarget(
                        id = node.id,
                        name = node.name,
                        rttMs = node.rttMs,
                        currentDsp = node.dsp
                    )
                }

                val leaderName = _state.value.deviceName
                val output = roomCalibrator.calibrate(
                    context = appCtx,
                    leaderNodeId = LEADER_NODE_ID,
                    leaderName = leaderName,
                    followers = followerTargets,
                    playLeaderPcm = { pcm -> player.playCalibrationPcm(pcm) },
                    stopLeaderAudio = { player.stopCalibrationAudio() },
                    sendFollowerCalibrate = { nodeId, json ->
                        synchronized(pendingCalAckLock) {
                            pendingAckNodeId = nodeId
                            pendingAckDeferred = CompletableDeferred()
                        }
                        server?.sendCalibrate(nodeId, json) == true
                    },
                    awaitFollowerAck = { nodeId, _, timeoutMs ->
                        val def = synchronized(pendingCalAckLock) {
                            if (pendingAckNodeId == nodeId) pendingAckDeferred else null
                        }
                        if (def != null) {
                            withTimeoutOrNull(timeoutMs) { def.await() }
                        } else {
                            null
                        }
                    },
                    onProgress = { progress, step ->
                        _state.update {
                            it.copy(
                                calibrationProgress = progress.coerceIn(0f, 1f),
                                calibrationStepLabel = step
                            )
                        }
                    }
                )

                // Apply calibration results across Leader and all measured Followers
                synchronized(engineLock) {
                    if (output.result.success && _state.value.mode == AppMode.LEAD) {
                        val leaderOutcome = output.outcomes[LEADER_NODE_ID]
                        if (leaderOutcome != null) {
                            val prevOffsets = appliedRoomEqOffsets[LEADER_NODE_ID]
                            val newBase = applyRoomEqOffsets(leaderBaseDsp, prevOffsets, leaderOutcome.roomEqOffsetsDb)
                            appliedRoomEqOffsets[LEADER_NODE_ID] = leaderOutcome.roomEqOffsetsDb

                            leaderDelayMs = leaderOutcome.delayMs
                            leaderCalibrationTrim = leaderOutcome.trim
                            leaderVolume = (masterVolumeValue * leaderCalibrationTrim).coerceIn(0f, 1f)
                            leaderVolumeHealth = leaderOutcome.health
                            leaderCalibrationNote = leaderOutcome.note
                            leaderBaseDsp = newBase
                            leaderDsp = applyMasterToneTilt(newBase, masterBassValue, masterTrebleValue)

                            localPlayer?.setDelayMs(leaderDelayMs)
                            localPlayer?.setVolume(leaderVolume)
                            localPlayer?.setDsp(leaderDsp)
                        }

                        for ((nodeId, outcome) in output.outcomes) {
                            if (nodeId == LEADER_NODE_ID) continue
                            val currentBase = leaderServer?.getFollowerBaseDsp(nodeId) ?: DspConfig()
                            val prevOffsets = appliedRoomEqOffsets[nodeId]
                            val newBase = applyRoomEqOffsets(currentBase, prevOffsets, outcome.roomEqOffsetsDb)
                            appliedRoomEqOffsets[nodeId] = outcome.roomEqOffsetsDb

                            leaderServer?.updateCalibrationResult(
                                nodeId = nodeId,
                                delayMs = outcome.delayMs,
                                trim = outcome.trim,
                                masterVolume = masterVolumeValue,
                                health = outcome.health,
                                note = outcome.note,
                                newBaseDsp = newBase
                            )
                        }
                        refreshLeaderNodes()
                    }
                }

                _state.update {
                    it.copy(
                        calibrating = false,
                        calibrationProgress = 1f,
                        calibrationStepLabel = "",
                        calibrationResult = output.result,
                        statusMessage = output.result.summary
                    )
                }

                if (wasPlaying && _state.value.mode == AppMode.LEAD) {
                    delay(200L)
                    setPlaying(true)
                }
            } catch (_: CancellationException) {
                localPlayer?.stopCalibrationAudio()
                _state.update {
                    it.copy(
                        calibrating = false,
                        calibrationProgress = 0f,
                        calibrationStepLabel = "",
                        statusMessage = "Room calibration cancelled"
                    )
                }
            } finally {
                synchronized(pendingCalAckLock) {
                    pendingAckNodeId = null
                    pendingAckDeferred = null
                }
            }
        }
    }

    fun cancelRoomCalibration() {
        calibrationJob?.cancel()
        calibrationJob = null
        localPlayer?.stopCalibrationAudio()
        _state.update {
            it.copy(
                calibrating = false,
                calibrationProgress = 0f,
                calibrationStepLabel = ""
            )
        }
    }

    fun clearCalibrationAlert(nodeId: String) {
        synchronized(engineLock) {
            if (nodeId == LEADER_NODE_ID) {
                leaderVolumeHealth = VolumeHealth.OK
                leaderCalibrationNote = ""
            } else {
                leaderServer?.clearCalibrationAlert(nodeId)
            }
            _state.update { cur ->
                val updatedResult = cur.calibrationResult?.let { res ->
                    res.copy(alerts = res.alerts.filterNot { it.nodeId == nodeId })
                }
                cur.copy(calibrationResult = updatedResult)
            }
            refreshLeaderNodes()
        }
    }

    private fun applyRoomEqOffsets(
        base: DspConfig,
        previousOffsets: List<Float>?,
        newOffsets: List<Float>
    ): DspConfig {
        val gains = List(10) { i ->
            val prev = previousOffsets?.getOrElse(i) { 0f } ?: 0f
            val next = newOffsets.getOrElse(i) { 0f }
            val raw = base.eqGainsDb.getOrElse(i) { 0f } - prev + next
            raw.coerceIn(-12f, 12f)
        }
        return base.copy(eqGainsDb = gains).normalized()
    }

    private fun applyMasterToneTilt(base: DspConfig, bassDb: Float, trebleDb: Float): DspConfig {
        if (abs(bassDb) < 0.05f && abs(trebleDb) < 0.05f) return base.normalized()
        val tilted = List(10) { i ->
            val g = base.eqGainsDb.getOrElse(i) { 0f } +
                bassDb * MASTER_BASS_WEIGHTS[i] +
                trebleDb * MASTER_TREBLE_WEIGHTS[i]
            g.coerceIn(-12f, 12f)
        }
        return base.copy(eqGainsDb = tilted).normalized()
    }

    private fun stripMasterToneTilt(effective: DspConfig, bassDb: Float, trebleDb: Float): DspConfig {
        if (abs(bassDb) < 0.05f && abs(trebleDb) < 0.05f) return effective.normalized()
        val raw = List(10) { i ->
            val g = effective.eqGainsDb.getOrElse(i) { 0f } -
                bassDb * MASTER_BASS_WEIGHTS[i] -
                trebleDb * MASTER_TREBLE_WEIGHTS[i]
            g.coerceIn(-12f, 12f)
        }
        return effective.copy(eqGainsDb = raw).normalized()
    }

    private val MASTER_BASS_WEIGHTS = floatArrayOf(1.0f, 1.0f, 0.8f, 0.4f, 0f, 0f, 0f, 0f, 0f, 0f)
    private val MASTER_TREBLE_WEIGHTS = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0.35f, 0.75f, 1.0f, 1.0f)

    fun applyPreset(
        presetId: String,
        swap21: Boolean? = null,
        wooferLpHz: Float? = null
    ) {
        synchronized(engineLock) {
            val cur = _state.value
            val nextSwap = swap21 ?: cur.swap21Roles
            val nextLp = (wooferLpHz ?: cur.wooferLpHz).coerceIn(80f, 500f)

            val normalizedId = presetId.trim()
            val key = normalizedId.lowercase()
            val customMatch = cur.customPresets.firstOrNull {
                it.name.equals(normalizedId, ignoreCase = true) ||
                    "custom:${it.name}".equals(normalizedId, ignoreCase = true)
            }

            val resolvedLeaderDsp: DspConfig
            val followerDspForIndex: (Int) -> DspConfig

            when {
                customMatch != null -> {
                    resolvedLeaderDsp = customMatch.leaderDsp.normalized()
                    followerDspForIndex = { customMatch.followerDsp.normalized() }
                }
                key == "2_1_woofer_bar" || key == "2.1" || key == "2_1" || key == "system_2_1" || key == "boombest_nr4017" -> {
                    if (!nextSwap) {
                        resolvedLeaderDsp = SyncMeshPresets.boomBestWoofer(nextLp)
                        followerDspForIndex = { SyncMeshPresets.nr4017Bar() }
                    } else {
                        resolvedLeaderDsp = SyncMeshPresets.nr4017Bar()
                        followerDspForIndex = { SyncMeshPresets.boomBestWoofer(nextLp) }
                    }
                }
                key == "party_360" || key == "party360" || key == "360" -> {
                    val p = SyncMeshPresets.party360()
                    resolvedLeaderDsp = p
                    followerDspForIndex = { p }
                }
                key == "true_stereo" || key == "stereo_split" || key == "stereo_pair" || key == "lr_split" -> {
                    resolvedLeaderDsp = DspConfig(channelMode = ChannelMode.LEFT_ONLY)
                    followerDspForIndex = { idx ->
                        DspConfig(
                            channelMode = if (idx % 2 == 0) ChannelMode.RIGHT_ONLY else ChannelMode.LEFT_ONLY
                        )
                    }
                }
                key == "nr4017" || key == "bar" -> {
                    val p = SyncMeshPresets.nr4017Bar()
                    resolvedLeaderDsp = p
                    followerDspForIndex = { p }
                }
                key == "boombest" || key == "woofer" || key == "sub" -> {
                    val p = SyncMeshPresets.boomBestWoofer(nextLp)
                    resolvedLeaderDsp = p
                    followerDspForIndex = { p }
                }
                else -> {
                    val p = SyncMeshPresets.flat()
                    resolvedLeaderDsp = p
                    followerDspForIndex = { p }
                }
            }

            _state.update {
                it.copy(
                    activePresetId = normalizedId,
                    swap21Roles = nextSwap,
                    wooferLpHz = nextLp
                )
            }

            when (cur.mode) {
                AppMode.LEAD, AppMode.IDLE -> {
                    appliedRoomEqOffsets.clear()
                    leaderBaseDsp = resolvedLeaderDsp
                    leaderDsp = applyMasterToneTilt(resolvedLeaderDsp, masterBassValue, masterTrebleValue)
                    localPlayer?.setDsp(leaderDsp)
                    leaderServer?.applyDspToAllFollowers(followerDspForIndex)
                    refreshLeaderNodes()
                }
                AppMode.FOLLOW -> {
                    val localTarget = followerDspForIndex(0)
                    localPlayer?.setDsp(localTarget)
                    _state.update { it.copy(followDsp = localTarget) }
                }
            }
        }
    }

    fun saveCustomPreset(context: Context, name: String) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return

        val appCtx = context.applicationContext
        appContext = appCtx

        synchronized(engineLock) {
            val currentFollowerDsp = when (_state.value.mode) {
                AppMode.FOLLOW -> _state.value.followDsp
                else -> leaderServer?.firstFollowerDsp() ?: computeFollowerDspForActivePreset(0)
            }
            val preset = CustomPreset(
                name = cleanName,
                leaderDsp = leaderBaseDsp.normalized(),
                followerDsp = currentFollowerDsp.normalized()
            )
            val updated = _state.value.customPresets
                .filterNot { it.name.equals(cleanName, ignoreCase = true) } + preset
            persistCustomPresets(appCtx, updated)
            _state.update {
                it.copy(
                    customPresets = updated,
                    activePresetId = cleanName,
                    statusMessage = "Saved preset \"$cleanName\""
                )
            }
        }
    }

    fun deleteCustomPreset(context: Context, name: String) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return

        val appCtx = context.applicationContext
        appContext = appCtx

        synchronized(engineLock) {
            val updated = _state.value.customPresets.filterNot {
                it.name.equals(cleanName, ignoreCase = true)
            }
            persistCustomPresets(appCtx, updated)
            _state.update {
                val resetPreset = if (it.activePresetId.equals("custom:$cleanName", ignoreCase = true) ||
                    it.activePresetId.equals(cleanName, ignoreCase = true)
                ) {
                    "flat"
                } else {
                    it.activePresetId
                }
                it.copy(
                    customPresets = updated,
                    activePresetId = resetPreset,
                    statusMessage = "Deleted preset \"$cleanName\""
                )
            }
        }
    }

    fun loadCustomPresets(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CUSTOM_PRESETS, null) ?: return
        val loaded = mutableListOf<CustomPreset>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                CustomPreset.fromJson(obj)?.let { loaded.add(it) }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to parse saved custom presets", t)
        }
        _state.update { it.copy(customPresets = loaded) }
    }

    private fun persistCustomPresets(context: Context, presets: List<CustomPreset>) {
        val arr = JSONArray()
        for (p in presets) {
            arr.put(p.toJson())
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_PRESETS, arr.toString())
            .apply()
    }

    private fun computeFollowerDspForActivePreset(followerIndex: Int): DspConfig {
        val cur = _state.value
        val id = cur.activePresetId.trim()
        val key = id.lowercase()
        val customMatch = cur.customPresets.firstOrNull {
            it.name.equals(id, ignoreCase = true) ||
                "custom:${it.name}".equals(id, ignoreCase = true)
        }
        return when {
            customMatch != null -> customMatch.followerDsp.normalized()
            key == "2_1_woofer_bar" || key == "2.1" || key == "2_1" || key == "system_2_1" || key == "boombest_nr4017" -> {
                if (!cur.swap21Roles) SyncMeshPresets.nr4017Bar()
                else SyncMeshPresets.boomBestWoofer(cur.wooferLpHz)
            }
            key == "party_360" || key == "party360" || key == "360" -> SyncMeshPresets.party360()
            key == "true_stereo" || key == "stereo_split" || key == "stereo_pair" || key == "lr_split" -> {
                DspConfig(
                    channelMode = if (followerIndex % 2 == 0) ChannelMode.RIGHT_ONLY else ChannelMode.LEFT_ONLY
                )
            }
            key == "nr4017" || key == "bar" -> SyncMeshPresets.nr4017Bar()
            key == "boombest" || key == "woofer" || key == "sub" -> SyncMeshPresets.boomBestWoofer(cur.wooferLpHz)
            else -> SyncMeshPresets.flat()
        }
    }

    private fun refreshLeaderNodes() {
        val cur = _state.value
        if (cur.mode != AppMode.LEAD) return
        val player = localPlayer
        val leaderNode = NodeUiState(
            id = LEADER_NODE_ID,
            name = cur.deviceName,
            platform = "android",
            isLeader = true,
            ip = cur.localIp,
            delayMs = leaderDelayMs,
            volume = leaderVolume,
            dsp = leaderDsp,
            rttMs = 0f,
            rmsL = player?.rmsL ?: 0f,
            rmsR = player?.rmsR ?: 0f,
            volumeHealth = leaderVolumeHealth,
            calibrationTrim = leaderCalibrationTrim,
            calibrationNote = leaderCalibrationNote
        )
        val followerNodes = leaderServer?.getFollowerNodes().orEmpty()
        _state.update { it.copy(nodes = listOf(leaderNode) + followerNodes) }
    }

    private fun startTelemetryLocked() {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            var ipTick = 0
            while (isActive) {
                delay(100L)
                val player = localPlayer
                val client = followerClient
                val cur = _state.value
                val newRmsL = player?.rmsL ?: 0f
                val newRmsR = player?.rmsR ?: 0f
                val dropped = player?.droppedLate ?: 0L
                val silence = player?.silenceFrames ?: 0L
                val rx = client?.rxPackets ?: 0L

                val refreshedIp = if (++ipTick >= 30) {
                    ipTick = 0
                    detectLocalIpv4()
                } else {
                    cur.localIp
                }

                if (cur.mode == AppMode.LEAD) {
                    val followerNodes = leaderServer?.getFollowerNodes().orEmpty()
                    val leaderNode = NodeUiState(
                        id = LEADER_NODE_ID,
                        name = cur.deviceName,
                        platform = "android",
                        isLeader = true,
                        ip = refreshedIp,
                        delayMs = leaderDelayMs,
                        volume = leaderVolume,
                        dsp = leaderDsp,
                        rttMs = 0f,
                        rmsL = newRmsL,
                        rmsR = newRmsR,
                        volumeHealth = leaderVolumeHealth,
                        calibrationTrim = leaderCalibrationTrim,
                        calibrationNote = leaderCalibrationNote
                    )
                    _state.update {
                        it.copy(
                            localIp = refreshedIp,
                            nodes = listOf(leaderNode) + followerNodes,
                            droppedLate = dropped,
                            silenceFrames = silence,
                            rmsL = newRmsL,
                            rmsR = newRmsR
                        )
                    }
                } else if (cur.mode == AppMode.FOLLOW) {
                    _state.update {
                        it.copy(
                            localIp = refreshedIp,
                            rxPackets = rx,
                            droppedLate = dropped,
                            silenceFrames = silence,
                            rmsL = newRmsL,
                            rmsR = newRmsR
                        )
                    }
                }
            }
        }
    }

    private fun releaseProjectionLocked(downgradeForeground: Boolean) {
        sourceStreamer?.clearSystemAudioProjection()
        val proj = activeProjection
        val cb = projectionCallback
        activeProjection = null
        projectionCallback = null
        if (proj != null) {
            try {
                if (cb != null) proj.unregisterCallback(cb)
            } catch (_: Throwable) {
            }
            try {
                proj.stop()
            } catch (_: Throwable) {
            }
        }
        if (downgradeForeground && _state.value.mode != AppMode.IDLE) {
            appContext?.let { ctx ->
                SyncMeshService.downgradeToPlaybackForeground(ctx)
            }
        }
    }

    private fun stopEnginesLocked() {
        calibrationJob?.cancel()
        calibrationJob = null

        telemetryJob?.cancel()
        telemetryJob = null

        releaseProjectionLocked(downgradeForeground = false)

        sourceStreamer?.stop()
        sourceStreamer = null

        leaderServer?.stop()
        leaderServer = null

        followerClient?.stopAll()
        followerClient = null

        localPlayer?.stop()
        localPlayer = null

        clockSync?.reset()
        clockSync = null
    }

    internal fun detectLocalIpv4(): String {
        var fallback: String? = null
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.orEmpty().lowercase()
                val preferred = name.startsWith("wlan") ||
                    name.startsWith("ap") ||
                    name.startsWith("swlan") ||
                    name.startsWith("eth")

                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        if (preferred) return host
                        if (fallback == null) fallback = host
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return fallback ?: ""
    }
}

/**
 * Android 15 (API 35) compliant Foreground Service maintaining audio streaming,
 * Wi-Fi low-latency/multicast locks, partial WakeLock, and safe MediaProjection promotion.
 */
class SyncMeshService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var hasProjectionType: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireSystemLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_PLAYBACK

        when (action) {
            ACTION_STOP -> {
                SyncMeshController.stopAll(this)
                stopSelfCleanly()
                return START_NOT_STICKY
            }

            ACTION_START_PLAYBACK -> {
                val statusText = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: "SyncMesh audio engine running"
                hasProjectionType = false
                startTypedForeground(
                    statusText = statusText,
                    serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            }

            ACTION_DOWNGRADE_TO_PLAYBACK -> {
                val statusText = intent?.getStringExtra(EXTRA_STATUS_TEXT)
                    ?: SyncMeshController.state.value.statusMessage
                hasProjectionType = false
                startTypedForeground(
                    statusText = statusText,
                    serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            }

            ACTION_UPDATE_NOTIFICATION -> {
                val statusText = intent?.getStringExtra(EXTRA_STATUS_TEXT)
                    ?: SyncMeshController.state.value.statusMessage
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification(statusText))
            }

            ACTION_ENABLE_PROJECTION -> {
                val resultCode = intent?.getIntExtra(EXTRA_PROJECTION_CODE, Activity.RESULT_CANCELED)
                    ?: Activity.RESULT_CANCELED
                val projectionData = intent?.let {
                    IntentCompat.getParcelableExtra(it, EXTRA_PROJECTION_DATA, Intent::class.java)
                }
                if (resultCode != Activity.RESULT_OK || projectionData == null) {
                    Log.w(TAG, "ACTION_ENABLE_PROJECTION missing valid consent payload")
                    return START_NOT_STICKY
                }

                // Android 14/15 requirement: promote foreground service type BEFORE getMediaProjection()
                hasProjectionType = true
                startTypedForeground(
                    statusText = "Capturing System Audio",
                    serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )

                try {
                    val projMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val projection = projMgr.getMediaProjection(resultCode, projectionData)
                    if (projection != null) {
                        SyncMeshController.attachMediaProjection(this, projection)
                    } else {
                        Log.e(TAG, "getMediaProjection returned null")
                        hasProjectionType = false
                        startTypedForeground(
                            statusText = SyncMeshController.state.value.statusMessage,
                            serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                        )
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to obtain MediaProjection", t)
                    hasProjectionType = false
                    startTypedForeground(
                        statusText = "System audio capture unavailable",
                        serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseSystemLocks()
        super.onDestroy()
    }

    private fun startTypedForeground(statusText: String, serviceTypes: Int) {
        val notification = buildNotification(statusText)
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                serviceTypes
            )
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed for type=$serviceTypes", t)
            if (serviceTypes != ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) {
                try {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun stopSelfCleanly() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        releaseSystemLocks()
        stopSelf()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = launchIntent?.let {
            PendingIntent.getActivity(
                this,
                0,
                it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val stopIntent = Intent(this, SyncMeshService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val modeLabel = when (SyncMeshController.state.value.mode) {
            AppMode.LEAD -> "SyncMesh Leader"
            AppMode.FOLLOW -> "SyncMesh Follower"
            AppMode.IDLE -> "SyncMesh"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(modeLabel)
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                if (contentPendingIntent != null) {
                    setContentIntent(contentPendingIntent)
                }
            }
            .addAction(0, "Stop", stopPendingIntent)
            .build()
    }

    private fun acquireSystemLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SyncMesh::AudioWakeLock").apply {
                setReferenceCounted(false)
                acquire(6L * 60L * 60L * 1000L) // 6-hour safety ceiling; released in onDestroy
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not acquire WakeLock", t)
        }

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                "SyncMesh::LowLatencyWifi"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = wm.createMulticastLock("SyncMesh::Multicast").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not acquire Wi-Fi/Multicast locks", t)
        }
    }

    private fun releaseSystemLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null

        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wifiLock = null

        try {
            multicastLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        multicastLock = null
    }

    companion object {
        private const val TAG = "SyncMeshService"
        private const val CHANNEL_ID = "syncmesh_audio_channel"
        private const val NOTIFICATION_ID = 4747

        private const val ACTION_START_PLAYBACK = "com.syncmesh.app.action.START_PLAYBACK"
        private const val ACTION_ENABLE_PROJECTION = "com.syncmesh.app.action.ENABLE_PROJECTION"
        private const val ACTION_DOWNGRADE_TO_PLAYBACK = "com.syncmesh.app.action.DOWNGRADE_TO_PLAYBACK"
        private const val ACTION_UPDATE_NOTIFICATION = "com.syncmesh.app.action.UPDATE_NOTIFICATION"
        private const val ACTION_STOP = "com.syncmesh.app.action.STOP"

        private const val EXTRA_STATUS_TEXT = "extra_status_text"
        private const val EXTRA_PROJECTION_CODE = "extra_projection_code"
        private const val EXTRA_PROJECTION_DATA = "extra_projection_data"

        fun startPlaybackForeground(context: Context, statusText: String) {
            val intent = Intent(context, SyncMeshService::class.java).apply {
                action = ACTION_START_PLAYBACK
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startProjectionForeground(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, SyncMeshService::class.java).apply {
                action = ACTION_ENABLE_PROJECTION
                putExtra(EXTRA_PROJECTION_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun downgradeToPlaybackForeground(context: Context) {
            val intent = Intent(context, SyncMeshService::class.java).apply {
                action = ACTION_DOWNGRADE_TO_PLAYBACK
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
            }
        }

        fun updateNotification(context: Context, statusText: String) {
            val intent = Intent(context, SyncMeshService::class.java).apply {
                action = ACTION_UPDATE_NOTIFICATION
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
            }
        }

        fun stopService(context: Context) {
            try {
                context.stopService(Intent(context, SyncMeshService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}

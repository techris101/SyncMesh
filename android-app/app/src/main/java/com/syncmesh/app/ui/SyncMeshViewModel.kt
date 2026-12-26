package com.syncmesh.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.service.SyncMeshController
import com.syncmesh.app.service.SyncMeshState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SyncMeshViewModel : ViewModel() {

    val uiState: StateFlow<SyncMeshState> = SyncMeshController.state

    private val _selectedNodeId = MutableStateFlow<String?>(null)
    val selectedNodeId: StateFlow<String?> = _selectedNodeId.asStateFlow()

    private val _manualIpInput = MutableStateFlow("")
    val manualIpInput: StateFlow<String> = _manualIpInput.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    fun loadCustomPresets(context: Context) {
        SyncMeshController.loadCustomPresets(context)
    }

    fun startLead(context: Context) {
        _bannerMessage.value = null
        SyncMeshController.startLead(context)
    }

    fun startFollow(context: Context) {
        _bannerMessage.value = null
        SyncMeshController.startFollow(context)
    }

    fun stopAll(context: Context) {
        _bannerMessage.value = null
        _selectedNodeId.value = null
        SyncMeshController.stopAll(context)
    }

    fun setLocalFileSource(context: Context, uri: Uri, displayName: String) {
        _bannerMessage.value = null
        SyncMeshController.setLocalFileSource(context, uri, displayName)
    }

    fun setTestToneSource() {
        _bannerMessage.value = null
        SyncMeshController.setTestToneSource()
    }

    fun enableSystemAudioCapture(context: Context, resultCode: Int, data: Intent) {
        _bannerMessage.value = null
        SyncMeshController.enableSystemAudioCapture(context, resultCode, data)
    }

    fun disableSystemAudioCapture() {
        SyncMeshController.disableSystemAudioCapture()
    }

    fun togglePlayPause() {
        SyncMeshController.togglePlayPause()
    }

    fun setPlaying(playing: Boolean) {
        SyncMeshController.setPlaying(playing)
    }

    fun connectToLeader(ip: String, tcpPort: Int = 47471) {
        val trimmed = ip.trim()
        if (trimmed.isEmpty()) return
        _manualIpInput.value = trimmed
        SyncMeshController.connectToLeader(trimmed, tcpPort)
    }

    fun disconnectFollower() {
        SyncMeshController.disconnectFollower()
    }

    fun updateNodeDsp(nodeId: String, dsp: DspConfig) {
        SyncMeshController.updateNodeDsp(nodeId, dsp)
    }

    fun updateNodeDelay(nodeId: String, delayMs: Int) {
        SyncMeshController.updateNodeDelay(nodeId, delayMs.coerceIn(-300, 300))
    }

    fun updateNodeVolume(nodeId: String, volume: Float) {
        SyncMeshController.updateNodeVolume(nodeId, volume.coerceIn(0f, 1f))
    }

    fun setMasterVolume(volume: Float) {
        SyncMeshController.setMasterVolume(volume.coerceIn(0f, 1f))
    }

    fun adjustMasterVolumeBy(delta: Float) {
        SyncMeshController.adjustMasterVolumeBy(delta)
    }

    fun setMasterTone(bassDb: Float, trebleDb: Float) {
        SyncMeshController.setMasterTone(bassDb, trebleDb)
    }

    fun startRoomCalibration(context: Context) {
        _bannerMessage.value = null
        SyncMeshController.startRoomCalibration(context)
    }

    fun cancelRoomCalibration() {
        SyncMeshController.cancelRoomCalibration()
    }

    fun clearCalibrationAlert(nodeId: String) {
        SyncMeshController.clearCalibrationAlert(nodeId)
    }

    fun applyPreset(
        presetId: String,
        swap21: Boolean? = null,
        wooferLpHz: Float? = null
    ) {
        SyncMeshController.applyPreset(presetId, swap21, wooferLpHz)
    }

    fun saveCustomPreset(context: Context, name: String) {
        val trimmed = name.trim()
        if (trimmed.isNotEmpty()) {
            SyncMeshController.saveCustomPreset(context, trimmed)
        }
    }

    fun deleteCustomPreset(context: Context, name: String) {
        SyncMeshController.deleteCustomPreset(context, name)
    }

    fun selectNode(nodeId: String) {
        _selectedNodeId.value = nodeId
    }

    fun updateManualIp(ip: String) {
        _manualIpInput.value = ip
    }

    fun showBannerMessage(message: String?) {
        _bannerMessage.value = message
    }

    fun clearBannerMessage() {
        _bannerMessage.value = null
    }
}

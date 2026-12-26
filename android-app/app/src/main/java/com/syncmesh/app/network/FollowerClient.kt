package com.syncmesh.app.network

import android.util.Log
import com.syncmesh.app.audio.SyncAudioPlayer
import com.syncmesh.app.calibration.CalibrationSignals
import com.syncmesh.app.protocol.AUDIO_PORT
import com.syncmesh.app.protocol.CONTROL_PORT
import com.syncmesh.app.protocol.DISCOVERY_PORT
import com.syncmesh.app.protocol.DiscoveredLeader
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.HEADER_SIZE
import com.syncmesh.app.protocol.PACKET_SIZE
import com.syncmesh.app.protocol.makeCalibrateAckJson
import com.syncmesh.app.protocol.makeHelloJson
import com.syncmesh.app.protocol.makePingJson
import com.syncmesh.app.protocol.nowMs
import com.syncmesh.app.protocol.unpackAudioHeader
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * SyncMesh Follower network client implementing SM01:
 *  - UDP 47470: Auto-discovers Leader beacons on LAN / mobile hotspot
 *  - TCP 47471: Sends HELLO, runs NTP-style PING/PONG clock sync, applies live DSP/delay/volume/play_state
 *  - UDP 47472: Zero-allocation SM01 3856-byte audio packet receiver -> [SyncAudioPlayer]
 */
class FollowerClient(
    private val deviceName: String,
    private val audioPlayer: SyncAudioPlayer,
    private val clockSync: ClockSync,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onLeadersChanged(leaders: List<DiscoveredLeader>)
        fun onConnectionChanged(connected: Boolean, leaderIp: String, leaderName: String, status: String)
        fun onClockUpdated(synced: Boolean, offsetMs: Long, rttMs: Float)
        fun onDelayUpdated(delayMs: Int)
        fun onVolumeUpdated(volume: Float)
        fun onDspUpdated(dsp: DspConfig)
        fun onPlayStateUpdated(playing: Boolean)
    }

    private val discoveryRunning = AtomicBoolean(false)
    private val connectionDesired = AtomicBoolean(false)
    private val udpRxRunning = AtomicBoolean(false)

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredLeader>()
    private val rxPacketsCounter = AtomicLong(0L)
    private val pingSeq = AtomicLong(0L)

    val rxPackets: Long
        get() = rxPacketsCounter.get()

    @Volatile private var targetIp: String = ""
    @Volatile private var targetTcpPort: Int = CONTROL_PORT
    @Volatile private var targetLeaderName: String = ""
    @Volatile private var tcpConnected: Boolean = false
    @Volatile private var lastExplicitPauseMs: Long = 0L
    @Volatile private var discoverySocket: DatagramSocket? = null
    @Volatile private var audioRxSocket: DatagramSocket? = null
    @Volatile private var tcpSocket: Socket? = null

    private var discoveryThread: Thread? = null
    private var udpRxThread: Thread? = null
    private var tcpThread: Thread? = null

    fun startDiscovery() {
        if (!discoveryRunning.compareAndSet(false, true)) return
        discoveryThread = Thread({ runDiscoveryLoop() }, "SyncMesh-DiscoveryRx").apply {
            isDaemon = true
            start()
        }
    }

    fun stopDiscovery() {
        if (!discoveryRunning.compareAndSet(true, false)) return
        try {
            discoverySocket?.close()
        } catch (_: Throwable) {
        }
        discoverySocket = null
        try {
            discoveryThread?.interrupt()
            discoveryThread?.join(500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        discoveryThread = null
        discoveredMap.clear()
        callbacks.onLeadersChanged(emptyList())
    }

    fun connect(ip: String, tcpPort: Int = CONTROL_PORT, leaderName: String? = null) {
        val cleanIp = ip.trim()
        if (cleanIp.isEmpty()) return

        disconnect()

        targetIp = cleanIp
        targetTcpPort = tcpPort
        targetLeaderName = leaderName?.takeIf { it.isNotBlank() }
            ?: discoveredMap[cleanIp]?.name
            ?: cleanIp

        rxPacketsCounter.set(0L)
        clockSync.reset()
        connectionDesired.set(true)

        startUdpReceiver()

        tcpThread = Thread({ runTcpSessionLoop() }, "SyncMesh-FollowerTcp").apply {
            isDaemon = true
            start()
        }
    }

    fun disconnect() {
        connectionDesired.set(false)
        try {
            tcpSocket?.close()
        } catch (_: Throwable) {
        }
        tcpSocket = null

        stopUdpReceiver()

        try {
            tcpThread?.interrupt()
            tcpThread?.join(700L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        tcpThread = null

        audioPlayer.setPlaying(false)
        clockSync.reset()
        callbacks.onClockUpdated(false, 0L, 0f)
        callbacks.onConnectionChanged(false, "", "", "Disconnected")
    }

    fun stopAll() {
        disconnect()
        stopDiscovery()
    }

    private fun startUdpReceiver() {
        if (!udpRxRunning.compareAndSet(false, true)) return
        udpRxThread = Thread({ runUdpAudioRxLoop() }, "SyncMesh-FollowerAudioRx").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopUdpReceiver() {
        if (!udpRxRunning.compareAndSet(true, false)) return
        try {
            audioRxSocket?.close()
        } catch (_: Throwable) {
        }
        audioRxSocket = null
        try {
            udpRxThread?.interrupt()
            udpRxThread?.join(500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        udpRxThread = null
    }

    private fun runDiscoveryLoop() {
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 1000
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to bind discovery port $DISCOVERY_PORT", t)
            discoveryRunning.set(false)
            return
        }
        discoverySocket = sock

        val buf = ByteArray(2048)
        val packet = DatagramPacket(buf, buf.size)

        while (discoveryRunning.get()) {
            try {
                packet.setData(buf, 0, buf.size)
                sock.receive(packet)
                val ip = packet.address?.hostAddress ?: continue
                val text = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8).trim()
                val obj = try {
                    JSONObject(text)
                } catch (_: Throwable) {
                    continue
                }
                if (!"BEACON".equals(obj.optString("type", ""), ignoreCase = true)) continue

                val name = obj.optString("name", ip).ifBlank { ip }
                val tcpPort = obj.optInt("tcp_port", CONTROL_PORT).coerceIn(1024, 65535)
                val udpPort = obj.optInt("udp_port", AUDIO_PORT).coerceIn(1024, 65535)
                val now = nowMs()

                discoveredMap[ip] = DiscoveredLeader(
                    ip = ip,
                    name = name,
                    tcpPort = tcpPort,
                    udpPort = udpPort,
                    lastSeenMs = now
                )
                pruneAndPublishLeaders(now)
            } catch (_: SocketTimeoutException) {
                pruneAndPublishLeaders(nowMs())
            } catch (t: Throwable) {
                if (discoveryRunning.get()) {
                    Log.d(TAG, "Discovery receive error: ${t.message}")
                }
            }
        }
    }

    private fun pruneAndPublishLeaders(now: Long) {
        val iterator = discoveredMap.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.lastSeenMs > LEADER_STALE_MS) {
                iterator.remove()
            }
        }
        val list = discoveredMap.values.sortedBy { it.name.lowercase() }
        callbacks.onLeadersChanged(list)
    }

    private fun runUdpAudioRxLoop() {
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                try {
                    receiveBufferSize = 256 * 1024
                } catch (_: Throwable) {
                }
                soTimeout = 1000
                bind(InetSocketAddress(AUDIO_PORT))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to bind audio UDP port $AUDIO_PORT", t)
            udpRxRunning.set(false)
            return
        }
        audioRxSocket = sock

        val recvBuf = ByteArray(PACKET_SIZE + 64)
        val datagram = DatagramPacket(recvBuf, recvBuf.size)
        val header = LongArray(3)

        while (udpRxRunning.get()) {
            try {
                datagram.setData(recvBuf, 0, recvBuf.size)
                sock.receive(datagram)
                if (unpackAudioHeader(recvBuf, datagram.length, header)) {
                    rxPacketsCounter.incrementAndGet()
                    // Self-heal: if valid SM01 frames arrive from our connected Leader (outside an
                    // explicit pause cooldown), ensure playback is active even if PLAY_STATE raced.
                    if (!audioPlayer.isPlaying() &&
                        tcpConnected &&
                        clockSync.isSynced &&
                        (nowMs() - lastExplicitPauseMs) > 1000L
                    ) {
                        audioPlayer.setPlaying(true)
                        callbacks.onPlayStateUpdated(true)
                    }
                    if (clockSync.isSynced) {
                        audioPlayer.enqueueFrame(
                            seq = header[0],
                            playAtLeaderMs = header[1],
                            srcBytes = recvBuf,
                            offset = HEADER_SIZE,
                            length = header[2].toInt()
                        )
                    }
                }
            } catch (_: SocketTimeoutException) {
                // Periodic wakeup to check udpRxRunning
            } catch (t: Throwable) {
                if (udpRxRunning.get()) {
                    Log.d(TAG, "UDP audio receive error: ${t.message}")
                }
            }
        }
    }

    private fun runTcpSessionLoop() {
        while (connectionDesired.get()) {
            val ip = targetIp
            val port = targetTcpPort
            val leaderLabel = discoveredMap[ip]?.name ?: targetLeaderName.ifBlank { ip }

            callbacks.onConnectionChanged(false, ip, leaderLabel, "Connecting to $ip:$port...")

            var sock: Socket? = null
            var pingThread: Thread? = null

            try {
                sock = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(ip, port), TCP_CONNECT_TIMEOUT_MS)
                }
                tcpSocket = sock

                val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                val writeLock = Any()

                fun sendLine(json: String): Boolean {
                    synchronized(writeLock) {
                        return try {
                            writer.write(json)
                            writer.write("\n")
                            writer.flush()
                            true
                        } catch (_: Throwable) {
                            false
                        }
                    }
                }

                // Handshake
                if (!sendLine(makeHelloJson(name = deviceName, platform = "android", udpPort = AUDIO_PORT))) {
                    throw IllegalStateException("Failed to send HELLO")
                }

                tcpConnected = true
                callbacks.onConnectionChanged(true, ip, leaderLabel, "Connected to $leaderLabel")

                val sessionAlive = AtomicBoolean(true)
                pingThread = Thread({
                    var burstRemaining = INITIAL_PING_BURST
                    while (connectionDesired.get() && sessionAlive.get()) {
                        val seq = pingSeq.incrementAndGet()
                        val rttToReport = if (clockSync.isSynced) clockSync.bestRttMs else null
                        val t1 = nowMs()
                        if (!sendLine(makePingJson(seq = seq, t1 = t1, rttMs = rttToReport))) {
                            break
                        }
                        val sleepMs = if (burstRemaining > 0) {
                            burstRemaining--
                            INITIAL_PING_INTERVAL_MS
                        } else {
                            STEADY_PING_INTERVAL_MS
                        }
                        try {
                            Thread.sleep(sleepMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }, "SyncMesh-FollowerPing").apply {
                    isDaemon = true
                    start()
                }

                while (connectionDesired.get() && !sock.isClosed) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    handleServerMessage(trimmed, ::sendLine)
                }

                sessionAlive.set(false)
            } catch (t: Throwable) {
                if (connectionDesired.get()) {
                    Log.d(TAG, "TCP connection error with $ip:$port: ${t.message}")
                }
            } finally {
                try {
                    pingThread?.interrupt()
                    pingThread?.join(300L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                try {
                    sock?.close()
                } catch (_: Throwable) {
                }
                tcpSocket = null
                tcpConnected = false
                audioPlayer.setPlaying(false)
                clockSync.reset()
                callbacks.onClockUpdated(false, 0L, 0f)
            }

            if (connectionDesired.get()) {
                callbacks.onConnectionChanged(false, ip, leaderLabel, "Reconnecting to $ip...")
                try {
                    Thread.sleep(RECONNECT_BACKOFF_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun handleServerMessage(line: String, sendLine: (String) -> Boolean) {
        val t4 = nowMs()
        val obj = try {
            JSONObject(line)
        } catch (_: Throwable) {
            return
        }

        when (obj.optString("type", "").uppercase()) {
            "PONG" -> {
                val t1 = obj.optLong("t1", 0L)
                val t2 = obj.optLong("t2", 0L)
                val t3 = obj.optLong("t3", 0L)
                if (clockSync.recordPong(t1 = t1, t2 = t2, t3 = t3, t4 = t4)) {
                    callbacks.onClockUpdated(
                        synced = clockSync.isSynced,
                        offsetMs = clockSync.offsetMsLong,
                        rttMs = clockSync.bestRttMs
                    )
                }
            }
            "SET_DELAY" -> {
                val delay = obj.optInt("delay_ms", 0).coerceIn(-300, 300)
                audioPlayer.setDelayMs(delay)
                callbacks.onDelayUpdated(delay)
            }
            "SET_VOLUME" -> {
                val raw = obj.optDouble("volume", 1.0)
                val vol = if (raw.isFinite()) raw.toFloat().coerceIn(0f, 1f) else 1.0f
                audioPlayer.setVolume(vol)
                callbacks.onVolumeUpdated(vol)
            }
            "PLAY_STATE" -> {
                val playing = obj.optBoolean("playing", false)
                if (!playing) {
                    lastExplicitPauseMs = nowMs()
                }
                audioPlayer.setPlaying(playing)
                callbacks.onPlayStateUpdated(playing)
            }
            "SET_DSP" -> {
                val dsp = DspConfig.fromJson(obj)
                audioPlayer.setDsp(dsp)
                callbacks.onDspUpdated(dsp)
            }
            "CALIBRATE" -> {
                val action = obj.optString("action", "").lowercase()
                when (action) {
                    "chirp" -> {
                        val durationMs = obj.optInt("duration_ms", 250).coerceIn(50, 1000)
                        val freqStart = obj.optInt("freq_start", 300).coerceIn(50, 10000)
                        val freqEnd = obj.optInt("freq_end", 3500).coerceIn(100, 18000)
                        val rawGain = obj.optDouble("gain", 0.7)
                        val gain = if (rawGain.isFinite()) rawGain.toFloat().coerceIn(0.05f, 1f) else 0.7f
                        lastExplicitPauseMs = nowMs()
                        audioPlayer.setPlaying(false)
                        callbacks.onPlayStateUpdated(false)
                        val pcm = CalibrationSignals.generateChirpPcm16Stereo(
                            durationMs = durationMs,
                            freqStartHz = freqStart.toDouble(),
                            freqEndHz = freqEnd.toDouble(),
                            gain = gain
                        )
                        val playAtLocalMs = audioPlayer.playCalibrationPcm(pcm)
                        val leaderEstMs = playAtLocalMs - clockSync.offsetMsLong
                        sendLine(makeCalibrateAckJson("chirp", playAtLocalMs, leaderEstMs))
                    }
                    "tone" -> {
                        val freqHz = obj.optInt("freq_hz", 1000).coerceIn(30, 16000)
                        val durationMs = obj.optInt("duration_ms", 300).coerceIn(50, 1500)
                        val rawGain = obj.optDouble("gain", 0.5)
                        val gain = if (rawGain.isFinite()) rawGain.toFloat().coerceIn(0.05f, 1f) else 0.5f
                        lastExplicitPauseMs = nowMs()
                        audioPlayer.setPlaying(false)
                        callbacks.onPlayStateUpdated(false)
                        val pcm = CalibrationSignals.generateTonePcm16Stereo(
                            freqHz = freqHz.toDouble(),
                            durationMs = durationMs,
                            gain = gain
                        )
                        val playAtLocalMs = audioPlayer.playCalibrationPcm(pcm)
                        val leaderEstMs = playAtLocalMs - clockSync.offsetMsLong
                        sendLine(makeCalibrateAckJson("tone", playAtLocalMs, leaderEstMs, freqHz))
                    }
                    "stop" -> {
                        audioPlayer.stopCalibrationAudio()
                    }
                }
            }
            else -> {
                // Ignore unknown message types for SM01 forward compatibility
            }
        }
    }

    companion object {
        private const val TAG = "FollowerClient"
        private const val LEADER_STALE_MS = 6000L
        private const val TCP_CONNECT_TIMEOUT_MS = 4000
        private const val INITIAL_PING_BURST = 5
        private const val INITIAL_PING_INTERVAL_MS = 100L
        private const val STEADY_PING_INTERVAL_MS = 1500L
        private const val RECONNECT_BACKOFF_MS = 1500L
    }
}

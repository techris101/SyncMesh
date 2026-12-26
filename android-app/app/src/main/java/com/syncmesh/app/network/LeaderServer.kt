package com.syncmesh.app.network

import android.util.Log
import com.syncmesh.app.protocol.AUDIO_PORT
import com.syncmesh.app.protocol.CONTROL_PORT
import com.syncmesh.app.protocol.DISCOVERY_PORT
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.NodeUiState
import com.syncmesh.app.protocol.PACKET_SIZE
import com.syncmesh.app.protocol.makeBeaconJson
import com.syncmesh.app.protocol.makePlayStateJson
import com.syncmesh.app.protocol.makePongJson
import com.syncmesh.app.protocol.makeSetDelayJson
import com.syncmesh.app.protocol.makeSetDspJson
import com.syncmesh.app.protocol.makeSetVolumeJson
import com.syncmesh.app.protocol.nowMs
import com.syncmesh.app.protocol.packAudioPacket
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * SyncMesh Leader network server implementing SM01:
 *  - UDP 47470: 1 Hz discovery beacon across 255.255.255.255 and every active IPv4 subnet broadcast
 *  - TCP 47471: Control server (HELLO, NTP PING/PONG, SET_DELAY, SET_VOLUME, PLAY_STATE, SET_DSP)
 *  - UDP 47472: Zero-allocation SM01 3856-byte audio frame fanout to all connected followers
 */
class LeaderServer(
    private val leaderName: String,
    private val initialPlayingProvider: () -> Boolean,
    private val initialFollowerDspProvider: (followerIndex: Int) -> DspConfig,
    private val onFollowersChanged: () -> Unit,
    private val onError: (String) -> Unit = {}
) {
    class FollowerSession(
        val id: String,
        val ip: String,
        val socket: Socket,
        private val writer: BufferedWriter
    ) {
        private val closed = AtomicBoolean(false)
        private val outboundQueue = LinkedBlockingQueue<String>(256)
        private val writerThread: Thread

        @Volatile var name: String = "Follower ($ip)"
        @Volatile var platform: String = "unknown"
        @Volatile var udpPort: Int = AUDIO_PORT
        @Volatile var udpTarget: InetSocketAddress = InetSocketAddress(ip, AUDIO_PORT)
        @Volatile var delayMs: Int = 0
        @Volatile var volume: Float = 1.0f
        @Volatile var dsp: DspConfig = DspConfig()
        @Volatile var rttMs: Float = 0f

        init {
            writerThread = Thread({
                try {
                    while (!closed.get() && !socket.isClosed) {
                        val line = outboundQueue.take()
                        if (line === SENTINEL_CLOSE || closed.get()) break
                        writer.write(line)
                        writer.write("\n")
                        writer.flush()
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (t: Throwable) {
                    if (!closed.get()) {
                        Log.d(TAG, "TCP write ended for $id ($ip): ${t.message}")
                    }
                } finally {
                    closeQuietly()
                }
            }, "SyncMesh-FollowerTx-$id").apply {
                isDaemon = true
                start()
            }
        }

        /**
         * Non-blocking thread-safe enqueue so UI-thread calls (Play/Pause, DSP, Delay, Volume, Presets)
         * NEVER trigger NetworkOnMainThreadException on Android.
         */
        fun sendLine(json: String): Boolean {
            if (closed.get() || socket.isClosed) return false
            if (!outboundQueue.offer(json)) {
                // Drop oldest queued control message if backpressured so latest DSP/state always wins
                outboundQueue.poll()
                return outboundQueue.offer(json)
            }
            return true
        }

        fun closeQuietly() {
            if (closed.compareAndSet(false, true)) {
                outboundQueue.clear()
                outboundQueue.offer(SENTINEL_CLOSE)
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
                if (Thread.currentThread() !== writerThread) {
                    writerThread.interrupt()
                }
            }
        }

        companion object {
            private val SENTINEL_CLOSE = "__SYNCMESH_CLOSE__"
        }

        fun toNodeUiState(): NodeUiState = NodeUiState(
            id = id,
            name = name,
            platform = platform,
            isLeader = false,
            ip = ip,
            delayMs = delayMs,
            volume = volume,
            dsp = dsp,
            rttMs = rttMs,
            rmsL = 0f,
            rmsR = 0f
        )
    }

    private val running = AtomicBoolean(false)
    private val sessionSeq = AtomicInteger(0)
    private val sessions = ConcurrentHashMap<String, FollowerSession>()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var audioSocket: DatagramSocket? = null
    @Volatile private var beaconSocket: DatagramSocket? = null

    private var acceptThread: Thread? = null
    private var beaconThread: Thread? = null

    // Pre-allocated audio packet buffer used only on the single streamer thread
    private val audioSendLock = Any()
    private val audioPacketBuf = ByteArray(PACKET_SIZE)
    private val audioDatagram = DatagramPacket(audioPacketBuf, PACKET_SIZE)

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            audioSocket = DatagramSocket().apply {
                try {
                    sendBufferSize = 256 * 1024
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to open leader UDP audio socket", t)
            onError("Audio socket error: ${t.message}")
            stop()
            return
        }

        acceptThread = Thread({ runTcpAcceptLoop() }, "SyncMesh-LeaderTcpAccept").apply {
            isDaemon = true
            start()
        }

        beaconThread = Thread({ runBeaconLoop() }, "SyncMesh-LeaderBeacon").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null

        try {
            beaconSocket?.close()
        } catch (_: Throwable) {
        }
        beaconSocket = null

        try {
            audioSocket?.close()
        } catch (_: Throwable) {
        }
        audioSocket = null

        for (session in sessions.values) {
            session.closeQuietly()
        }
        sessions.clear()

        try {
            acceptThread?.interrupt()
            beaconThread?.interrupt()
            acceptThread?.join(500L)
            beaconThread?.join(500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        acceptThread = null
        beaconThread = null
        onFollowersChanged()
    }

    fun broadcastAudioFrame(seq: Long, playAtLeaderMs: Long, pcmBytes: ByteArray) {
        val sock = audioSocket ?: return
        if (!running.get() || sessions.isEmpty()) return

        synchronized(audioSendLock) {
            packAudioPacket(seq, playAtLeaderMs, pcmBytes, audioPacketBuf)
            for (session in sessions.values) {
                try {
                    audioDatagram.socketAddress = session.udpTarget
                    audioDatagram.setData(audioPacketBuf, 0, PACKET_SIZE)
                    sock.send(audioDatagram)
                } catch (_: Throwable) {
                    // Ignore transient per-peer UDP errors so other peers keep streaming smoothly
                }
            }
        }
    }

    fun broadcastPlayState(playing: Boolean) {
        val msg = makePlayStateJson(playing)
        for (session in sessions.values) {
            session.sendLine(msg)
        }
    }

    fun updateDelay(nodeId: String, delayMs: Int) {
        val clamped = delayMs.coerceIn(-300, 300)
        val session = sessions[nodeId] ?: return
        session.delayMs = clamped
        session.sendLine(makeSetDelayJson(clamped))
        onFollowersChanged()
    }

    fun updateVolume(nodeId: String, volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        val session = sessions[nodeId] ?: return
        session.volume = clamped
        session.sendLine(makeSetVolumeJson(clamped))
        onFollowersChanged()
    }

    fun updateDsp(nodeId: String, dsp: DspConfig) {
        val norm = dsp.normalized()
        val session = sessions[nodeId] ?: return
        session.dsp = norm
        session.sendLine(makeSetDspJson(norm))
        onFollowersChanged()
    }

    fun applyDspToAllFollowers(dspProvider: (followerIndex: Int) -> DspConfig) {
        val ordered = sessions.values.sortedBy { it.id }
        ordered.forEachIndexed { idx, session ->
            val norm = dspProvider(idx).normalized()
            session.dsp = norm
            session.sendLine(makeSetDspJson(norm))
        }
        onFollowersChanged()
    }

    fun getFollowerNodes(): List<NodeUiState> {
        return sessions.values
            .sortedBy { it.id }
            .map { it.toNodeUiState() }
    }

    fun firstFollowerDsp(): DspConfig? {
        return sessions.values.minByOrNull { it.id }?.dsp
    }

    private fun runTcpAcceptLoop() {
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(CONTROL_PORT))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to bind Leader TCP port $CONTROL_PORT", t)
            onError("Cannot bind port $CONTROL_PORT: ${t.message}")
            return
        }
        serverSocket = ss

        while (running.get()) {
            try {
                val clientSocket = ss.accept()
                clientSocket.tcpNoDelay = true
                handleNewClient(clientSocket)
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "TCP accept loop error", t)
                }
            }
        }
    }

    private fun handleNewClient(socket: Socket) {
        val ip = socket.inetAddress?.hostAddress ?: "0.0.0.0"
        val id = "follower-${sessionSeq.incrementAndGet()}"
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
        val session = FollowerSession(id = id, ip = ip, socket = socket, writer = writer)

        val followerIdx = sessions.size
        session.dsp = initialFollowerDspProvider(followerIdx).normalized()
        sessions[id] = session
        onFollowersChanged()

        Thread({
            try {
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                // Push initial state immediately (and again after HELLO so late listeners stay synced)
                pushInitialState(session)

                while (running.get() && !socket.isClosed) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    handleClientMessage(session, trimmed)
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.d(TAG, "Follower ${session.name} ($ip) disconnected: ${t.message}")
                }
            } finally {
                sessions.remove(id)
                session.closeQuietly()
                onFollowersChanged()
            }
        }, "SyncMesh-Follower-$id").apply {
            isDaemon = true
            start()
        }
    }

    private fun pushInitialState(session: FollowerSession) {
        session.sendLine(makeSetDelayJson(session.delayMs))
        session.sendLine(makeSetVolumeJson(session.volume))
        session.sendLine(makeSetDspJson(session.dsp))
        session.sendLine(makePlayStateJson(initialPlayingProvider()))
    }

    private fun handleClientMessage(session: FollowerSession, line: String) {
        val obj = try {
            JSONObject(line)
        } catch (_: Throwable) {
            return
        }
        when (obj.optString("type", "").uppercase()) {
            "HELLO" -> {
                val peerName = obj.optString("name", "").trim()
                if (peerName.isNotEmpty()) {
                    session.name = peerName
                }
                val platform = obj.optString("platform", "unknown").trim()
                if (platform.isNotEmpty()) {
                    session.platform = platform
                }
                val udpPort = obj.optInt("udp_port", AUDIO_PORT).coerceIn(1024, 65535)
                session.udpPort = udpPort
                session.udpTarget = InetSocketAddress(session.ip, udpPort)
                pushInitialState(session)
                onFollowersChanged()
            }
            "PING" -> {
                val t2 = nowMs()
                val seq = obj.optLong("seq", 0L)
                val t1 = obj.optLong("t1", 0L)
                val t3 = nowMs()
                session.sendLine(makePongJson(seq = seq, t1 = t1, t2 = t2, t3 = t3))

                if (obj.has("rtt_ms") && !obj.isNull("rtt_ms")) {
                    val reportedRtt = obj.optDouble("rtt_ms", -1.0)
                    if (reportedRtt.isFinite() && reportedRtt >= 0.0) {
                        session.rttMs = reportedRtt.toFloat()
                    }
                }
            }
            else -> {
                // Ignore unknown message types for SM01 forward compatibility
            }
        }
    }

    private fun runBeaconLoop() {
        val sock = try {
            DatagramSocket().apply {
                broadcast = true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to open beacon UDP socket", t)
            return
        }
        beaconSocket = sock

        val payload = makeBeaconJson(
            name = leaderName,
            tcpPort = CONTROL_PORT,
            udpPort = AUDIO_PORT
        ).toByteArray(StandardCharsets.UTF_8)

        while (running.get()) {
            val targets = collectBroadcastAddresses()
            for (addr in targets) {
                try {
                    val pkt = DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT)
                    sock.send(pkt)
                } catch (_: Throwable) {
                    // Best-effort across interfaces (some cellular/VPN interfaces disallow broadcast)
                }
            }
            try {
                Thread.sleep(BEACON_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
    }

    private fun collectBroadcastAddresses(): Set<InetAddress> {
        val addrs = LinkedHashSet<InetAddress>()
        try {
            addrs.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Throwable) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return addrs
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ifa in nif.interfaceAddresses) {
                    val hostAddr = ifa.address
                    if (hostAddr is Inet4Address && !hostAddr.isLoopbackAddress) {
                        val bcast = ifa.broadcast
                        if (bcast != null) {
                            addrs.add(bcast)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return addrs
    }

    companion object {
        private const val TAG = "LeaderServer"
        private const val BEACON_INTERVAL_MS = 1000L
    }
}

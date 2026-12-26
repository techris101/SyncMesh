package com.syncmesh.app.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.round
import kotlin.math.roundToInt

// Network Ports
const val DISCOVERY_PORT = 47470
const val CONTROL_PORT = 47471
const val AUDIO_PORT = 47472

// Audio Stream Constants
const val SAMPLE_RATE = 48000
const val CHANNELS = 2
const val FRAME_MS = 20L
const val FRAME_SAMPLES = 960
const val FRAME_BYTES = 3840 // 960 frames * 2 channels * 2 bytes (PCM16)
const val HEADER_SIZE = 16
const val PACKET_SIZE = 3856 // 16-byte SM01 header + 3840-byte payload
const val LEAD_BUFFER_MS = 250L
const val EQ_Q = 1.41

val PACKET_MAGIC: ByteArray = byteArrayOf(
    'S'.code.toByte(),
    'M'.code.toByte(),
    '0'.code.toByte(),
    '1'.code.toByte()
)

/**
 * Monotonic millisecond clock provider.
 * Uses System.nanoTime() so it is immune to wall-clock jumps and works identically
 * on both Android devices and JVM unit tests without Android framework mocks.
 */
@Volatile
var clockProvider: () -> Long = { System.nanoTime() / 1_000_000L }

fun nowMs(): Long = clockProvider()

enum class ChannelMode {
    STEREO,
    LEFT_ONLY,
    RIGHT_ONLY,
    MONO_SUM,
    WIDE_360;

    companion object {
        fun fromWire(value: String?): ChannelMode {
            if (value.isNullOrBlank()) return STEREO
            return entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) } ?: STEREO
        }
    }
}

enum class AppMode {
    IDLE,
    LEAD,
    FOLLOW
}

enum class LeadSourceType {
    FILE,
    SYSTEM_AUDIO,
    TEST_TONE
}

data class DspConfig(
    val channelMode: ChannelMode = ChannelMode.STEREO,
    val stereoWidth: Float = 1.0f,
    val invertPhase: Boolean = false,
    val eqGainsDb: List<Float> = List(10) { 0f },
    val hpHz: Float = 0f,
    val lpHz: Float = 0f,
    val limiter: Boolean = true
) {
    fun normalized(): DspConfig {
        val gains = List(10) { idx ->
            val raw = eqGainsDb.getOrElse(idx) { 0f }
            val clamped = if (raw.isFinite()) raw.coerceIn(-12f, 12f) else 0f
            (clamped * 100f).roundToInt() / 100f
        }
        val safeWidth = if (stereoWidth.isFinite()) {
            (stereoWidth.coerceIn(0f, 2f) * 100f).roundToInt() / 100f
        } else {
            1.0f
        }
        val safeHp = if (!hpHz.isFinite() || hpHz <= 0f) {
            0f
        } else {
            (hpHz.coerceIn(15f, 18000f) * 10f).roundToInt() / 10f
        }
        val safeLp = if (!lpHz.isFinite() || lpHz <= 0f) {
            0f
        } else {
            (lpHz.coerceIn(40f, 20000f) * 10f).roundToInt() / 10f
        }
        return DspConfig(
            channelMode = channelMode,
            stereoWidth = safeWidth,
            invertPhase = invertPhase,
            eqGainsDb = gains,
            hpHz = safeHp,
            lpHz = safeLp,
            limiter = limiter
        )
    }

    fun toJson(): JSONObject {
        val c = normalized()
        val gainsArray = JSONArray()
        for (g in c.eqGainsDb) {
            gainsArray.put(round(g.toDouble() * 100.0) / 100.0)
        }
        return JSONObject().apply {
            put("channel_mode", c.channelMode.name)
            put("stereo_width", round(c.stereoWidth.toDouble() * 100.0) / 100.0)
            put("invert_phase", c.invertPhase)
            put("eq_gains_db", gainsArray)
            put("hp_hz", round(c.hpHz.toDouble() * 10.0) / 10.0)
            put("lp_hz", round(c.lpHz.toDouble() * 10.0) / 10.0)
            put("limiter", c.limiter)
        }
    }

    fun toSetDspJson(): JSONObject = toJson().put("type", "SET_DSP")

    companion object {
        private fun optFiniteFloat(obj: JSONObject, key: String, default: Float): Float {
            if (!obj.has(key) || obj.isNull(key)) return default
            val v = obj.optDouble(key, default.toDouble())
            return if (v.isNaN() || v.isInfinite()) default else v.toFloat()
        }

        fun fromJson(obj: JSONObject): DspConfig {
            val mode = ChannelMode.fromWire(obj.optString("channel_mode", "STEREO"))
            val width = optFiniteFloat(obj, "stereo_width", 1.0f)
            val invert = obj.optBoolean("invert_phase", false)
            val hp = optFiniteFloat(obj, "hp_hz", 0f)
            val lp = optFiniteFloat(obj, "lp_hz", 0f)
            val lim = obj.optBoolean("limiter", true)

            val arr = obj.optJSONArray("eq_gains_db")
            val gains = List(10) { idx ->
                if (arr != null && idx < arr.length()) {
                    val v = arr.optDouble(idx, 0.0)
                    if (v.isNaN() || v.isInfinite()) 0f else v.toFloat()
                } else {
                    0f
                }
            }

            return DspConfig(
                channelMode = mode,
                stereoWidth = width,
                invertPhase = invert,
                eqGainsDb = gains,
                hpHz = hp,
                lpHz = lp,
                limiter = lim
            ).normalized()
        }
    }
}

data class DiscoveredLeader(
    val ip: String,
    val name: String,
    val tcpPort: Int = CONTROL_PORT,
    val udpPort: Int = AUDIO_PORT,
    val lastSeenMs: Long = 0L
)

data class NodeUiState(
    val id: String,
    val name: String,
    val platform: String,
    val isLeader: Boolean,
    val ip: String,
    val delayMs: Int = 0,
    val volume: Float = 1.0f,
    val dsp: DspConfig = DspConfig(),
    val rttMs: Float = 0f,
    val rmsL: Float = 0f,
    val rmsR: Float = 0f
)

data class CustomPreset(
    val name: String,
    val leaderDsp: DspConfig,
    val followerDsp: DspConfig
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("leader_dsp", leaderDsp.toJson())
        put("follower_dsp", followerDsp.toJson())
    }

    companion object {
        fun fromJson(obj: JSONObject): CustomPreset? {
            val presetName = obj.optString("name", "").trim()
            if (presetName.isEmpty()) return null
            val leaderObj = obj.optJSONObject("leader_dsp") ?: JSONObject()
            val followerObj = obj.optJSONObject("follower_dsp") ?: JSONObject()
            return CustomPreset(
                name = presetName,
                leaderDsp = DspConfig.fromJson(leaderObj),
                followerDsp = DspConfig.fromJson(followerObj)
            )
        }
    }
}

object SyncMeshPresets {
    val EQ_BANDS_HZ: IntArray = intArrayOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

    /** NR-4017 soundbar: WIDE_360 (1.4), HP 130 Hz, +2 dB @ 2k/4k/8k Hz, limiter ON. */
    fun nr4017Bar(): DspConfig = DspConfig(
        channelMode = ChannelMode.WIDE_360,
        stereoWidth = 1.4f,
        invertPhase = false,
        eqGainsDb = listOf(0f, 0f, 0f, 0f, 0f, 0f, 2f, 2f, 2f, 0f),
        hpHz = 130f,
        lpHz = 0f,
        limiter = true
    )

    /** BoomBest woofer: MONO_SUM, HP 40 Hz, LP 250 Hz (adjustable), +4 dB @ 62 Hz, +3 dB @ 125 Hz. */
    fun boomBestWoofer(lpHz: Float = 250f): DspConfig = DspConfig(
        channelMode = ChannelMode.MONO_SUM,
        stereoWidth = 1.0f,
        invertPhase = false,
        eqGainsDb = listOf(0f, 4f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
        hpHz = 40f,
        lpHz = lpHz,
        limiter = true
    ).normalized()

    /** 360 Party Mode: WIDE_360 (1.5) with subtle bass & air lift. */
    fun party360(): DspConfig = DspConfig(
        channelMode = ChannelMode.WIDE_360,
        stereoWidth = 1.5f,
        invertPhase = false,
        eqGainsDb = listOf(1.5f, 2.5f, 1.5f, 0f, 0f, 0f, 1f, 1.5f, 2f, 2.5f),
        hpHz = 0f,
        lpHz = 0f,
        limiter = true
    )

    /** Pure flat passthrough with soft-clip limiter safety. */
    fun flat(): DspConfig = DspConfig()
}

data class AudioPacket(
    val seq: Long,
    val playAtLeaderMs: Long,
    val pcmBytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioPacket) return false
        return seq == other.seq &&
            playAtLeaderMs == other.playAtLeaderMs &&
            pcmBytes.contentEquals(other.pcmBytes)
    }

    override fun hashCode(): Int {
        var result = seq.hashCode()
        result = 31 * result + playAtLeaderMs.hashCode()
        result = 31 * result + pcmBytes.contentHashCode()
        return result
    }
}

/**
 * Pack a 16-byte SM01 big-endian header + 3840-byte little-endian PCM16 stereo payload.
 * Pass a pre-allocated [outPacket] of size [PACKET_SIZE] in hot streaming loops for zero allocations.
 */
fun packAudioPacket(
    seq: Long,
    playAtLeaderMs: Long,
    pcmBytes: ByteArray,
    outPacket: ByteArray = ByteArray(PACKET_SIZE)
): ByteArray {
    require(outPacket.size >= PACKET_SIZE) { "outPacket must be at least $PACKET_SIZE bytes" }
    outPacket[0] = PACKET_MAGIC[0]
    outPacket[1] = PACKET_MAGIC[1]
    outPacket[2] = PACKET_MAGIC[2]
    outPacket[3] = PACKET_MAGIC[3]

    val bb = ByteBuffer.wrap(outPacket, 4, 12).order(ByteOrder.BIG_ENDIAN)
    bb.putInt((seq and 0xFFFFFFFFL).toInt())
    bb.putLong(playAtLeaderMs)

    val copyLen = minOf(pcmBytes.size, FRAME_BYTES)
    System.arraycopy(pcmBytes, 0, outPacket, HEADER_SIZE, copyLen)
    if (copyLen < FRAME_BYTES) {
        outPacket.fill(0, HEADER_SIZE + copyLen, PACKET_SIZE)
    }
    return outPacket
}

/**
 * Zero-allocation header validation & parser for hot UDP receive loops.
 * Writes [outHeader][0] = uint32 seq as Long, [outHeader][1] = int64 playAtLeaderMs.
 */
fun unpackAudioHeader(data: ByteArray, length: Int, outHeader: LongArray): Boolean {
    if (length != PACKET_SIZE || data.size < PACKET_SIZE || outHeader.size < 2) return false
    if (data[0] != PACKET_MAGIC[0] ||
        data[1] != PACKET_MAGIC[1] ||
        data[2] != PACKET_MAGIC[2] ||
        data[3] != PACKET_MAGIC[3]
    ) {
        return false
    }
    val seq = ((data[4].toLong() and 0xFFL) shl 24) or
        ((data[5].toLong() and 0xFFL) shl 16) or
        ((data[6].toLong() and 0xFFL) shl 8) or
        (data[7].toLong() and 0xFFL)
    val playAt = ((data[8].toLong() and 0xFFL) shl 56) or
        ((data[9].toLong() and 0xFFL) shl 48) or
        ((data[10].toLong() and 0xFFL) shl 40) or
        ((data[11].toLong() and 0xFFL) shl 32) or
        ((data[12].toLong() and 0xFFL) shl 24) or
        ((data[13].toLong() and 0xFFL) shl 16) or
        ((data[14].toLong() and 0xFFL) shl 8) or
        (data[15].toLong() and 0xFFL)
    outHeader[0] = seq
    outHeader[1] = playAt
    return true
}

/**
 * Unpack an SM01 UDP datagram into [AudioPacket], or null if length or magic is invalid.
 */
fun unpackAudioPacket(data: ByteArray, length: Int = data.size): AudioPacket? {
    val header = LongArray(2)
    if (!unpackAudioHeader(data, length, header)) return null
    val pcm = ByteArray(FRAME_BYTES)
    System.arraycopy(data, HEADER_SIZE, pcm, 0, FRAME_BYTES)
    return AudioPacket(seq = header[0], playAtLeaderMs = header[1], pcmBytes = pcm)
}

fun makeBeaconJson(
    name: String,
    tcpPort: Int = CONTROL_PORT,
    udpPort: Int = AUDIO_PORT
): String = JSONObject().apply {
    put("type", "BEACON")
    put("name", name)
    put("tcp_port", tcpPort)
    put("udp_port", udpPort)
    put("sample_rate", SAMPLE_RATE)
    put("channels", CHANNELS)
}.toString()

fun makeHelloJson(
    name: String,
    platform: String = "android",
    udpPort: Int = AUDIO_PORT
): String = JSONObject().apply {
    put("type", "HELLO")
    put("name", name)
    put("platform", platform)
    put("udp_port", udpPort)
}.toString()

fun makePingJson(seq: Long, t1: Long, rttMs: Float? = null): String = JSONObject().apply {
    put("type", "PING")
    put("seq", seq)
    put("t1", t1)
    if (rttMs != null && rttMs.isFinite() && rttMs >= 0f) {
        put("rtt_ms", round(rttMs.toDouble() * 10.0) / 10.0)
    }
}.toString()

fun makePongJson(seq: Long, t1: Long, t2: Long, t3: Long): String = JSONObject().apply {
    put("type", "PONG")
    put("seq", seq)
    put("t1", t1)
    put("t2", t2)
    put("t3", t3)
}.toString()

fun makeSetDelayJson(delayMs: Int): String = JSONObject().apply {
    put("type", "SET_DELAY")
    put("delay_ms", delayMs.coerceIn(-300, 300))
}.toString()

fun makeSetVolumeJson(volume: Float): String = JSONObject().apply {
    put("type", "SET_VOLUME")
    put("volume", round(volume.coerceIn(0f, 1f).toDouble() * 1000.0) / 1000.0)
}.toString()

fun makePlayStateJson(playing: Boolean): String = JSONObject().apply {
    put("type", "PLAY_STATE")
    put("playing", playing)
}.toString()

fun makeSetDspJson(dsp: DspConfig): String = dsp.toSetDspJson().toString()

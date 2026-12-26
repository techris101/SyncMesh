package com.syncmesh.app.calibration

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.syncmesh.app.protocol.CalibrationResult
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.NodeCalibrationAlert
import com.syncmesh.app.protocol.SAMPLE_RATE
import com.syncmesh.app.protocol.VolumeHealth
import com.syncmesh.app.protocol.makeCalibrateChirpJson
import com.syncmesh.app.protocol.makeCalibrateStopJson
import com.syncmesh.app.protocol.makeCalibrateToneJson
import com.syncmesh.app.protocol.nowMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin acoustic probe generator & DSP analyzer for SyncMesh Auto-Calibrate Room.
 * Zero external dependencies — supports chirp matched-filter latency detection (±1 ms)
 * and Goertzel DFT single-frequency energy measurement for volume balance & room EQ.
 */
object CalibrationSignals {

    val PROBE_FREQS_HZ: IntArray = intArrayOf(80, 250, 1000, 4000)

    data class ChirpMatchResult(
        val sampleOffset: Int,
        val delayMs: Double,
        val peakNcc: Double,
        val snr: Double
    )

    /**
     * Generate a unit-amplitude linear FM chirp with smooth 10 ms raised-cosine Tukey taper.
     */
    fun generateChirpFloat(
        durationMs: Int = 250,
        freqStartHz: Double = 300.0,
        freqEndHz: Double = 3500.0,
        sampleRate: Int = SAMPLE_RATE
    ): FloatArray {
        val totalSamples = ((durationMs.toLong() * sampleRate) / 1000L).toInt().coerceAtLeast(240)
        val out = FloatArray(totalSamples)
        val durationSec = totalSamples.toDouble() / sampleRate.toDouble()
        val sweepRate = (freqEndHz - freqStartHz) / durationSec
        val taperSamples = minOf((sampleRate * 10) / 1000, totalSamples / 4).coerceAtLeast(1)

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRate.toDouble()
            val phase = 2.0 * PI * (freqStartHz * t + 0.5 * sweepRate * t * t)
            var env = 1.0
            if (i < taperSamples) {
                env = 0.5 * (1.0 - cos(PI * i.toDouble() / taperSamples.toDouble()))
            } else if (i >= totalSamples - taperSamples) {
                val rem = totalSamples - 1 - i
                env = 0.5 * (1.0 - cos(PI * rem.toDouble() / taperSamples.toDouble()))
            }
            out[i] = (sin(phase) * env).toFloat()
        }
        return out
    }

    /**
     * Generate little-endian 48 kHz stereo PCM16 chirp bytes for playback.
     */
    fun generateChirpPcm16Stereo(
        durationMs: Int = 250,
        freqStartHz: Double = 300.0,
        freqEndHz: Double = 3500.0,
        gain: Float = 0.7f,
        sampleRate: Int = SAMPLE_RATE
    ): ByteArray {
        val mono = generateChirpFloat(durationMs, freqStartHz, freqEndHz, sampleRate)
        return monoFloatToStereoPcm16(mono, gain)
    }

    /**
     * Generate a smooth cosine-tapered pure sine tone as little-endian 48 kHz stereo PCM16 bytes.
     */
    fun generateTonePcm16Stereo(
        freqHz: Double,
        durationMs: Int = 260,
        gain: Float = 0.5f,
        sampleRate: Int = SAMPLE_RATE
    ): ByteArray {
        val totalSamples = ((durationMs.toLong() * sampleRate) / 1000L).toInt().coerceAtLeast(240)
        val mono = FloatArray(totalSamples)
        val taperSamples = minOf((sampleRate * 15) / 1000, totalSamples / 4).coerceAtLeast(1)
        val omega = 2.0 * PI * freqHz / sampleRate.toDouble()

        for (i in 0 until totalSamples) {
            var env = 1.0
            if (i < taperSamples) {
                env = 0.5 * (1.0 - cos(PI * i.toDouble() / taperSamples.toDouble()))
            } else if (i >= totalSamples - taperSamples) {
                val rem = totalSamples - 1 - i
                env = 0.5 * (1.0 - cos(PI * rem.toDouble() / taperSamples.toDouble()))
            }
            mono[i] = (sin(omega * i.toDouble()) * env).toFloat()
        }
        return monoFloatToStereoPcm16(mono, gain)
    }

    private fun monoFloatToStereoPcm16(mono: FloatArray, gain: Float): ByteArray {
        val safeGain = gain.coerceIn(0.05f, 1.0f)
        val out = ByteArray(mono.size * 4)
        var off = 0
        for (i in mono.indices) {
            val s = (mono[i] * safeGain * 32767f).roundToInt().coerceIn(-32768, 32767)
            val lo = (s and 0xFF).toByte()
            val hi = ((s shr 8) and 0xFF).toByte()
            out[off] = lo
            out[off + 1] = hi
            out[off + 2] = lo
            out[off + 3] = hi
            off += 4
        }
        return out
    }

    /**
     * Fast two-stage decimated normalized matched-filter cross-correlation.
     * Decimates 4x (48 kHz -> 12 kHz, Nyquist 6 kHz > 3.5 kHz chirp ceiling) for sub-15 ms
     * runtime and ±0.1 ms theoretical precision on any Android phone.
     */
    fun findChirpArrival(
        recording: FloatArray,
        refChirp: FloatArray,
        sampleRate: Int = SAMPLE_RATE
    ): ChirpMatchResult {
        if (recording.size < refChirp.size + 16 || refChirp.size < 64) {
            return ChirpMatchResult(0, 0.0, 0.0, 0.0)
        }

        val decim = 4
        val recD = decimateMean(recording, decim)
        val refD = decimateMean(refChirp, decim)
        val m = refD.size
        val maxLag = recD.size - m
        if (maxLag <= 0) {
            return ChirpMatchResult(0, 0.0, 0.0, 0.0)
        }

        var refEnergy = 0.0
        for (j in 0 until m) {
            val v = refD[j].toDouble()
            refEnergy += v * v
        }
        if (refEnergy < 1e-12) {
            return ChirpMatchResult(0, 0.0, 0.0, 0.0)
        }

        // Prefix sum of squared recording samples for O(1) window energy normalization
        val prefixSq = DoubleArray(recD.size + 1)
        for (i in recD.indices) {
            val v = recD[i].toDouble()
            prefixSq[i + 1] = prefixSq[i] + v * v
        }

        // Stage 1: Coarse scan (step = 4 samples @ 12 kHz = 1.33 ms)
        var bestCoarseLag = 0
        var bestCoarseScore = -1.0
        var scoreSum = 0.0
        var scoreCount = 0

        val coarseStep = 4
        var lag = 0
        while (lag <= maxLag) {
            val score = computeNcc(recD, refD, lag, m, prefixSq, refEnergy)
            scoreSum += score
            scoreCount++
            if (score > bestCoarseScore) {
                bestCoarseScore = score
                bestCoarseLag = lag
            }
            lag += coarseStep
        }

        // Stage 2: Fine scan around coarse peak (±24 samples @ 12 kHz = ±2 ms, step = 1)
        val fineStart = (bestCoarseLag - 24).coerceAtLeast(0)
        val fineEnd = (bestCoarseLag + 24).coerceAtMost(maxLag)
        var bestLag = bestCoarseLag
        var bestScore = bestCoarseScore
        for (l in fineStart..fineEnd) {
            val score = computeNcc(recD, refD, l, m, prefixSq, refEnergy)
            if (score > bestScore) {
                bestScore = score
                bestLag = l
            }
        }

        // Also refine at full 48 kHz rate within ±6 samples of bestLag * decim
        val fullCenter = bestLag * decim
        val fullStart = (fullCenter - 6).coerceAtLeast(0)
        val fullEnd = (fullCenter + 6).coerceAtMost(recording.size - refChirp.size)
        var bestFullLag = fullCenter
        var bestFullDot = -1.0
        for (l in fullStart..fullEnd) {
            var dot = 0.0
            for (j in refChirp.indices) {
                dot += recording[l + j].toDouble() * refChirp[j].toDouble()
            }
            val mag = abs(dot)
            if (mag > bestFullDot) {
                bestFullDot = mag
                bestFullLag = l
            }
        }

        val meanScore = if (scoreCount > 0) scoreSum / scoreCount.toDouble() else 1e-6
        val snr = bestScore / meanScore.coerceAtLeast(1e-6)
        val delayMs = bestFullLag.toDouble() * 1000.0 / sampleRate.toDouble()
        return ChirpMatchResult(
            sampleOffset = bestFullLag,
            delayMs = delayMs,
            peakNcc = bestScore,
            snr = snr
        )
    }

    private fun decimateMean(src: FloatArray, factor: Int): FloatArray {
        val n = src.size / factor
        val out = FloatArray(n)
        val inv = 1.0f / factor.toFloat()
        var idx = 0
        for (i in 0 until n) {
            var sum = 0f
            for (k in 0 until factor) {
                sum += src[idx++]
            }
            out[i] = sum * inv
        }
        return out
    }

    private fun computeNcc(
        rec: FloatArray,
        ref: FloatArray,
        lag: Int,
        m: Int,
        prefixSq: DoubleArray,
        refEnergy: Double
    ): Double {
        val segEnergy = prefixSq[lag + m] - prefixSq[lag]
        if (segEnergy < 1e-10) return 0.0
        var dot = 0.0
        for (j in 0 until m) {
            dot += rec[lag + j].toDouble() * ref[j].toDouble()
        }
        return abs(dot) / sqrt(segEnergy * refEnergy)
    }

    /**
     * Sliding Hann-windowed Goertzel DFT detector returning peak single-frequency level in dBFS.
     * Using a sliding window makes tone measurement immune to unknown Bluetooth playback latency.
     */
    fun measurePeakToneDb(
        recording: FloatArray,
        freqHz: Double,
        sampleRate: Int = SAMPLE_RATE,
        windowMs: Int = 120,
        stepMs: Int = 20
    ): Float {
        val winLen = ((windowMs.toLong() * sampleRate) / 1000L).toInt().coerceAtLeast(256)
        val stepLen = ((stepMs.toLong() * sampleRate) / 1000L).toInt().coerceAtLeast(64)
        if (recording.size < winLen) {
            return if (recording.size >= 64) {
                goertzelWindowDb(recording, 0, recording.size, freqHz, sampleRate)
            } else {
                -90f
            }
        }

        var maxDb = -120f
        var offset = 0
        while (offset + winLen <= recording.size) {
            val db = goertzelWindowDb(recording, offset, winLen, freqHz, sampleRate)
            if (db > maxDb) maxDb = db
            offset += stepLen
        }
        return maxDb
    }

    private fun goertzelWindowDb(
        samples: FloatArray,
        offset: Int,
        n: Int,
        freqHz: Double,
        sampleRate: Int
    ): Float {
        val omega = 2.0 * PI * freqHz / sampleRate.toDouble()
        val coeff = 2.0 * cos(omega)
        val hannStep = 2.0 * PI / (n - 1).coerceAtLeast(1).toDouble()
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until n) {
            val w = 0.5 * (1.0 - cos(hannStep * i.toDouble()))
            val s0 = samples[offset + i].toDouble() * w + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0.0)
        // Hann window coherent gain = 0.5 -> amplitude = sqrt(power) * 4 / N
        val amp = sqrt(power) * 4.0 / n.toDouble()
        val rms = amp / sqrt(2.0)
        return (20.0 * log10(rms.coerceAtLeast(1e-6))).toFloat()
    }

    fun computeRmsDb(samples: FloatArray, start: Int = 0, end: Int = samples.size): Float {
        val s = start.coerceIn(0, samples.size)
        val e = end.coerceIn(s, samples.size)
        if (e <= s) return -90f
        var sumSq = 0.0
        for (i in s until e) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        val rms = sqrt(sumSq / (e - s).toDouble())
        return (20.0 * log10(rms.coerceAtLeast(1e-6))).toFloat()
    }

    /**
     * Broadband SPL across probe tone levels (true power mean in dBFS).
     */
    fun computeBroadbandSplDb(bandsDb: FloatArray): Float {
        if (bandsDb.isEmpty()) return -90f
        var powerSum = 0.0
        for (db in bandsDb) {
            powerSum += 10.0.pow(db.toDouble() / 10.0)
        }
        val meanPower = (powerSum / bandsDb.size.toDouble()).coerceAtLeast(1e-12)
        return (10.0 * log10(meanPower)).toFloat()
    }

    /**
     * Map 4 measured room band levels ([80, 250, 1000, 4000 Hz]) to gentle ±5 dB 10-band EQ trims
     * targeting a smooth, balanced acoustic response without over-driving acoustic room nulls.
     */
    fun computeRoomEqOffsetsDb(bandsDb: FloatArray): List<Float> {
        if (bandsDb.size < 4) return List(10) { 0f }
        // Reference mean of mid/upper bands + bass
        val meanDb = (bandsDb[0] + bandsDb[1] + bandsDb[2] + bandsDb[3]) * 0.25f
        val corr = FloatArray(4) { idx ->
            val raw = (meanDb - bandsDb[idx]) * 0.50f
            (raw.coerceIn(-5.0f, 5.0f) * 2f).roundToInt() / 2f
        }
        // Bands: [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
        val mapped = listOf(
            corr[0] * 0.5f,
            corr[0],
            (corr[0] + corr[1]) * 0.5f,
            corr[1],
            (corr[1] + corr[2]) * 0.5f,
            corr[2],
            (corr[2] + corr[3]) * 0.5f,
            corr[3],
            corr[3] * 0.6f,
            corr[3] * 0.3f
        )
        return mapped.map { ((it.coerceIn(-5.0f, 5.0f)) * 2f).roundToInt() / 2f }
    }
}

/**
 * One-tap Phone-Mic Acoustic Auto-Calibration Engine for SyncMesh.
 *
 * Measures each speaker's real-world Bluetooth + room acoustic arrival latency (±1-2 ms),
 * broadband acoustic SPL, and 4-band room response (80/250/1000/4000 Hz), then computes:
 *  - Exact differential delay alignment (canceling phone mic ADC latency mathematically)
 *  - Digital loudness trims + RED hardware-knob alerts whenever any speaker is > 6.5 dB out of range
 *  - Smooth ±5 dB room-matching EQ trims + 2.1 Woofer/Soundbar role insight
 */
class RoomCalibrator {

    data class FollowerProbeTarget(
        val id: String,
        val name: String,
        val rttMs: Float,
        val currentDsp: DspConfig
    )

    data class NodeCalibrationOutcome(
        val nodeId: String,
        val delayMs: Int,
        val trim: Float,
        val health: VolumeHealth,
        val note: String,
        val roomEqOffsetsDb: List<Float>
    )

    data class FullCalibrationOutput(
        val result: CalibrationResult,
        val outcomes: Map<String, NodeCalibrationOutcome>
    )

    private data class SpeakerMeasurement(
        val nodeId: String,
        val nodeName: String,
        val isLeader: Boolean,
        val latencyMs: Double,
        val chirpSnr: Double,
        val bandsDb: FloatArray,
        val splDb: Float
    )

    private data class CapturedWindow(
        val samples: FloatArray,
        val startClockMs: Long
    )

    /**
     * Continuous 48 kHz mono mic session keeping AudioRecord warm across all probes
     * for consistent, click-free sample-to-monotonic-clock alignment.
     */
    private class MicCaptureSession(private val audioRecord: AudioRecord) {
        private val running = AtomicBoolean(true)
        private val lock = Object()
        private val buffer = FloatArray(SAMPLE_RATE * 2) // 2 s max window (~384 KB)
        private var writePos = 0
        private var capturing = false
        private var blockSeq = 0L
        private var lastBlockClockMs = nowMs()

        private val readerThread = Thread({
            val shortChunk = ShortArray(240) // 5 ms mono block
            try {
                audioRecord.startRecording()
                while (running.get()) {
                    val read = audioRecord.read(shortChunk, 0, shortChunk.size, AudioRecord.READ_BLOCKING)
                    if (read <= 0) {
                        if (read < 0) break
                        continue
                    }
                    val blockEndMs = nowMs()
                    synchronized(lock) {
                        if (capturing) {
                            val avail = buffer.size - writePos
                            val count = minOf(read, avail)
                            for (i in 0 until count) {
                                buffer[writePos++] = shortChunk[i] * INV_32768
                            }
                        }
                        blockSeq++
                        lastBlockClockMs = blockEndMs
                        lock.notifyAll()
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "Mic capture thread error: ${t.message}")
                }
            }
        }, "SyncMesh-CalMic").apply {
            isDaemon = true
            start()
        }

        fun beginWindow(): Long {
            synchronized(lock) {
                val targetSeq = blockSeq + 1L
                val deadline = nowMs() + 200L
                while (running.get() && blockSeq < targetSeq && nowMs() < deadline) {
                    try {
                        lock.wait(25L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                writePos = 0
                capturing = true
                return lastBlockClockMs
            }
        }

        fun endWindow(startClockMs: Long): CapturedWindow {
            synchronized(lock) {
                capturing = false
                val copy = buffer.copyOf(writePos)
                return CapturedWindow(samples = copy, startClockMs = startClockMs)
            }
        }

        fun close() {
            if (!running.compareAndSet(true, false)) return
            synchronized(lock) {
                capturing = false
                lock.notifyAll()
            }
            try {
                audioRecord.stop()
            } catch (_: Throwable) {
            }
            try {
                audioRecord.release()
            } catch (_: Throwable) {
            }
            try {
                readerThread.join(400L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        companion object {
            private const val INV_32768 = 1.0f / 32768.0f
        }
    }

    suspend fun calibrate(
        context: Context,
        leaderNodeId: String,
        leaderName: String,
        followers: List<FollowerProbeTarget>,
        playLeaderPcm: (ByteArray) -> Long,
        stopLeaderAudio: () -> Unit,
        sendFollowerCalibrate: (nodeId: String, json: String) -> Boolean,
        awaitFollowerAck: suspend (nodeId: String, action: String, timeoutMs: Long) -> Long?,
        onProgress: (progress: Float, stepLabel: String) -> Unit
    ): FullCalibrationOutput = withContext(Dispatchers.Default) {
        val hasMicPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            return@withContext FullCalibrationOutput(
                result = CalibrationResult(
                    success = false,
                    summary = "Microphone permission is required for Auto-Calibrate Room.",
                    timestampMs = nowMs()
                ),
                outcomes = emptyMap()
            )
        }

        val audioRecord = openCalibrationMic()
            ?: return@withContext FullCalibrationOutput(
                result = CalibrationResult(
                    success = false,
                    summary = "Could not open phone microphone for calibration.",
                    timestampMs = nowMs()
                ),
                outcomes = emptyMap()
            )

        val mic = MicCaptureSession(audioRecord)
        try {
            val totalSpeakers = 1 + followers.size
            val refChirpFloat = CalibrationSignals.generateChirpFloat(
                durationMs = CHIRP_DURATION_MS,
                freqStartHz = CHIRP_START_HZ.toDouble(),
                freqEndHz = CHIRP_END_HZ.toDouble()
            )
            val chirpPcm = CalibrationSignals.generateChirpPcm16Stereo(
                durationMs = CHIRP_DURATION_MS,
                freqStartHz = CHIRP_START_HZ.toDouble(),
                freqEndHz = CHIRP_END_HZ.toDouble(),
                gain = CHIRP_GAIN
            )

            // Step 1: Room silence & ambient noise floor
            onProgress(0.05f, "Measuring room noise floor...")
            delay(250L)
            val noiseStart = mic.beginWindow()
            delay(250L)
            val noiseWin = mic.endWindow(noiseStart)
            val noiseFloorDb = CalibrationSignals.computeRmsDb(noiseWin.samples)
            Log.i(TAG, "Ambient noise floor: %.1f dBFS".format(Locale.US, noiseFloorDb))

            val measurements = mutableListOf<SpeakerMeasurement>()

            // Step 2: Probe Leader (This Device)
            onProgress(0.14f, "Measuring $leaderName acoustic timing...")
            val leaderChirpWinStart = mic.beginWindow()
            val leaderChirpPlayMs = playLeaderPcm(chirpPcm)
            delay(CHIRP_CAPTURE_WINDOW_MS)
            val leaderChirpWin = mic.endWindow(leaderChirpWinStart)
            val leaderMatch = CalibrationSignals.findChirpArrival(leaderChirpWin.samples, refChirpFloat)
            val leaderArrivalMs = leaderChirpWin.startClockMs + leaderMatch.delayMs
            val leaderLatencyMs = leaderArrivalMs - leaderChirpPlayMs.toDouble()

            onProgress(0.24f, "Measuring $leaderName volume & room EQ...")
            val leaderBandsDb = FloatArray(CalibrationSignals.PROBE_FREQS_HZ.size)
            for ((idx, freqHz) in CalibrationSignals.PROBE_FREQS_HZ.withIndex()) {
                val tonePcm = CalibrationSignals.generateTonePcm16Stereo(
                    freqHz = freqHz.toDouble(),
                    durationMs = TONE_DURATION_MS,
                    gain = TONE_GAIN
                )
                val winStart = mic.beginWindow()
                playLeaderPcm(tonePcm)
                delay(TONE_CAPTURE_WINDOW_MS)
                val toneWin = mic.endWindow(winStart)
                leaderBandsDb[idx] = CalibrationSignals.measurePeakToneDb(toneWin.samples, freqHz.toDouble())
                delay(TONE_GAP_MS)
            }
            val leaderSplDb = CalibrationSignals.computeBroadbandSplDb(leaderBandsDb)
            measurements.add(
                SpeakerMeasurement(
                    nodeId = leaderNodeId,
                    nodeName = leaderName,
                    isLeader = true,
                    latencyMs = leaderLatencyMs,
                    chirpSnr = leaderMatch.snr,
                    bandsDb = leaderBandsDb,
                    splDb = leaderSplDb
                )
            )
            Log.i(
                TAG,
                "Leader [$leaderName]: latency=%.1f ms (snr=%.1f), spl=%.1f dBFS, bands=%s".format(
                    Locale.US,
                    leaderLatencyMs,
                    leaderMatch.snr,
                    leaderSplDb,
                    leaderBandsDb.joinToString(",") { "%.1f".format(Locale.US, it) }
                )
            )

            // Step 3: Probe Each Connected Follower
            val chirpJson = makeCalibrateChirpJson(
                durationMs = CHIRP_DURATION_MS,
                freqStart = CHIRP_START_HZ,
                freqEnd = CHIRP_END_HZ,
                gain = CHIRP_GAIN
            )
            followers.forEachIndexed { fIdx, follower ->
                val baseProgress = 0.35f + (fIdx.toFloat() / totalSpeakers.toFloat()) * 0.55f
                onProgress(baseProgress, "Measuring ${follower.name} acoustic timing...")

                val fChirpWinStart = mic.beginWindow()
                val sendMs = nowMs()
                val sent = sendFollowerCalibrate(follower.id, chirpJson)
                val ackLeaderEstMs = if (sent) {
                    awaitFollowerAck(follower.id, "chirp", ACK_TIMEOUT_MS)
                        ?: (sendMs + (follower.rttMs * 0.5f).roundToInt().toLong())
                } else {
                    sendMs
                }
                delay(CHIRP_CAPTURE_WINDOW_MS)
                val fChirpWin = mic.endWindow(fChirpWinStart)
                val fMatch = CalibrationSignals.findChirpArrival(fChirpWin.samples, refChirpFloat)
                val fArrivalMs = fChirpWin.startClockMs + fMatch.delayMs
                val fLatencyMs = fArrivalMs - ackLeaderEstMs.toDouble()

                onProgress(baseProgress + 0.14f, "Measuring ${follower.name} volume & room EQ...")
                val fBandsDb = FloatArray(CalibrationSignals.PROBE_FREQS_HZ.size)
                for ((idx, freqHz) in CalibrationSignals.PROBE_FREQS_HZ.withIndex()) {
                    val toneJson = makeCalibrateToneJson(
                        freqHz = freqHz,
                        durationMs = TONE_DURATION_MS,
                        gain = TONE_GAIN
                    )
                    val winStart = mic.beginWindow()
                    if (sendFollowerCalibrate(follower.id, toneJson)) {
                        awaitFollowerAck(follower.id, "tone", ACK_TIMEOUT_MS)
                    }
                    delay(TONE_CAPTURE_WINDOW_MS)
                    val toneWin = mic.endWindow(winStart)
                    fBandsDb[idx] = CalibrationSignals.measurePeakToneDb(toneWin.samples, freqHz.toDouble())
                    delay(TONE_GAP_MS)
                }
                val fSplDb = CalibrationSignals.computeBroadbandSplDb(fBandsDb)
                measurements.add(
                    SpeakerMeasurement(
                        nodeId = follower.id,
                        nodeName = follower.name,
                        isLeader = false,
                        latencyMs = fLatencyMs,
                        chirpSnr = fMatch.snr,
                        bandsDb = fBandsDb,
                        splDb = fSplDb
                    )
                )
                Log.i(
                    TAG,
                    "Follower [${follower.name}]: latency=%.1f ms (snr=%.1f), spl=%.1f dBFS, bands=%s".format(
                        Locale.US,
                        fLatencyMs,
                        fMatch.snr,
                        fSplDb,
                        fBandsDb.joinToString(",") { "%.1f".format(Locale.US, it) }
                    )
                )
            }

            // Step 4: Compute Sync Delays, Volume Balance, Red-Line Knob Alerts & Room EQ
            onProgress(0.92f, "Computing sync, balance & room EQ...")
            val output = buildCalibrationOutcome(measurements, noiseFloorDb)
            onProgress(1.0f, "Calibration complete")
            output
        } catch (ce: CancellationException) {
            stopLeaderAudio()
            val stopJson = makeCalibrateStopJson()
            for (f in followers) {
                sendFollowerCalibrate(f.id, stopJson)
            }
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Auto-calibration failed", t)
            FullCalibrationOutput(
                result = CalibrationResult(
                    success = false,
                    summary = "Calibration error: ${t.message ?: "unknown error"}",
                    timestampMs = nowMs()
                ),
                outcomes = emptyMap()
            )
        } finally {
            mic.close()
        }
    }

    private fun buildCalibrationOutcome(
        measurements: List<SpeakerMeasurement>,
        noiseFloorDb: Float
    ): FullCalibrationOutput {
        if (measurements.isEmpty()) {
            return FullCalibrationOutput(
                result = CalibrationResult(
                    success = false,
                    summary = "No speakers measured.",
                    timestampMs = nowMs()
                ),
                outcomes = emptyMap()
            )
        }

        val leader = measurements.first()
        val followers = measurements.drop(1)

        // Single-speaker mode: room EQ tune only
        if (followers.isEmpty()) {
            val eqOffsets = CalibrationSignals.computeRoomEqOffsetsDb(leader.bandsDb)
            val isTooQuiet = leader.splDb < (noiseFloorDb + 6.0f)
            val alerts = if (isTooQuiet) {
                listOf(
                    NodeCalibrationAlert(
                        nodeId = leader.nodeId,
                        nodeName = leader.nodeName,
                        health = VolumeHealth.TOO_QUIET,
                        deltaDb = -8.0f,
                        suggestedMinVol = 0.80f,
                        message = "${leader.nodeName} was barely audible above room noise — raise speaker volume, then tap Re-Check"
                    )
                )
            } else {
                emptyList()
            }
            val outcome = NodeCalibrationOutcome(
                nodeId = leader.nodeId,
                delayMs = 0,
                trim = 1.0f,
                health = if (isTooQuiet) VolumeHealth.TOO_QUIET else VolumeHealth.OK,
                note = if (isTooQuiet) "▲ Raise speaker knob / volume" else "Room EQ tuned",
                roomEqOffsetsDb = eqOffsets
            )
            val summary = if (isTooQuiet) {
                "${leader.nodeName} too quiet — raise volume & Re-Check"
            } else {
                "Room EQ tuned · Connect a Follower to auto-sync delay & balance"
            }
            return FullCalibrationOutput(
                result = CalibrationResult(
                    success = true,
                    summary = summary,
                    measuredDelayDeltaMs = 0,
                    alerts = alerts,
                    timestampMs = nowMs()
                ),
                outcomes = mapOf(leader.nodeId to outcome)
            )
        }

        // Multi-speaker acoustic delay alignment
        // Align every speaker to the slowest acoustic speaker (clamped to ±300 ms relative)
        val validLatencies = measurements.map { m ->
            // Clamp anomalous latency deltas to [-300, +300] relative to leader
            val rel = (m.latencyMs - leader.latencyMs).coerceIn(-300.0, 300.0)
            m.nodeId to (leader.latencyMs + rel)
        }.toMap()

        val slowestLatencyMs = validLatencies.values.maxOrNull() ?: leader.latencyMs
        val delaysByNode = validLatencies.mapValues { (_, lat) ->
            (slowestLatencyMs - lat).roundToInt().coerceIn(0, 300)
        }

        val primaryFollower = followers.first()
        val rawDeltaMs = (leader.latencyMs - primaryFollower.latencyMs).roundToInt().coerceIn(-300, 300)

        // Volume balance & RED hardware-knob health alerts
        val alerts = mutableListOf<NodeCalibrationAlert>()
        val trims = mutableMapOf<String, Float>()
        val healths = mutableMapOf<String, VolumeHealth>()
        val notes = mutableMapOf<String, String>()

        // Initialize defaults
        for (m in measurements) {
            trims[m.nodeId] = 1.0f
            healths[m.nodeId] = VolumeHealth.OK
            notes[m.nodeId] = ""
        }

        if (followers.size == 1) {
            val diffDb = primaryFollower.splDb - leader.splDb
            when {
                abs(diffDb) <= VOLUME_BALANCE_OK_DB -> {
                    // Within ±6.5 dB: digitally trim the louder speaker so both match identically
                    val trimGain = 10.0.pow(-abs(diffDb).toDouble() / 20.0).toFloat().coerceIn(0.45f, 1.0f)
                    if (diffDb > 0f) {
                        trims[primaryFollower.nodeId] = trimGain
                        trims[leader.nodeId] = 1.0f
                        notes[primaryFollower.nodeId] = "Matched (-%.1f dB)".format(Locale.US, abs(diffDb))
                        notes[leader.nodeId] = "Matched (ref)"
                    } else {
                        trims[leader.nodeId] = trimGain
                        trims[primaryFollower.nodeId] = 1.0f
                        notes[leader.nodeId] = "Matched (-%.1f dB)".format(Locale.US, abs(diffDb))
                        notes[primaryFollower.nodeId] = "Matched (ref)"
                    }
                }
                diffDb < -VOLUME_BALANCE_OK_DB -> {
                    // Follower is > 6.5 dB too quiet (physical knob or PC volume turned down!)
                    val absDiff = abs(diffDb)
                    val leaderTrim = 10.0.pow(-minOf(absDiff * 0.5, 5.2) / 20.0).toFloat().coerceIn(0.55f, 1.0f)
                    trims[primaryFollower.nodeId] = 1.0f
                    trims[leader.nodeId] = leaderTrim
                    healths[primaryFollower.nodeId] = VolumeHealth.TOO_QUIET
                    val shortNote = "▲ Raise speaker knob +%.1f dB".format(Locale.US, absDiff)
                    notes[primaryFollower.nodeId] = shortNote
                    val msg = "${primaryFollower.nodeName} is %.1f dB too quiet — raise its physical speaker knob / PC volume, then tap Re-Check"
                        .format(Locale.US, absDiff)
                    alerts.add(
                        NodeCalibrationAlert(
                            nodeId = primaryFollower.nodeId,
                            nodeName = primaryFollower.nodeName,
                            health = VolumeHealth.TOO_QUIET,
                            deltaDb = diffDb,
                            suggestedMinVol = 0.85f,
                            message = msg
                        )
                    )
                }
                else -> {
                    // diffDb > +6.5 dB: either Follower is blasting near clipping, or Leader knob is too low
                    val absDiff = abs(diffDb)
                    val followerTrim = 10.0.pow(-minOf(absDiff * 0.5, 5.2) / 20.0).toFloat().coerceIn(0.55f, 1.0f)
                    trims[leader.nodeId] = 1.0f
                    trims[primaryFollower.nodeId] = followerTrim

                    if (primaryFollower.splDb > -6.0f) {
                        healths[primaryFollower.nodeId] = VolumeHealth.TOO_LOUD
                        notes[primaryFollower.nodeId] = "▼ Lower speaker knob -%.1f dB".format(Locale.US, absDiff)
                        val msg = "${primaryFollower.nodeName} is %.1f dB too loud — lower its physical speaker knob / PC volume, then tap Re-Check"
                            .format(Locale.US, absDiff)
                        alerts.add(
                            NodeCalibrationAlert(
                                nodeId = primaryFollower.nodeId,
                                nodeName = primaryFollower.nodeName,
                                health = VolumeHealth.TOO_LOUD,
                                deltaDb = diffDb,
                                suggestedMinVol = 0.45f,
                                message = msg
                            )
                        )
                    } else {
                        healths[leader.nodeId] = VolumeHealth.TOO_QUIET
                        notes[leader.nodeId] = "▲ Raise speaker knob +%.1f dB".format(Locale.US, absDiff)
                        val msg = "${leader.nodeName} is %.1f dB too quiet — raise its physical speaker knob / phone volume, then tap Re-Check"
                            .format(Locale.US, absDiff)
                        alerts.add(
                            NodeCalibrationAlert(
                                nodeId = leader.nodeId,
                                nodeName = leader.nodeName,
                                health = VolumeHealth.TOO_QUIET,
                                deltaDb = -absDiff,
                                suggestedMinVol = 0.85f,
                                message = msg
                            )
                        )
                    }
                }
            }
        } else {
            // 3+ speakers: compare every speaker against the median acoustic SPL
            val sortedSpl = measurements.map { it.splDb }.sorted()
            val refSpl = sortedSpl[sortedSpl.size / 2]
            val targetFloor = measurements.minOf { it.splDb }.coerceAtLeast(refSpl - VOLUME_BALANCE_OK_DB)
            for (m in measurements) {
                val diff = m.splDb - refSpl
                when {
                    diff < -VOLUME_BALANCE_OK_DB -> {
                        trims[m.nodeId] = 1.0f
                        healths[m.nodeId] = VolumeHealth.TOO_QUIET
                        notes[m.nodeId] = "▲ Raise speaker knob +%.1f dB".format(Locale.US, abs(diff))
                        alerts.add(
                            NodeCalibrationAlert(
                                nodeId = m.nodeId,
                                nodeName = m.nodeName,
                                health = VolumeHealth.TOO_QUIET,
                                deltaDb = diff,
                                suggestedMinVol = 0.85f,
                                message = "${m.nodeName} is %.1f dB too quiet — raise its physical speaker knob / volume, then tap Re-Check"
                                    .format(Locale.US, abs(diff))
                            )
                        )
                    }
                    diff > VOLUME_BALANCE_OK_DB -> {
                        trims[m.nodeId] = 0.55f
                        healths[m.nodeId] = VolumeHealth.TOO_LOUD
                        notes[m.nodeId] = "▼ Lower speaker knob -%.1f dB".format(Locale.US, abs(diff))
                        alerts.add(
                            NodeCalibrationAlert(
                                nodeId = m.nodeId,
                                nodeName = m.nodeName,
                                health = VolumeHealth.TOO_LOUD,
                                deltaDb = diff,
                                suggestedMinVol = 0.45f,
                                message = "${m.nodeName} is %.1f dB too loud — lower its physical speaker knob / volume, then tap Re-Check"
                                    .format(Locale.US, abs(diff))
                            )
                        )
                    }
                    else -> {
                        val trimDb = (m.splDb - targetFloor).coerceIn(0f, VOLUME_BALANCE_OK_DB)
                        trims[m.nodeId] = 10.0.pow(-trimDb.toDouble() / 20.0).toFloat().coerceIn(0.45f, 1.0f)
                        notes[m.nodeId] = "Matched"
                    }
                }
            }
        }

        // Build per-node outcome map with smooth ±5 dB room EQ trims
        val outcomes = LinkedHashMap<String, NodeCalibrationOutcome>()
        for (m in measurements) {
            outcomes[m.nodeId] = NodeCalibrationOutcome(
                nodeId = m.nodeId,
                delayMs = delaysByNode[m.nodeId] ?: 0,
                trim = trims[m.nodeId] ?: 1.0f,
                health = healths[m.nodeId] ?: VolumeHealth.OK,
                note = notes[m.nodeId] ?: "",
                roomEqOffsetsDb = CalibrationSignals.computeRoomEqOffsetsDb(m.bandsDb)
            )
        }

        // 2.1 Role split acoustic insight (when 2 speakers are calibrated)
        val roleHint = if (followers.size == 1) {
            val leaderBassTilt = leader.bandsDb[0] - leader.bandsDb[3]
            val followerBassTilt = primaryFollower.bandsDb[0] - primaryFollower.bandsDb[3]
            val bassAdv = leaderBassTilt - followerBassTilt
            when {
                bassAdv > 3.0f -> " · Bass strongest on ${leader.nodeName}"
                bassAdv < -3.0f -> " · Bass strongest on ${primaryFollower.nodeName}"
                else -> ""
            }
        } else {
            ""
        }

        val syncSummary = if (rawDeltaMs == 0) {
            "Synced ±1 ms"
        } else {
            val sign = if (rawDeltaMs > 0) "+" else ""
            "Synced (${sign}${rawDeltaMs} ms offset corrected)"
        }
        val balanceSummary = if (alerts.isEmpty()) {
            "Volume Balanced"
        } else {
            "${alerts.size} Knob Alert${if (alerts.size > 1) "s" else ""}"
        }

        return FullCalibrationOutput(
            result = CalibrationResult(
                success = true,
                summary = "$syncSummary · $balanceSummary$roleHint",
                measuredDelayDeltaMs = rawDeltaMs,
                alerts = alerts,
                timestampMs = nowMs()
            ),
            outcomes = outcomes
        )
    }

    @SuppressLint("MissingPermission")
    private fun openCalibrationMic(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE / 10 * 2)
        val bufSize = maxOf(minBuf, SAMPLE_RATE / 5 * 2)

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            try {
                val rec = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufSize)
                    .build()
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (se: SecurityException) {
                Log.w(TAG, "AudioRecord permission denied: ${se.message}")
                return null
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord init failed for source=$source: ${t.message}")
            }
        }
        return null
    }

    companion object {
        private const val TAG = "RoomCalibrator"
        private const val CHIRP_DURATION_MS = 250
        private const val CHIRP_START_HZ = 300
        private const val CHIRP_END_HZ = 3500
        private const val CHIRP_GAIN = 0.7f
        private const val CHIRP_CAPTURE_WINDOW_MS = 720L

        private const val TONE_DURATION_MS = 260
        private const val TONE_GAIN = 0.5f
        private const val TONE_CAPTURE_WINDOW_MS = 560L
        private const val TONE_GAP_MS = 80L

        private const val ACK_TIMEOUT_MS = 1200L
        private const val VOLUME_BALANCE_OK_DB = 6.5f
    }
}

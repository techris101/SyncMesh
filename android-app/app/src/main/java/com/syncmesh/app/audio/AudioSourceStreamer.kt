package com.syncmesh.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import com.syncmesh.app.protocol.FRAME_BYTES
import com.syncmesh.app.protocol.LEAD_BUFFER_MS
import com.syncmesh.app.protocol.LeadSourceType
import com.syncmesh.app.protocol.SAMPLE_RATE
import com.syncmesh.app.protocol.TX_FRAME_BYTES
import com.syncmesh.app.protocol.TX_FRAME_MS
import com.syncmesh.app.protocol.TX_FRAME_SAMPLES
import com.syncmesh.app.protocol.nowMs
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Multi-source 48 kHz stereo PCM16 frame streamer for SyncMesh Leader mode.
 *
 * Supports three live-switchable sources producing exact 960-sample (3840-byte, 20 ms) frames:
 *   1. [LeadSourceType.TEST_TONE]: Built-in 48 kHz warm bass + stereo chord + air calibration groove
 *   2. [LeadSourceType.FILE]: Local MP3/AAC/WAV/FLAC/OGG decoded via MediaExtractor + MediaCodec,
 *      channel-normalized and linear-resampled to 48 kHz stereo with seamless EOF looping
 *   3. [LeadSourceType.SYSTEM_AUDIO]: Android 10+ AudioPlaybackCapture via MediaProjection + AudioRecord
 */
class AudioSourceStreamer(
    private val onFrameReady: (seq: Long, playAtLeaderMs: Long, pcmBytes: ByteArray) -> Unit,
    private val onStatusError: (String) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)
    private val sourceVersion = AtomicInteger(0)
    private val sequenceCounter = AtomicLong(0L)

    private val configLock = Any()
    private var appContext: Context? = null
    private var currentSourceType: LeadSourceType = LeadSourceType.TEST_TONE
    private var localFileUri: Uri? = null
    private var mediaProjection: MediaProjection? = null

    private var workerThread: Thread? = null

    fun setTestToneSource() {
        synchronized(configLock) {
            currentSourceType = LeadSourceType.TEST_TONE
            sourceVersion.incrementAndGet()
        }
    }

    fun setLocalFileSource(context: Context, uri: Uri) {
        synchronized(configLock) {
            appContext = context.applicationContext
            localFileUri = uri
            currentSourceType = LeadSourceType.FILE
            sourceVersion.incrementAndGet()
        }
    }

    fun setSystemAudioSource(context: Context, projection: MediaProjection) {
        synchronized(configLock) {
            appContext = context.applicationContext
            mediaProjection = projection
            currentSourceType = LeadSourceType.SYSTEM_AUDIO
            sourceVersion.incrementAndGet()
        }
    }

    fun clearSystemAudioProjection() {
        synchronized(configLock) {
            mediaProjection = null
            if (currentSourceType == LeadSourceType.SYSTEM_AUDIO) {
                currentSourceType = LeadSourceType.TEST_TONE
                sourceVersion.incrementAndGet()
            }
        }
    }

    fun setPlaying(isPlaying: Boolean) {
        playing.set(isPlaying)
    }

    fun isPlaying(): Boolean = playing.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val thread = Thread({ runStreamerLoop() }, "SyncMesh-SourceStreamer").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        playing.set(false)
        sourceVersion.incrementAndGet()
        try {
            workerThread?.interrupt()
            workerThread?.join(1500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        workerThread = null
    }

    private fun runStreamerLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val frameBuf = ByteArray(TX_FRAME_BYTES)
        val grooveGen = CalibrationGrooveGenerator()

        while (running.get()) {
            if (!playing.get()) {
                sleepQuietly(20L)
                continue
            }

            val versionSnapshot: Int
            val sourceType: LeadSourceType
            val ctx: Context?
            val fileUri: Uri?
            val projection: MediaProjection?

            synchronized(configLock) {
                versionSnapshot = sourceVersion.get()
                sourceType = currentSourceType
                ctx = appContext
                fileUri = localFileUri
                projection = mediaProjection
            }

            when (sourceType) {
                LeadSourceType.TEST_TONE -> runTestToneLoop(versionSnapshot, grooveGen, frameBuf)
                LeadSourceType.FILE -> {
                    if (ctx != null && fileUri != null) {
                        runFileDecodeLoop(versionSnapshot, ctx, fileUri, frameBuf)
                    } else {
                        onStatusError("No audio file selected; playing calibration groove")
                        setTestToneSource()
                    }
                }
                LeadSourceType.SYSTEM_AUDIO -> {
                    if (ctx != null && projection != null) {
                        runSystemAudioLoop(versionSnapshot, ctx, projection, frameBuf)
                    } else {
                        onStatusError("System audio permission missing; switching to calibration groove")
                        setTestToneSource()
                    }
                }
            }
        }
    }

    private fun runTestToneLoop(
        versionSnapshot: Int,
        groove: CalibrationGrooveGenerator,
        frameBuf: ByteArray
    ) {
        var baseStartNs = System.nanoTime()
        var baseLeaderMs = nowMs() + LEAD_BUFFER_MS
        var frameIdx = 0L

        while (running.get() && playing.get() && sourceVersion.get() == versionSnapshot) {
            val targetNs = baseStartNs + frameIdx * FRAME_DURATION_NS
            val remainingNs = targetNs - System.nanoTime()
            if (remainingNs > 1_000_000L) {
                sleepQuietly(remainingNs / 1_000_000L)
            } else if (remainingNs < -200_000_000L) {
                // Re-anchor cleanly if thread stalled
                baseStartNs = System.nanoTime()
                baseLeaderMs = nowMs() + LEAD_BUFFER_MS
                frameIdx = 0L
            }

            if (!running.get() || !playing.get() || sourceVersion.get() != versionSnapshot) break

            groove.fillFrame(frameBuf, TX_FRAME_SAMPLES)
            val seq = sequenceCounter.incrementAndGet()
            val playAt = baseLeaderMs + frameIdx * TX_FRAME_MS
            frameIdx++
            onFrameReady(seq, playAt, frameBuf)
        }
    }

    private fun runFileDecodeLoop(
        versionSnapshot: Int,
        context: Context,
        uri: Uri,
        frameBuf: ByteArray
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }

            if (audioTrackIndex < 0 || trackFormat == null) {
                onStatusError("Selected file contains no audio track")
                setTestToneSource()
                return
            }

            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("Missing audio MIME type")
            extractor.selectTrack(audioTrackIndex)

            var srcSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                SAMPLE_RATE
            }
            var srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                2
            }
            var pcmEncoding = if (trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            val resampler = StereoLinearResampler(srcSampleRate, SAMPLE_RATE)
            val fifo = PcmByteFifo(FRAME_BYTES * 8)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputEos = false

            var baseStartNs = System.nanoTime()
            var baseLeaderMs = nowMs() + LEAD_BUFFER_MS
            var frameIdx = 0L

            while (running.get() && playing.get() && sourceVersion.get() == versionSnapshot) {
                // Decode until we have at least one 5 ms sub-MTU 48 kHz stereo frame in FIFO
                var decodeSteps = 0
                while (fifo.available() < TX_FRAME_BYTES &&
                    decodeSteps < 64 &&
                    running.get() &&
                    playing.get() &&
                    sourceVersion.get() == versionSnapshot
                ) {
                    decodeSteps++
                    if (!inputEos) {
                        val inIdx = codec.dequeueInputBuffer(5_000L)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                val sampleSize = extractor.readSampleData(inBuf, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(
                                        inIdx,
                                        0,
                                        0,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputEos = true
                                } else {
                                    codec.queueInputBuffer(
                                        inIdx,
                                        0,
                                        sampleSize,
                                        extractor.sampleTime.coerceAtLeast(0L),
                                        0
                                    )
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 5_000L)
                    when {
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                outBuf.order(ByteOrder.LITTLE_ENDIAN)
                                resampler.pushDecodedBuffer(
                                    buf = outBuf,
                                    byteCount = bufferInfo.size,
                                    srcChannels = srcChannels,
                                    pcmEncoding = pcmEncoding,
                                    destFifo = fifo
                                )
                            }
                            codec.releaseOutputBuffer(outIdx, false)

                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                // Seamless loop at EOF
                                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                                codec.flush()
                                inputEos = false
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFmt = codec.outputFormat
                            if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                srcSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                resampler.updateSourceRate(srcSampleRate)
                            }
                            if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                srcChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                            if (newFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = newFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                    }
                }

                if (fifo.available() < TX_FRAME_BYTES) {
                    continue
                }

                val targetNs = baseStartNs + frameIdx * FRAME_DURATION_NS
                val remainingNs = targetNs - System.nanoTime()
                if (remainingNs > 1_000_000L) {
                    sleepQuietly(remainingNs / 1_000_000L)
                } else if (remainingNs < -200_000_000L) {
                    baseStartNs = System.nanoTime()
                    baseLeaderMs = nowMs() + LEAD_BUFFER_MS
                    frameIdx = 0L
                }

                if (!running.get() || !playing.get() || sourceVersion.get() != versionSnapshot) break

                fifo.readExact(frameBuf, TX_FRAME_BYTES)
                val seq = sequenceCounter.incrementAndGet()
                val playAt = baseLeaderMs + frameIdx * TX_FRAME_MS
                frameIdx++
                onFrameReady(seq, playAt, frameBuf)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Local file decoding failed for $uri", t)
            onStatusError("File decode error: ${t.message ?: "unsupported format"}")
            setTestToneSource()
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Throwable) {
            }
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun runSystemAudioLoop(
        versionSnapshot: Int,
        context: Context,
        projection: MediaProjection,
        frameBuf: ByteArray
    ) {
        val hasRecordPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasRecordPerm) {
            onStatusError("RECORD_AUDIO permission required for system audio capture")
            setTestToneSource()
            return
        }

        var audioRecord: AudioRecord? = null
        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 2)

            audioRecord = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf, FRAME_BYTES * 4))
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord failed to initialize for system capture")
            }

            audioRecord.startRecording()

            var baseLeaderMs = nowMs() + SYS_AUDIO_LEAD_BUFFER_MS
            var frameIdx = 0L

            while (running.get() && playing.get() && sourceVersion.get() == versionSnapshot) {
                var offset = 0
                var readFailed = false
                while (offset < TX_FRAME_BYTES &&
                    running.get() &&
                    playing.get() &&
                    sourceVersion.get() == versionSnapshot
                ) {
                    val read = audioRecord.read(
                        frameBuf,
                        offset,
                        TX_FRAME_BYTES - offset,
                        AudioRecord.READ_BLOCKING
                    )
                    if (read < 0) {
                        Log.w(TAG, "AudioRecord.read returned error: $read")
                        readFailed = true
                        break
                    }
                    offset += read
                }

                if (readFailed) {
                    onStatusError("System audio capture stopped")
                    clearSystemAudioProjection()
                    break
                }
                if (offset < TX_FRAME_BYTES) break

                val expectedNowPlayAt = nowMs() + SYS_AUDIO_LEAD_BUFFER_MS
                var playAt = baseLeaderMs + frameIdx * TX_FRAME_MS
                if (abs(expectedNowPlayAt - playAt) > 75L) {
                    // Re-anchor smoothly if capture clock drifted or resumed after silence block
                    baseLeaderMs = expectedNowPlayAt
                    frameIdx = 0L
                    playAt = baseLeaderMs
                }
                val seq = sequenceCounter.incrementAndGet()
                frameIdx++
                onFrameReady(seq, playAt, frameBuf)
            }
        } catch (se: SecurityException) {
            Log.e(TAG, "System audio capture security error", se)
            onStatusError("System audio capture denied: ${se.message ?: "permission required"}")
            clearSystemAudioProjection()
        } catch (t: Throwable) {
            Log.e(TAG, "System audio capture failed", t)
            onStatusError("System audio error: ${t.message ?: "capture unavailable"}")
            clearSystemAudioProjection()
        } finally {
            try {
                audioRecord?.stop()
            } catch (_: Throwable) {
            }
            try {
                audioRecord?.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Compact byte ring buffer to assemble exact 3840-byte output frames from arbitrary codec chunks.
     */
    private class PcmByteFifo(initialCapacity: Int) {
        private var data = ByteArray(initialCapacity)
        private var head = 0
        private var tail = 0
        private var size = 0

        fun available(): Int = size

        fun writeSamplePair(lSample: Int, rSample: Int) {
            if (size + 4 > data.size) {
                grow(maxOf(data.size * 2, size + 4096))
            }
            val l = lSample.coerceIn(-32768, 32767)
            val r = rSample.coerceIn(-32768, 32767)
            putByte((l and 0xFF).toByte())
            putByte(((l shr 8) and 0xFF).toByte())
            putByte((r and 0xFF).toByte())
            putByte(((r shr 8) and 0xFF).toByte())
        }

        private fun putByte(b: Byte) {
            data[tail] = b
            tail++
            if (tail == data.size) tail = 0
            size++
        }

        fun readExact(dest: ByteArray, length: Int) {
            var remaining = length
            var dstOff = 0
            while (remaining > 0) {
                val chunk = minOf(remaining, data.size - head)
                System.arraycopy(data, head, dest, dstOff, chunk)
                head += chunk
                if (head == data.size) head = 0
                dstOff += chunk
                remaining -= chunk
                size -= chunk
            }
        }

        private fun grow(newCap: Int) {
            val next = ByteArray(newCap)
            val firstPart = minOf(size, data.size - head)
            System.arraycopy(data, head, next, 0, firstPart)
            if (size > firstPart) {
                System.arraycopy(data, 0, next, firstPart, size - firstPart)
            }
            data = next
            head = 0
            tail = size
        }
    }

    /**
     * Streaming stereo linear resampler converting decoded PCM16/PCM_FLOAT chunks of any
     * sample rate and channel count into continuous 48 kHz stereo PCM16 frames.
     */
    private class StereoLinearResampler(
        srcRate: Int,
        private val dstRate: Int
    ) {
        private var step: Double = srcRate.coerceAtLeast(8000).toDouble() / dstRate.toDouble()
        private var phase: Double = 0.0
        private var hasPrev = false
        private var prevL = 0f
        private var prevR = 0f

        private var stereoL = FloatArray(4096)
        private var stereoR = FloatArray(4096)

        fun updateSourceRate(newSrcRate: Int) {
            step = newSrcRate.coerceAtLeast(8000).toDouble() / dstRate.toDouble()
        }

        fun pushDecodedBuffer(
            buf: java.nio.ByteBuffer,
            byteCount: Int,
            srcChannels: Int,
            pcmEncoding: Int,
            destFifo: PcmByteFifo
        ) {
            val channels = srcChannels.coerceAtLeast(1)
            val isFloat = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
            val bytesPerSample = if (isFloat) 4 else 2
            val frameStride = channels * bytesPerSample
            val srcFrames = byteCount / frameStride
            if (srcFrames <= 0) return

            if (stereoL.size < srcFrames) {
                stereoL = FloatArray(srcFrames)
                stereoR = FloatArray(srcFrames)
            }

            if (isFloat) {
                for (i in 0 until srcFrames) {
                    val l = (buf.float.coerceIn(-1f, 1f) * 32767f)
                    val r = if (channels >= 2) (buf.float.coerceIn(-1f, 1f) * 32767f) else l
                    for (skip in 2 until channels) {
                        buf.float
                    }
                    stereoL[i] = l
                    stereoR[i] = r
                }
            } else {
                for (i in 0 until srcFrames) {
                    val l = buf.short.toFloat()
                    val r = if (channels >= 2) buf.short.toFloat() else l
                    for (skip in 2 until channels) {
                        buf.short
                    }
                    stereoL[i] = l
                    stereoR[i] = r
                }
            }

            if (abs(step - 1.0) < 1e-6) {
                for (i in 0 until srcFrames) {
                    destFifo.writeSamplePair(stereoL[i].roundToInt(), stereoR[i].roundToInt())
                }
                prevL = stereoL[srcFrames - 1]
                prevR = stereoR[srcFrames - 1]
                hasPrev = true
                return
            }

            if (!hasPrev) {
                prevL = stereoL[0]
                prevR = stereoR[0]
                hasPrev = true
            }

            // Index -1 refers to (prevL, prevR); 0..srcFrames-1 refer to current chunk
            var pos = phase
            val lastIdx = (srcFrames - 1).toDouble()
            while (pos <= lastIdx) {
                val idx = kotlin.math.floor(pos).toInt()
                val frac = (pos - idx.toDouble()).toFloat()

                val l0: Float
                val r0: Float
                val l1: Float
                val r1: Float
                if (idx < 0) {
                    l0 = prevL
                    r0 = prevR
                    l1 = stereoL[0]
                    r1 = stereoR[0]
                } else {
                    l0 = stereoL[idx]
                    r0 = stereoR[idx]
                    val nextIdx = (idx + 1).coerceAtMost(srcFrames - 1)
                    l1 = stereoL[nextIdx]
                    r1 = stereoR[nextIdx]
                }

                val outL = (l0 + (l1 - l0) * frac).roundToInt()
                val outR = (r0 + (r1 - r0) * frac).roundToInt()
                destFifo.writeSamplePair(outL, outR)
                pos += step
            }

            phase = pos - srcFrames.toDouble()
            prevL = stereoL[srcFrames - 1]
            prevR = stereoR[srcFrames - 1]
        }
    }

    /**
     * Warm musical stereo 48 kHz calibration groove designed for dialing in a 2.1 setup
     * (deep 55-110 Hz bass pulse for woofer + panned stereo chords + crisp 4-8 kHz air shimmer).
     */
    private class CalibrationGrooveGenerator {
        private var sampleIndex = 0L
        private var kickPhase = 0.0
        private var bassPhase = 0.0
        private var airPhase = 0.0
        private val chordPhases = DoubleArray(4)

        // 4-bar warm progression (Am9 -> Fmaj7 -> Cmaj7 -> G6)
        private val bassFreqs = doubleArrayOf(55.0, 65.41, 73.42, 61.74)
        private val chords = arrayOf(
            doubleArrayOf(220.0, 261.63, 329.63, 493.88),
            doubleArrayOf(174.61, 220.0, 261.63, 329.63),
            doubleArrayOf(261.63, 329.63, 392.0, 493.88),
            doubleArrayOf(196.0, 246.94, 293.66, 329.63)
        )

        fun fillFrame(outPcm: ByteArray, samples: Int = TX_FRAME_SAMPLES) {
            var outIdx = 0
            val twoPiOverFs = 2.0 * PI / SAMPLE_RATE.toDouble()

            for (i in 0 until samples) {
                val tSec = sampleIndex.toDouble() / SAMPLE_RATE.toDouble()
                val beatTime = tSec % 0.5 // 120 BPM quarter-note
                val barIndex = ((tSec / 2.0).toInt()) and 3

                // Sub-bass kick punch (sweeps 115 Hz -> 52 Hz) for woofer crossover check
                val kickFreq = 52.0 + 63.0 * exp(-beatTime * 22.0)
                val kickEnv = exp(-beatTime * 8.5)
                kickPhase += twoPiOverFs * kickFreq
                if (kickPhase > 2.0 * PI) kickPhase -= 2.0 * PI
                val kick = sin(kickPhase) * kickEnv * 0.34

                // Warm sub-bass note locked to chord root (55 - 73 Hz)
                val bassFreq = bassFreqs[barIndex]
                bassPhase += twoPiOverFs * bassFreq
                if (bassPhase > 2.0 * PI) bassPhase -= 2.0 * PI
                val bassEnv = 0.55 + 0.45 * sin(2.0 * PI * tSec * 2.0)
                val bass = (sin(bassPhase) + 0.25 * sin(bassPhase * 2.0)) * bassEnv * 0.20

                // Stereo Rhodes-style warm pad (gently panned L/R so WIDE_360 & L/R split are vivid)
                val notes = chords[barIndex]
                var padL = 0.0
                var padR = 0.0
                val padEnv = 0.65 + 0.35 * sin(2.0 * PI * tSec * 0.5)
                for (n in 0..3) {
                    chordPhases[n] += twoPiOverFs * notes[n]
                    if (chordPhases[n] > 2.0 * PI) chordPhases[n] -= 2.0 * PI
                    val voice = sin(chordPhases[n]) * 0.065 * padEnv
                    val panL = if (n % 2 == 0) 0.78 else 0.32
                    val panR = 1.1 - panL
                    padL += voice * panL
                    padR += voice * panR
                }

                // Crisp off-beat high-frequency shimmer (3.6 kHz + 7.2 kHz) for soundbar tweeter clarity
                val halfBeat = (tSec + 0.25) % 0.5
                val hatEnv = exp(-halfBeat * 45.0)
                airPhase += twoPiOverFs * 3600.0
                if (airPhase > 2.0 * PI) airPhase -= 2.0 * PI
                val shimmer = (sin(airPhase) * 0.6 + sin(airPhase * 2.03) * 0.4) * hatEnv * 0.14

                val sampleL = ((kick + bass + padL + shimmer * 0.85).coerceIn(-0.95, 0.95) * 32767.0).roundToInt()
                val sampleR = ((kick + bass + padR + shimmer * 1.0).coerceIn(-0.95, 0.95) * 32767.0).roundToInt()

                outPcm[outIdx] = (sampleL and 0xFF).toByte()
                outPcm[outIdx + 1] = ((sampleL shr 8) and 0xFF).toByte()
                outPcm[outIdx + 2] = (sampleR and 0xFF).toByte()
                outPcm[outIdx + 3] = ((sampleR shr 8) and 0xFF).toByte()
                outIdx += 4
                sampleIndex++
            }
        }
    }

    companion object {
        private const val TAG = "AudioSourceStreamer"
        private const val FRAME_DURATION_NS = TX_FRAME_MS * 1_000_000L
        private const val SYS_AUDIO_LEAD_BUFFER_MS = 120L
    }
}

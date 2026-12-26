package com.syncmesh.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import com.syncmesh.app.dsp.SyncMeshDsp
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.FRAME_BYTES
import com.syncmesh.app.protocol.SAMPLE_RATE
import com.syncmesh.app.protocol.TX_FRAME_BYTES
import com.syncmesh.app.protocol.TX_FRAME_MS
import com.syncmesh.app.protocol.TX_FRAME_SAMPLES
import com.syncmesh.app.protocol.nowMs
import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Jitter-buffered, low-latency synchronized AudioTrack player for SyncMesh.
 *
 * Supports variable-length SM01 frames (both 5 ms / 240-sample sub-MTU frames and
 * legacy 20 ms / 960-sample frames), scheduled at:
 *   playAtLocalMs = playAtLeaderMs + round(clockOffsetMs) + delayMs
 *
 * Uses a smooth [-55 ms, +55 ms] steady-state window once locked to ride out 2.4 GHz Wi-Fi
 * jitter without drops, plus 5 ms raised-cosine fade-out/fade-in PLC across any silence gap
 * so lost Wi-Fi packets never click or pop. Also supports direct raw calibration PCM playback.
 */
class SyncAudioPlayer(
    private val clockOffsetProvider: () -> Double = { 0.0 }
) {
    private class ScheduledFrame(
        var seq: Long,
        var playAtLeaderMs: Long,
        var pcm: ByteArray,
        var lengthBytes: Int
    )

    private class CalibrationRequest(
        val pcm: ByteArray,
        val startLatch: CountDownLatch = CountDownLatch(1),
        val startTimeMs: AtomicLong = AtomicLong(0L)
    )

    val dsp = SyncMeshDsp()

    private val queueLock = Any()
    private val frameQueue = PriorityQueue<ScheduledFrame>(
        64,
        compareBy<ScheduledFrame> { it.playAtLeaderMs }.thenBy { it.seq }
    )
    private val bufferPool = ArrayDeque<ByteArray>(MAX_POOL_SIZE)
    private val nodePool = ArrayDeque<ScheduledFrame>(MAX_POOL_SIZE)

    private val running = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)
    private val flushRequested = AtomicBoolean(false)

    // Calibration playback coordination
    private val calWakeLock = Object()
    private val pendingCalRequest = AtomicReference<CalibrationRequest?>(null)
    private val calStopRequested = AtomicBoolean(false)

    @Volatile
    var delayMs: Int = 0
        private set

    private val droppedLateCounter = AtomicLong(0L)
    private val silenceFramesCounter = AtomicLong(0L)

    val droppedLate: Long
        get() = droppedLateCounter.get()

    val silenceFrames: Long
        get() = silenceFramesCounter.get()

    val rmsL: Float
        get() = if (playing.get()) dsp.lastRmsL else 0f

    val rmsR: Float
        get() = if (playing.get()) dsp.lastRmsR else 0f

    private val fadeIn240 = FloatArray(TX_FRAME_SAMPLES) { i ->
        (0.5 * (1.0 - cos(PI * i.toDouble() / (TX_FRAME_SAMPLES - 1).toDouble()))).toFloat()
    }
    private val fadeOut240 = FloatArray(TX_FRAME_SAMPLES) { i ->
        (0.5 * (1.0 + cos(PI * i.toDouble() / (TX_FRAME_SAMPLES - 1).toDouble()))).toFloat()
    }

    private var playbackThread: Thread? = null

    fun setDelayMs(newDelayMs: Int) {
        delayMs = newDelayMs.coerceIn(-300, 300)
    }

    fun setVolume(volume: Float) {
        dsp.setVolume(volume)
    }

    fun setDsp(config: DspConfig) {
        dsp.setDsp(config)
    }

    fun setPlaying(isPlaying: Boolean) {
        val prev = playing.getAndSet(isPlaying)
        if (!isPlaying && prev) {
            flush()
        }
        synchronized(calWakeLock) {
            calWakeLock.notifyAll()
        }
    }

    fun isPlaying(): Boolean = playing.get()

    fun flush() {
        synchronized(queueLock) {
            while (frameQueue.isNotEmpty()) {
                recycleFrameLocked(frameQueue.poll()!!)
            }
        }
        dsp.requestReset()
        flushRequested.set(true)
    }

    fun resetCounters() {
        droppedLateCounter.set(0L)
        silenceFramesCounter.set(0L)
    }

    /**
     * Play raw 48 kHz stereo PCM16 calibration audio directly through the active AudioTrack
     * (bypassing EQ & jitter scheduling, applying current speaker digital volume), and return
     * the exact monotonic [nowMs] timestamp when playback begins.
     */
    fun playCalibrationPcm(pcmBytes: ByteArray): Long {
        if (!running.get() || pcmBytes.size < 4) return nowMs()
        val vol = dsp.getVolume().coerceIn(0f, 1f)
        val scaled = scalePcm16Stereo(pcmBytes, vol)
        calStopRequested.set(false)
        playing.set(false)
        flush()

        val req = CalibrationRequest(scaled)
        pendingCalRequest.set(req)
        synchronized(calWakeLock) {
            calWakeLock.notifyAll()
        }
        try {
            req.startLatch.await(600L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val started = req.startTimeMs.get()
        return if (started > 0L) started else nowMs()
    }

    fun stopCalibrationAudio() {
        calStopRequested.set(true)
        pendingCalRequest.set(null)
        synchronized(calWakeLock) {
            calWakeLock.notifyAll()
        }
    }

    private fun scalePcm16Stereo(src: ByteArray, volume: Float): ByteArray {
        val len = src.size and 3.inv()
        if (volume >= 0.999f) {
            return if (len == src.size) src.copyOf() else src.copyOf(len)
        }
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val sL = ((src[off + 1].toInt()) shl 8) or (src[off].toInt() and 0xFF)
            val sR = ((src[off + 3].toInt()) shl 8) or (src[off + 2].toInt() and 0xFF)
            val oL = (sL * volume).roundToInt().coerceIn(-32768, 32767)
            val oR = (sR * volume).roundToInt().coerceIn(-32768, 32767)
            out[off] = (oL and 0xFF).toByte()
            out[off + 1] = ((oL shr 8) and 0xFF).toByte()
            out[off + 2] = (oR and 0xFF).toByte()
            out[off + 3] = ((oR shr 8) and 0xFF).toByte()
            off += 4
        }
        return out
    }

    /**
     * Enqueue a PCM16 stereo frame (240..960 samples) for scheduled playback.
     * Copies from [srcBytes] starting at [offset] into a pooled buffer with zero allocations.
     */
    fun enqueueFrame(
        seq: Long,
        playAtLeaderMs: Long,
        srcBytes: ByteArray,
        offset: Int = 0,
        length: Int = srcBytes.size - offset
    ) {
        if (!running.get() || !playing.get()) return
        val copyLen = minOf(length, FRAME_BYTES, srcBytes.size - offset).coerceAtLeast(0) and 3.inv()
        if (copyLen < 4) return

        synchronized(queueLock) {
            while (frameQueue.size >= MAX_QUEUE_FRAMES) {
                val dropped = frameQueue.poll() ?: break
                recycleFrameLocked(dropped)
                droppedLateCounter.incrementAndGet()
            }

            val pcmBuf = if (bufferPool.isNotEmpty()) {
                bufferPool.removeLast()
            } else {
                ByteArray(FRAME_BYTES)
            }
            System.arraycopy(srcBytes, offset, pcmBuf, 0, copyLen)

            val frame = if (nodePool.isNotEmpty()) {
                nodePool.removeLast().apply {
                    this.seq = seq
                    this.playAtLeaderMs = playAtLeaderMs
                    this.pcm = pcmBuf
                    this.lengthBytes = copyLen
                }
            } else {
                ScheduledFrame(seq, playAtLeaderMs, pcmBuf, copyLen)
            }
            frameQueue.add(frame)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val thread = Thread({ runPlaybackLoop() }, "SyncMesh-AudioPlayer").apply {
            isDaemon = true
        }
        playbackThread = thread
        thread.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        playing.set(false)
        calStopRequested.set(true)
        pendingCalRequest.set(null)
        flush()
        synchronized(calWakeLock) {
            calWakeLock.notifyAll()
        }
        try {
            playbackThread?.interrupt()
            playbackThread?.join(1000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        playbackThread = null
    }

    private fun recycleFrameLocked(frame: ScheduledFrame) {
        if (bufferPool.size < MAX_POOL_SIZE) {
            bufferPool.addLast(frame.pcm)
        }
        if (nodePool.size < MAX_POOL_SIZE) {
            nodePool.addLast(frame)
        }
    }

    private fun createAudioTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_BYTES * 2)
        val bufferSize = maxOf(minBuf, FRAME_BYTES * 4)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        return try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (e: UnsupportedOperationException) {
            Log.w(TAG, "Low-latency AudioTrack unavailable, falling back to default", e)
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }
    }

    private fun applyPlcFadeIn(pcm: ByteArray, byteLength: Int) {
        val samples = minOf(byteLength / 4, TX_FRAME_SAMPLES)
        var off = 0
        for (i in 0 until samples) {
            val g = fadeIn240[i]
            val sL = ((pcm[off + 1].toInt()) shl 8) or (pcm[off].toInt() and 0xFF)
            val sR = ((pcm[off + 3].toInt()) shl 8) or (pcm[off + 2].toInt() and 0xFF)
            val oL = (sL * g).roundToInt().coerceIn(-32768, 32767)
            val oR = (sR * g).roundToInt().coerceIn(-32768, 32767)
            pcm[off] = (oL and 0xFF).toByte()
            pcm[off + 1] = ((oL shr 8) and 0xFF).toByte()
            pcm[off + 2] = (oR and 0xFF).toByte()
            pcm[off + 3] = ((oR shr 8) and 0xFF).toByte()
            off += 4
        }
    }

    private fun buildPlcFadeOut(lastTail: ByteArray, dst: ByteArray) {
        var off = 0
        for (i in 0 until TX_FRAME_SAMPLES) {
            val g = fadeOut240[i]
            val sL = ((lastTail[off + 1].toInt()) shl 8) or (lastTail[off].toInt() and 0xFF)
            val sR = ((lastTail[off + 3].toInt()) shl 8) or (lastTail[off + 2].toInt() and 0xFF)
            val oL = (sL * g).roundToInt().coerceIn(-32768, 32767)
            val oR = (sR * g).roundToInt().coerceIn(-32768, 32767)
            dst[off] = (oL and 0xFF).toByte()
            dst[off + 1] = ((oL shr 8) and 0xFF).toByte()
            dst[off + 2] = (oR and 0xFF).toByte()
            dst[off + 3] = ((oR shr 8) and 0xFF).toByte()
            off += 4
        }
    }

    private fun saveGoodTail(outPcm: ByteArray, byteLength: Int, lastTail: ByteArray) {
        if (byteLength >= TX_FRAME_BYTES) {
            System.arraycopy(outPcm, byteLength - TX_FRAME_BYTES, lastTail, 0, TX_FRAME_BYTES)
        } else if (byteLength >= 4) {
            // Repeat trailing audio into lastTail so fade-out starts smoothly
            var dst = 0
            while (dst < TX_FRAME_BYTES) {
                val chunk = minOf(byteLength, TX_FRAME_BYTES - dst)
                System.arraycopy(outPcm, 0, lastTail, dst, chunk)
                dst += chunk
            }
        }
    }

    private fun runPlaybackLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not elevate audio playback thread priority", t)
        }

        val audioTrack = try {
            createAudioTrack()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize AudioTrack", t)
            running.set(false)
            return
        }

        val outPcm = ByteArray(FRAME_BYTES)
        val silence5ms = ByteArray(TX_FRAME_BYTES)
        val lastTail5ms = ByteArray(TX_FRAME_BYTES)
        val plcFadeOut5ms = ByteArray(TX_FRAME_BYTES)

        var trackActive = false
        var lastWriteAtMs = 0L
        var consecutiveSilence = 0
        var inSilenceGap = false
        var hasGoodTail = false

        try {
            while (running.get()) {
                // Handle direct calibration chirp/tone playback immediately
                val calReq = pendingCalRequest.getAndSet(null)
                if (calReq != null) {
                    if (trackActive) {
                        safePauseAndFlush(audioTrack)
                        trackActive = false
                    }
                    inSilenceGap = false
                    hasGoodTail = false
                    consecutiveSilence = 0
                    try {
                        audioTrack.play()
                        calReq.startTimeMs.set(nowMs())
                        calReq.startLatch.countDown()

                        val pcm = calReq.pcm
                        var offset = 0
                        while (offset < pcm.size &&
                            running.get() &&
                            !calStopRequested.get() &&
                            pendingCalRequest.get() == null
                        ) {
                            val chunk = minOf(TX_FRAME_BYTES, pcm.size - offset)
                            val written = audioTrack.write(pcm, offset, chunk, AudioTrack.WRITE_BLOCKING)
                            if (written < 0) break
                            offset += chunk
                        }
                        // Pad 40 ms of silence so Bluetooth A2DP flushes the tail cleanly
                        var pad = 0
                        while (pad < 8 &&
                            running.get() &&
                            !calStopRequested.get() &&
                            pendingCalRequest.get() == null
                        ) {
                            audioTrack.write(silence5ms, 0, TX_FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
                            pad++
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "Calibration PCM playback error: ${t.message}")
                        calReq.startLatch.countDown()
                    } finally {
                        safePauseAndFlush(audioTrack)
                    }
                    continue
                }

                if (flushRequested.getAndSet(false)) {
                    if (trackActive) {
                        safePauseAndFlush(audioTrack)
                        trackActive = false
                    }
                    consecutiveSilence = 0
                    inSilenceGap = false
                    hasGoodTail = false
                }

                if (!playing.get()) {
                    if (trackActive) {
                        safePauseAndFlush(audioTrack)
                        trackActive = false
                    }
                    consecutiveSilence = 0
                    inSilenceGap = false
                    hasGoodTail = false
                    synchronized(calWakeLock) {
                        if (running.get() && !playing.get() && pendingCalRequest.get() == null) {
                            try {
                                calWakeLock.wait(10L)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        }
                    }
                    continue
                }

                val now = nowMs()
                val offsetRounded = clockOffsetProvider().roundToLong()
                val currentDelay = delayMs.toLong()
                val activeWindowMs = if (trackActive) STEADY_WINDOW_MS else INITIAL_LOCK_WINDOW_MS

                var readyFrame: ScheduledFrame? = null
                var waitMs = -1L

                synchronized(queueLock) {
                    while (frameQueue.isNotEmpty()) {
                        val head = frameQueue.peek()!!
                        val playAtLocalMs = head.playAtLeaderMs + offsetRounded + currentDelay
                        val delta = playAtLocalMs - now

                        if (delta < -STALE_THRESHOLD_MS) {
                            // Drop genuinely stale frame (> 55 ms late) to stay phase-locked with Leader
                            frameQueue.poll()
                            recycleFrameLocked(head)
                            droppedLateCounter.incrementAndGet()
                        } else if (delta > activeWindowMs) {
                            // Head frame is still in the future
                            waitMs = delta
                            break
                        } else {
                            // Ready to output right now (within smooth [-55 ms, +55 ms] steady-state window)
                            readyFrame = frameQueue.poll()
                            break
                        }
                    }
                }

                val frame = readyFrame
                if (frame != null) {
                    if (!trackActive) {
                        audioTrack.play()
                        trackActive = true
                    }
                    val frameBytes = frame.lengthBytes
                    val frameSamples = frameBytes / 4
                    dsp.processPcm16(frame.pcm, outPcm, frameSamples)
                    synchronized(queueLock) {
                        recycleFrameLocked(frame)
                    }

                    if (inSilenceGap) {
                        // Click-free 5 ms cosine fade-in when resuming from a gap
                        applyPlcFadeIn(outPcm, frameBytes)
                        inSilenceGap = false
                    }
                    saveGoodTail(outPcm, frameBytes, lastTail5ms)
                    hasGoodTail = true

                    val written = audioTrack.write(outPcm, 0, frameBytes, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        Log.w(TAG, "AudioTrack write error: $written")
                    }
                    lastWriteAtMs = nowMs()
                    consecutiveSilence = 0
                } else if (waitMs > activeWindowMs) {
                    if (trackActive && waitMs > GAP_SILENCE_THRESHOLD_MS && (now - lastWriteAtMs) >= TX_FRAME_MS) {
                        // Smooth 5 ms cosine PLC fade-out on first gap frame, then 5 ms silence
                        if (!inSilenceGap && hasGoodTail) {
                            buildPlcFadeOut(lastTail5ms, plcFadeOut5ms)
                            audioTrack.write(plcFadeOut5ms, 0, TX_FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
                            inSilenceGap = true
                            hasGoodTail = false
                        } else {
                            audioTrack.write(silence5ms, 0, TX_FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
                            inSilenceGap = true
                        }
                        silenceFramesCounter.incrementAndGet()
                        lastWriteAtMs = nowMs()
                    } else {
                        val sleepTime = (waitMs - TARGET_LEAD_MS).coerceIn(1L, 4L)
                        sleepQuietly(sleepTime)
                    }
                } else {
                    // Queue is currently empty
                    if (trackActive) {
                        val elapsed = now - lastWriteAtMs
                        if (elapsed >= TX_FRAME_MS) {
                            if (consecutiveSilence < MAX_IDLE_SILENCE_FRAMES) {
                                if (!inSilenceGap && hasGoodTail) {
                                    buildPlcFadeOut(lastTail5ms, plcFadeOut5ms)
                                    audioTrack.write(plcFadeOut5ms, 0, TX_FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
                                    inSilenceGap = true
                                    hasGoodTail = false
                                } else {
                                    audioTrack.write(silence5ms, 0, TX_FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
                                    inSilenceGap = true
                                }
                                silenceFramesCounter.incrementAndGet()
                                lastWriteAtMs = nowMs()
                                consecutiveSilence++
                            } else {
                                safePauseAndFlush(audioTrack)
                                dsp.requestReset()
                                trackActive = false
                                consecutiveSilence = 0
                                inSilenceGap = false
                                hasGoodTail = false
                            }
                        } else {
                            sleepQuietly(2L)
                        }
                    } else {
                        sleepQuietly(4L)
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown
        } catch (t: Throwable) {
            Log.e(TAG, "Audio playback loop crashed", t)
        } finally {
            try {
                if (trackActive) {
                    safePauseAndFlush(audioTrack)
                }
                audioTrack.release()
            } catch (_: Throwable) {
            }
            synchronized(queueLock) {
                while (frameQueue.isNotEmpty()) {
                    recycleFrameLocked(frameQueue.poll()!!)
                }
            }
        }
    }

    private fun safePauseAndFlush(track: AudioTrack) {
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
            }
            track.flush()
        } catch (_: Throwable) {
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val TAG = "SyncAudioPlayer"
        private const val INITIAL_LOCK_WINDOW_MS = 20L
        private const val STEADY_WINDOW_MS = 55L
        private const val STALE_THRESHOLD_MS = 55L
        private const val TARGET_LEAD_MS = 10L
        private const val GAP_SILENCE_THRESHOLD_MS = 65L
        private const val MAX_IDLE_SILENCE_FRAMES = 60 // 60 * 5 ms = 300 ms before pausing quiet track
        private const val MAX_QUEUE_FRAMES = 160 // 800 ms capacity at 5 ms/frame
        private const val MAX_POOL_SIZE = 176
    }
}

package com.syncmesh.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import com.syncmesh.app.dsp.SyncMeshDsp
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.FRAME_BYTES
import com.syncmesh.app.protocol.FRAME_MS
import com.syncmesh.app.protocol.FRAME_SAMPLES
import com.syncmesh.app.protocol.SAMPLE_RATE
import com.syncmesh.app.protocol.nowMs
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

/**
 * Jitter-buffered, low-latency synchronized AudioTrack player for SyncMesh.
 *
 * Schedules incoming 20 ms PCM16 stereo frames at:
 *   playAtLocalMs = playAtLeaderMs + round(clockOffsetMs) + delayMs
 *
 * Drops stale frames (> 25 ms late), pads micro-gaps with 20 ms silence frames so playback
 * remains phase-locked to the Leader clock, and runs [SyncMeshDsp] in-place with zero
 * per-frame heap allocations on the urgent audio thread.
 */
class SyncAudioPlayer(
    private val clockOffsetProvider: () -> Double = { 0.0 }
) {
    private class ScheduledFrame(
        var seq: Long,
        var playAtLeaderMs: Long,
        var pcm: ByteArray
    )

    val dsp = SyncMeshDsp()

    private val queueLock = Any()
    private val frameQueue = PriorityQueue<ScheduledFrame>(32, compareBy<ScheduledFrame> { it.playAtLeaderMs }.thenBy { it.seq })
    private val bufferPool = ArrayDeque<ByteArray>(MAX_POOL_SIZE)
    private val nodePool = ArrayDeque<ScheduledFrame>(MAX_POOL_SIZE)

    private val running = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)
    private val flushRequested = AtomicBoolean(false)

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
     * Enqueue a 20 ms PCM16 stereo frame for scheduled playback.
     * Copies from [srcBytes] starting at [offset] into a pooled 3840-byte buffer.
     */
    fun enqueueFrame(
        seq: Long,
        playAtLeaderMs: Long,
        srcBytes: ByteArray,
        offset: Int = 0,
        length: Int = FRAME_BYTES
    ) {
        if (!running.get() || !playing.get()) return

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
            val copyLen = minOf(length, FRAME_BYTES, srcBytes.size - offset).coerceAtLeast(0)
            if (copyLen > 0) {
                System.arraycopy(srcBytes, offset, pcmBuf, 0, copyLen)
            }
            if (copyLen < FRAME_BYTES) {
                pcmBuf.fill(0, copyLen, FRAME_BYTES)
            }

            val frame = if (nodePool.isNotEmpty()) {
                nodePool.removeLast().apply {
                    this.seq = seq
                    this.playAtLeaderMs = playAtLeaderMs
                    this.pcm = pcmBuf
                }
            } else {
                ScheduledFrame(seq, playAtLeaderMs, pcmBuf)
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
        flush()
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
        val silencePcm = ByteArray(FRAME_BYTES)
        var trackActive = false
        var lastWriteAtMs = 0L
        var consecutiveSilence = 0

        try {
            while (running.get()) {
                if (flushRequested.getAndSet(false)) {
                    if (trackActive) {
                        safePauseAndFlush(audioTrack)
                        trackActive = false
                    }
                    consecutiveSilence = 0
                }

                if (!playing.get()) {
                    if (trackActive) {
                        safePauseAndFlush(audioTrack)
                        trackActive = false
                    }
                    consecutiveSilence = 0
                    sleepQuietly(15L)
                    continue
                }

                val now = nowMs()
                val offsetRounded = clockOffsetProvider().roundToLong()
                val currentDelay = delayMs.toLong()

                var readyFrame: ScheduledFrame? = null
                var waitMs = -1L

                synchronized(queueLock) {
                    while (frameQueue.isNotEmpty()) {
                        val head = frameQueue.peek()!!
                        val playAtLocalMs = head.playAtLeaderMs + offsetRounded + currentDelay
                        val delta = playAtLocalMs - now

                        if (delta < -STALE_THRESHOLD_MS) {
                            // Drop stale frame to stay phase-locked with Leader
                            frameQueue.poll()
                            recycleFrameLocked(head)
                            droppedLateCounter.incrementAndGet()
                        } else if (delta > SCHEDULE_WINDOW_MS) {
                            // Head frame is still in the future
                            waitMs = delta
                            break
                        } else {
                            // Ready to output right now (within [-25ms, +25ms])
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
                    dsp.processPcm16(frame.pcm, outPcm, FRAME_SAMPLES)
                    synchronized(queueLock) {
                        recycleFrameLocked(frame)
                    }
                    val written = audioTrack.write(outPcm, 0, FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        Log.w(TAG, "AudioTrack write error: $written")
                    }
                    lastWriteAtMs = nowMs()
                    consecutiveSilence = 0
                } else if (waitMs > SCHEDULE_WINDOW_MS) {
                    if (trackActive && waitMs > GAP_SILENCE_THRESHOLD_MS && (now - lastWriteAtMs) >= FRAME_MS) {
                        // Pad micro-gap with 20 ms silence so AudioTrack stays phase-locked
                        audioTrack.write(silencePcm, 0, FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
                        silenceFramesCounter.incrementAndGet()
                        lastWriteAtMs = nowMs()
                    } else {
                        val sleepTime = (waitMs - TARGET_LEAD_MS).coerceIn(1L, 8L)
                        sleepQuietly(sleepTime)
                    }
                } else {
                    // Queue is currently empty
                    if (trackActive) {
                        val elapsed = now - lastWriteAtMs
                        if (elapsed >= FRAME_MS) {
                            if (consecutiveSilence < MAX_IDLE_SILENCE_FRAMES) {
                                audioTrack.write(silencePcm, 0, FRAME_BYTES, AudioTrack.WRITE_BLOCKING)
                                silenceFramesCounter.incrementAndGet()
                                lastWriteAtMs = nowMs()
                                consecutiveSilence++
                            } else {
                                safePauseAndFlush(audioTrack)
                                dsp.requestReset()
                                trackActive = false
                                consecutiveSilence = 0
                            }
                        } else {
                            sleepQuietly(4L)
                        }
                    } else {
                        sleepQuietly(8L)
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
        private const val STALE_THRESHOLD_MS = 25L
        private const val SCHEDULE_WINDOW_MS = 25L
        private const val TARGET_LEAD_MS = 20L
        private const val GAP_SILENCE_THRESHOLD_MS = 40L
        private const val MAX_IDLE_SILENCE_FRAMES = 12 // 240 ms before pausing quiet track
        private const val MAX_QUEUE_FRAMES = 64
        private const val MAX_POOL_SIZE = 72
    }
}

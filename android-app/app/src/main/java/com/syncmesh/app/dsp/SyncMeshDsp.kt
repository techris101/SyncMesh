package com.syncmesh.app.dsp

import com.syncmesh.app.protocol.ChannelMode
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.EQ_Q
import com.syncmesh.app.protocol.FRAME_SAMPLES
import com.syncmesh.app.protocol.SAMPLE_RATE
import com.syncmesh.app.protocol.SyncMeshPresets
import com.syncmesh.app.protocol.TX_FRAME_SAMPLES
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Zero-allocation real-time Float32 DSP engine for SyncMesh (48 kHz stereo, 20 ms frames).
 *
 * Implements the exact 5-stage SM01 signal chain matching pc-client/syncmesh/dsp.py:
 *   1. Channel Routing & Spatial Width (STEREO / LEFT_ONLY / RIGHT_ONLY / MONO_SUM / WIDE_360)
 *   2. Phase Alignment (180-degree invert)
 *   3. 2nd-Order Butterworth HPF + LPF + 10-Band RBJ Peaking EQ (Direct Form II Transposed in FP64)
 *   4. Smooth 1-frame linear volume gain ramp
 *   5. C1-smooth tanh soft-clip limiter (threshold 0.8, ceiling 1.0)
 *
 * Pre-allocates dual filter banks and Float32 scratch buffers so [processPcm16] performs
 * ZERO heap allocations on the urgent audio thread, with raised-cosine 1-frame crossfades
 * whenever DSP parameters change live.
 */
class SyncMeshDsp(
    initialConfig: DspConfig = DspConfig(),
    initialVolume: Float = 1.0f,
    private val sampleRate: Int = SAMPLE_RATE
) {
    private class FilterBank {
        var config: DspConfig = DspConfig()
        var sectionCount: Int = 0

        // Double-precision normalized biquad coefficients & DF2T state for rock-solid
        // stability at 31 Hz / 40 Hz @ 48 kHz (matches scipy.signal.sosfilt float64).
        val b0 = DoubleArray(MAX_SECTIONS)
        val b1 = DoubleArray(MAX_SECTIONS)
        val b2 = DoubleArray(MAX_SECTIONS)
        val a1 = DoubleArray(MAX_SECTIONS)
        val a2 = DoubleArray(MAX_SECTIONS)

        val z1L = DoubleArray(MAX_SECTIONS)
        val z2L = DoubleArray(MAX_SECTIONS)
        val z1R = DoubleArray(MAX_SECTIONS)
        val z2R = DoubleArray(MAX_SECTIONS)

        fun resetStates() {
            for (i in 0 until MAX_SECTIONS) {
                z1L[i] = 0.0
                z2L[i] = 0.0
                z1R[i] = 0.0
                z2R[i] = 0.0
            }
        }

        fun configure(newConfig: DspConfig, fs: Int) {
            config = newConfig
            sectionCount = 0
            resetStates()

            val fsD = fs.toDouble()
            if (newConfig.hpHz > 0f) {
                addHighPass(newConfig.hpHz.toDouble(), fsD)
            }
            if (newConfig.lpHz > 0f) {
                addLowPass(newConfig.lpHz.toDouble(), fsD)
            }
            val bands = SyncMeshPresets.EQ_BANDS_HZ
            val gains = newConfig.eqGainsDb
            val count = minOf(bands.size, gains.size)
            for (i in 0 until count) {
                val gainDb = gains[i]
                if (abs(gainDb) >= 0.01f) {
                    addPeaking(bands[i].toDouble(), gainDb.toDouble(), EQ_Q, fsD)
                }
            }
        }

        private fun addHighPass(fc: Double, fs: Double) {
            if (sectionCount >= MAX_SECTIONS) return
            val f0 = fc.coerceIn(10.0, 0.45 * fs)
            val w0 = 2.0 * PI * f0 / fs
            val c = cos(w0)
            val s = sin(w0)
            val alpha = s / (2.0 * BUTTERWORTH_Q)

            val rawB0 = (1.0 + c) * 0.5
            val rawB1 = -(1.0 + c)
            val rawB2 = (1.0 + c) * 0.5
            val a0 = 1.0 + alpha
            val rawA1 = -2.0 * c
            val rawA2 = 1.0 - alpha

            val idx = sectionCount++
            b0[idx] = rawB0 / a0
            b1[idx] = rawB1 / a0
            b2[idx] = rawB2 / a0
            a1[idx] = rawA1 / a0
            a2[idx] = rawA2 / a0
        }

        private fun addLowPass(fc: Double, fs: Double) {
            if (sectionCount >= MAX_SECTIONS) return
            val f0 = fc.coerceIn(10.0, 0.45 * fs)
            val w0 = 2.0 * PI * f0 / fs
            val c = cos(w0)
            val s = sin(w0)
            val alpha = s / (2.0 * BUTTERWORTH_Q)

            val rawB0 = (1.0 - c) * 0.5
            val rawB1 = 1.0 - c
            val rawB2 = (1.0 - c) * 0.5
            val a0 = 1.0 + alpha
            val rawA1 = -2.0 * c
            val rawA2 = 1.0 - alpha

            val idx = sectionCount++
            b0[idx] = rawB0 / a0
            b1[idx] = rawB1 / a0
            b2[idx] = rawB2 / a0
            a1[idx] = rawA1 / a0
            a2[idx] = rawA2 / a0
        }

        private fun addPeaking(fc: Double, gainDb: Double, q: Double, fs: Double) {
            if (sectionCount >= MAX_SECTIONS) return
            val f0 = fc.coerceIn(10.0, 0.45 * fs)
            val w0 = 2.0 * PI * f0 / fs
            val c = cos(w0)
            val s = sin(w0)
            val aAmp = 10.0.pow(gainDb / 40.0)
            val alpha = s / (2.0 * q)

            val rawB0 = 1.0 + alpha * aAmp
            val rawB1 = -2.0 * c
            val rawB2 = 1.0 - alpha * aAmp
            val a0 = 1.0 + alpha / aAmp
            val rawA1 = -2.0 * c
            val rawA2 = 1.0 - alpha / aAmp

            val idx = sectionCount++
            b0[idx] = rawB0 / a0
            b1[idx] = rawB1 / a0
            b2[idx] = rawB2 / a0
            a1[idx] = rawA1 / a0
            a2[idx] = rawA2 / a0
        }

        fun process(
            srcL: FloatArray,
            srcR: FloatArray,
            dstL: FloatArray,
            dstR: FloatArray,
            n: Int
        ) {
            val mode = config.channelMode
            val halfWidth = 0.5f * config.stereoWidth
            val invert = config.invertPhase

            // Stage 1: Channel Routing & Spatial Width + Stage 2: Phase Alignment
            when (mode) {
                ChannelMode.STEREO -> {
                    for (i in 0 until n) {
                        var l = srcL[i]
                        var r = srcR[i]
                        if (invert) {
                            l = -l
                            r = -r
                        }
                        dstL[i] = l
                        dstR[i] = r
                    }
                }
                ChannelMode.LEFT_ONLY -> {
                    for (i in 0 until n) {
                        var l = srcL[i]
                        if (invert) l = -l
                        dstL[i] = l
                        dstR[i] = l
                    }
                }
                ChannelMode.RIGHT_ONLY -> {
                    for (i in 0 until n) {
                        var r = srcR[i]
                        if (invert) r = -r
                        dstL[i] = r
                        dstR[i] = r
                    }
                }
                ChannelMode.MONO_SUM -> {
                    for (i in 0 until n) {
                        var m = 0.5f * (srcL[i] + srcR[i])
                        if (invert) m = -m
                        dstL[i] = m
                        dstR[i] = m
                    }
                }
                ChannelMode.WIDE_360 -> {
                    for (i in 0 until n) {
                        val lIn = srcL[i]
                        val rIn = srcR[i]
                        val mid = 0.5f * (lIn + rIn)
                        val side = halfWidth * (lIn - rIn)
                        var l = mid + side
                        var r = mid - side
                        if (invert) {
                            l = -l
                            r = -r
                        }
                        dstL[i] = l
                        dstR[i] = r
                    }
                }
            }

            // Stage 3: Cascaded Direct Form II Transposed Biquads
            val sections = sectionCount
            for (s in 0 until sections) {
                val sb0 = b0[s]
                val sb1 = b1[s]
                val sb2 = b2[s]
                val sa1 = a1[s]
                val sa2 = a2[s]
                var sz1L = z1L[s]
                var sz2L = z2L[s]
                var sz1R = z1R[s]
                var sz2R = z2R[s]

                for (i in 0 until n) {
                    val xL = dstL[i].toDouble()
                    val yL = sb0 * xL + sz1L
                    sz1L = sb1 * xL - sa1 * yL + sz2L
                    sz2L = sb2 * xL - sa2 * yL
                    dstL[i] = yL.toFloat()

                    val xR = dstR[i].toDouble()
                    val yR = sb0 * xR + sz1R
                    sz1R = sb1 * xR - sa1 * yR + sz2R
                    sz2R = sb2 * xR - sa2 * yR
                    dstR[i] = yR.toFloat()
                }

                // Flush subnormal values to avoid CPU denormal stalls during silence
                z1L[s] = if (abs(sz1L) < DENORMAL_EPS) 0.0 else sz1L
                z2L[s] = if (abs(sz2L) < DENORMAL_EPS) 0.0 else sz2L
                z1R[s] = if (abs(sz1R) < DENORMAL_EPS) 0.0 else sz1R
                z2R[s] = if (abs(sz2R) < DENORMAL_EPS) 0.0 else sz2R
            }
        }
    }

    private val bankA = FilterBank()
    private val bankB = FilterBank()
    private var activeIsA = true

    private val pendingConfig = AtomicReference<DspConfig?>(null)
    private val resetRequested = AtomicBoolean(false)

    @Volatile
    private var publishedConfig: DspConfig = initialConfig.normalized()

    @Volatile
    private var targetVolume: Float = initialVolume.coerceIn(0f, 1f)
    private var currentVolume: Float = targetVolume

    @Volatile
    var lastRmsL: Float = 0f
        private set

    @Volatile
    var lastRmsR: Float = 0f
        private set

    // Pre-allocated scratch buffers (zero allocations during processPcm16)
    private val inL = FloatArray(FRAME_SAMPLES)
    private val inR = FloatArray(FRAME_SAMPLES)
    private val oldL = FloatArray(FRAME_SAMPLES)
    private val oldR = FloatArray(FRAME_SAMPLES)
    private val newL = FloatArray(FRAME_SAMPLES)
    private val newR = FloatArray(FRAME_SAMPLES)

    private val fadeIn = FloatArray(FRAME_SAMPLES) { i ->
        (0.5 * (1.0 - cos(PI * i.toDouble() / (FRAME_SAMPLES - 1).toDouble()))).toFloat()
    }
    private val linearRamp = FloatArray(FRAME_SAMPLES) { i ->
        i.toFloat() / (FRAME_SAMPLES - 1).toFloat()
    }
    private val fadeIn240 = FloatArray(TX_FRAME_SAMPLES) { i ->
        (0.5 * (1.0 - cos(PI * i.toDouble() / (TX_FRAME_SAMPLES - 1).toDouble()))).toFloat()
    }
    private val linearRamp240 = FloatArray(TX_FRAME_SAMPLES) { i ->
        i.toFloat() / (TX_FRAME_SAMPLES - 1).toFloat()
    }

    init {
        bankA.configure(publishedConfig, sampleRate)
    }

    fun getConfig(): DspConfig = publishedConfig

    fun getVolume(): Float = targetVolume

    fun setDsp(config: DspConfig) {
        val norm = config.normalized()
        if (norm != publishedConfig) {
            publishedConfig = norm
            pendingConfig.set(norm)
        }
    }

    fun setVolume(volume: Float) {
        targetVolume = if (volume.isFinite()) volume.coerceIn(0f, 1f) else 1.0f
    }

    fun requestReset() {
        resetRequested.set(true)
        lastRmsL = 0f
        lastRmsR = 0f
    }

    /**
     * Zero-allocation stereo Float32 frame processing (up to [FRAME_SAMPLES] samples).
     */
    fun processFloat32(
        srcL: FloatArray,
        srcR: FloatArray,
        dstL: FloatArray,
        dstR: FloatArray,
        frameSamples: Int = FRAME_SAMPLES
    ) {
        val n = frameSamples.coerceIn(1, FRAME_SAMPLES)
        if (resetRequested.getAndSet(false)) {
            if (activeIsA) bankA.resetStates() else bankB.resetStates()
        }

        val active = if (activeIsA) bankA else bankB
        val standby = if (activeIsA) bankB else bankA
        val nextCfg = pendingConfig.getAndSet(null)

        val workL: FloatArray
        val workR: FloatArray
        val limiterEnabled: Boolean

        if (nextCfg != null) {
            standby.configure(nextCfg, sampleRate)
            active.process(srcL, srcR, oldL, oldR, n)
            standby.process(srcL, srcR, newL, newR, n)

            if (n == FRAME_SAMPLES) {
                for (i in 0 until n) {
                    val fIn = fadeIn[i]
                    val fOut = 1f - fIn
                    newL[i] = oldL[i] * fOut + newL[i] * fIn
                    newR[i] = oldR[i] * fOut + newR[i] * fIn
                }
            } else if (n == TX_FRAME_SAMPLES) {
                for (i in 0 until n) {
                    val fIn = fadeIn240[i]
                    val fOut = 1f - fIn
                    newL[i] = oldL[i] * fOut + newL[i] * fIn
                    newR[i] = oldR[i] * fOut + newR[i] * fIn
                }
            } else {
                val denom = (n - 1).coerceAtLeast(1).toDouble()
                for (i in 0 until n) {
                    val fIn = (0.5 * (1.0 - cos(PI * i.toDouble() / denom))).toFloat()
                    val fOut = 1f - fIn
                    newL[i] = oldL[i] * fOut + newL[i] * fIn
                    newR[i] = oldR[i] * fOut + newR[i] * fIn
                }
            }

            activeIsA = !activeIsA
            workL = newL
            workR = newR
            limiterEnabled = standby.config.limiter
        } else {
            active.process(srcL, srcR, oldL, oldR, n)
            workL = oldL
            workR = oldR
            limiterEnabled = active.config.limiter
        }

        // Stage 4: Smooth volume ramp + Stage 5: Soft-clip limiter + RMS meter
        val tgtVol = targetVolume
        val prevVol = currentVolume
        val ramping = abs(tgtVol - prevVol) > 1e-5f
        val volDelta = tgtVol - prevVol

        var sumSqL = 0.0
        var sumSqR = 0.0

        for (i in 0 until n) {
            val gain = if (ramping) {
                val t = when (n) {
                    FRAME_SAMPLES -> linearRamp[i]
                    TX_FRAME_SAMPLES -> linearRamp240[i]
                    else -> if (n > 1) i.toFloat() / (n - 1).toFloat() else 1f
                }
                prevVol + volDelta * t
            } else {
                tgtVol
            }

            val yL = applyLimiter(workL[i] * gain, limiterEnabled)
            val yR = applyLimiter(workR[i] * gain, limiterEnabled)
            dstL[i] = yL
            dstR[i] = yR
            sumSqL += (yL * yL).toDouble()
            sumSqR += (yR * yR).toDouble()
        }

        currentVolume = tgtVol
        lastRmsL = sqrt(sumSqL / n.toDouble()).toFloat()
        lastRmsR = sqrt(sumSqR / n.toDouble()).toFloat()
    }

    /**
     * Zero-allocation little-endian PCM16 stereo frame processor.
     * Reads [frameSamples] stereo pairs from [pcmBytes] and writes processed PCM16 into [outBytes].
     */
    fun processPcm16(
        pcmBytes: ByteArray,
        outBytes: ByteArray,
        frameSamples: Int = FRAME_SAMPLES
    ) {
        val n = frameSamples.coerceIn(1, FRAME_SAMPLES)
        var inIdx = 0
        for (i in 0 until n) {
            val loL = pcmBytes[inIdx].toInt() and 0xFF
            val hiL = pcmBytes[inIdx + 1].toInt()
            val sL = (hiL shl 8) or loL

            val loR = pcmBytes[inIdx + 2].toInt() and 0xFF
            val hiR = pcmBytes[inIdx + 3].toInt()
            val sR = (hiR shl 8) or loR

            inL[i] = sL * INV_32768
            inR[i] = sR * INV_32768
            inIdx += 4
        }

        // Reuse inL/inR as dstL/dstR because FilterBank reads srcL/srcR into oldL/oldR/newL/newR first
        processFloat32(inL, inR, inL, inR, n)

        var outIdx = 0
        for (i in 0 until n) {
            val iL = (inL[i].coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767)
            val iR = (inR[i].coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767)

            outBytes[outIdx] = (iL and 0xFF).toByte()
            outBytes[outIdx + 1] = ((iL shr 8) and 0xFF).toByte()
            outBytes[outIdx + 2] = (iR and 0xFF).toByte()
            outBytes[outIdx + 3] = ((iR shr 8) and 0xFF).toByte()
            outIdx += 4
        }
    }

    companion object {
        private const val MAX_SECTIONS = 12 // 1 HPF + 1 LPF + 10 EQ bands
        private val BUTTERWORTH_Q = 1.0 / sqrt(2.0)
        private const val LIMITER_THRESHOLD = 0.8f
        private const val LIMITER_HEADROOM = 0.2f
        private const val INV_32768 = 1.0f / 32768.0f
        private const val DENORMAL_EPS = 1e-30

        internal fun applyLimiter(x: Float, enabled: Boolean): Float {
            if (!enabled) return x.coerceIn(-1f, 1f)
            val ax = abs(x)
            if (ax <= LIMITER_THRESHOLD) return x
            val excess = ((ax - LIMITER_THRESHOLD) / LIMITER_HEADROOM).toDouble()
            val compressed = (LIMITER_THRESHOLD + LIMITER_HEADROOM * tanh(excess)).toFloat()
            return if (x >= 0f) compressed else -compressed
        }
    }
}

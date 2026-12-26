package com.syncmesh.app.network

import com.syncmesh.app.protocol.nowMs
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * NTP-style 4-timestamp monotonic clock synchronizer (SM01 Section 3.2).
 *
 * Maintains a sliding window of the last [windowSize] valid PING/PONG exchanges and selects
 * the minimum-RTT estimate to reject Wi-Fi queuing spikes while holding sub-5 ms lock.
 *
 *   rtt = (t4 - t1) - (t3 - t2)
 *   clockOffset = ((t1 - t2) + (t4 - t3)) / 2.0   (Follower minus Leader)
 *   playAtLocalMs = playAtLeaderMs + round(clockOffset) + delayMs
 */
class ClockSync(private val windowSize: Int = 10) {

    data class Sample(
        val rttMs: Long,
        val offsetMs: Double,
        val recordedAtMs: Long
    )

    private val lock = Any()
    private val samples = ArrayDeque<Sample>(windowSize)
    private var totalAcceptedSamples: Int = 0
    private var consecutiveRejectedSpikes: Int = 0

    @Volatile
    var isSynced: Boolean = false
        private set

    @Volatile
    var offsetMs: Double = 0.0
        private set

    @Volatile
    var bestRttMs: Float = 0f
        private set

    @Volatile
    var lastRttMs: Float = 0f
        private set

    val offsetMsLong: Long
        get() = offsetMs.roundToLong()

    /**
     * Record a completed PING/PONG round trip.
     *
     * During the initial 5-sample burst, immediately locks to the minimum-RTT estimate.
     * Once synced (sampleCount >= 5), rejects transient Wi-Fi RTT spikes (> bestRtt + 25 ms)
     * and smoothly slews [offsetMs] with alpha = 0.10 (clamped to ±1.5 ms per update) to prevent
     * clock jitter jumps from causing audible audio glitches. Large drifts (> 200 ms) re-anchor immediately.
     */
    fun recordPong(t1: Long, t2: Long, t3: Long, t4: Long): Boolean {
        val rtt = (t4 - t1) - (t3 - t2)
        if (rtt < 0L || rtt > MAX_VALID_RTT_MS) {
            return false
        }
        val offset = ((t1 - t2).toDouble() + (t4 - t3).toDouble()) * 0.5
        val sample = Sample(rttMs = rtt, offsetMs = offset, recordedAtMs = nowMs())

        synchronized(lock) {
            lastRttMs = rtt.toFloat()

            // Initial fast-lock burst (first 5 samples): select minimum-RTT directly
            if (totalAcceptedSamples < INITIAL_BURST_SAMPLES) {
                if (samples.size >= windowSize) {
                    samples.removeFirst()
                }
                samples.addLast(sample)
                totalAcceptedSamples++

                var best = samples.first()
                for (s in samples) {
                    if (s.rttMs <= best.rttMs) {
                        best = s
                    }
                }
                offsetMs = best.offsetMs
                bestRttMs = best.rttMs.toFloat()
                isSynced = true
                consecutiveRejectedSpikes = 0
                return true
            }

            // Steady-state mode: compute current window minimum RTT
            var windowBest = samples.first()
            for (s in samples) {
                if (s.rttMs <= windowBest.rttMs) {
                    windowBest = s
                }
            }

            // Reject transient Wi-Fi queuing spikes (> bestRtt + 25 ms) unless sustained
            if (rtt > windowBest.rttMs + SPIKE_REJECT_DELTA_MS &&
                consecutiveRejectedSpikes < MAX_CONSECUTIVE_SPIKES
            ) {
                consecutiveRejectedSpikes++
                return false
            }
            consecutiveRejectedSpikes = 0

            // Large offset jump (> 200 ms): re-anchor immediately
            if (abs(offset - offsetMs) > REANCHOR_DRIFT_MS) {
                samples.clear()
                samples.addLast(sample)
                offsetMs = offset
                bestRttMs = rtt.toFloat()
                isSynced = true
                return true
            }

            if (samples.size >= windowSize) {
                samples.removeFirst()
            }
            samples.addLast(sample)
            totalAcceptedSamples++

            var best = samples.first()
            for (s in samples) {
                if (s.rttMs <= best.rttMs) {
                    best = s
                }
            }
            bestRttMs = best.rttMs.toFloat()

            // Smoothly slew offset toward clean target, clamping single-update step to ±1.5 ms
            val targetOffset = if (rtt <= best.rttMs + CLEAN_SAMPLE_SLACK_MS) offset else best.offsetMs
            val step = ((targetOffset - offsetMs) * SLEW_ALPHA).coerceIn(-MAX_SLEW_STEP_MS, MAX_SLEW_STEP_MS)
            offsetMs += step
            isSynced = true
        }
        return true
    }

    fun leaderToLocalMs(playAtLeaderMs: Long, delayMs: Int = 0): Long {
        return playAtLeaderMs + offsetMs.roundToLong() + delayMs.toLong()
    }

    fun reset() {
        synchronized(lock) {
            samples.clear()
            totalAcceptedSamples = 0
            consecutiveRejectedSpikes = 0
            isSynced = false
            offsetMs = 0.0
            bestRttMs = 0f
            lastRttMs = 0f
        }
    }

    companion object {
        private const val MAX_VALID_RTT_MS = 5000L
        private const val INITIAL_BURST_SAMPLES = 5
        private const val SPIKE_REJECT_DELTA_MS = 25L
        private const val CLEAN_SAMPLE_SLACK_MS = 8L
        private const val MAX_CONSECUTIVE_SPIKES = 6
        private const val SLEW_ALPHA = 0.10
        private const val MAX_SLEW_STEP_MS = 1.5
        private const val REANCHOR_DRIFT_MS = 200.0
    }
}

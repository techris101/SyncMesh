package com.syncmesh.app.network

import com.syncmesh.app.protocol.nowMs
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
     * Returns true if the sample was accepted into the sliding window.
     */
    fun recordPong(t1: Long, t2: Long, t3: Long, t4: Long): Boolean {
        val rtt = (t4 - t1) - (t3 - t2)
        if (rtt < 0L || rtt > MAX_VALID_RTT_MS) {
            return false
        }
        val offset = ((t1 - t2).toDouble() + (t4 - t3).toDouble()) * 0.5
        val sample = Sample(rttMs = rtt, offsetMs = offset, recordedAtMs = nowMs())

        synchronized(lock) {
            if (samples.size >= windowSize) {
                samples.removeFirst()
            }
            samples.addLast(sample)

            var best = samples.first()
            for (s in samples) {
                if (s.rttMs <= best.rttMs) {
                    best = s
                }
            }
            offsetMs = best.offsetMs
            bestRttMs = best.rttMs.toFloat()
            lastRttMs = rtt.toFloat()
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
            isSynced = false
            offsetMs = 0.0
            bestRttMs = 0f
            lastRttMs = 0f
        }
    }

    companion object {
        private const val MAX_VALID_RTT_MS = 5000L
    }
}

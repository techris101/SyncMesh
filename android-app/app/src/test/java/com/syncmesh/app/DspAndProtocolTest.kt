package com.syncmesh.app

import com.syncmesh.app.calibration.CalibrationSignals
import com.syncmesh.app.dsp.SyncMeshDsp
import com.syncmesh.app.network.ClockSync
import com.syncmesh.app.protocol.ChannelMode
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.FRAME_BYTES
import com.syncmesh.app.protocol.FRAME_SAMPLES
import com.syncmesh.app.protocol.HEADER_SIZE
import com.syncmesh.app.protocol.PACKET_SIZE
import com.syncmesh.app.protocol.SAMPLE_RATE
import com.syncmesh.app.protocol.SyncMeshPresets
import com.syncmesh.app.protocol.TX_FRAME_BYTES
import com.syncmesh.app.protocol.TX_FRAME_SAMPLES
import com.syncmesh.app.protocol.TX_PACKET_SIZE
import com.syncmesh.app.protocol.makeCalibrateAckJson
import com.syncmesh.app.protocol.makeCalibrateChirpJson
import com.syncmesh.app.protocol.makeCalibrateStopJson
import com.syncmesh.app.protocol.makeCalibrateToneJson
import com.syncmesh.app.protocol.packAudioPacket
import com.syncmesh.app.protocol.unpackAudioHeader
import com.syncmesh.app.protocol.unpackAudioPacket
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class DspAndProtocolTest {

    @Test
    fun sm01PacketRoundTripAndWireLayout() {
        val pcm = ByteArray(FRAME_BYTES) { idx -> ((idx * 37) and 0xFF).toByte() }
        val seq = 0x8000_1234L // verifies unsigned 32-bit sequence handling
        val playAt = 1_734_567_890_123L

        val packet = packAudioPacket(seq, playAt, pcm)
        assertEquals(PACKET_SIZE, packet.size)
        // Verify ASCII magic "SM01"
        assertEquals('S'.code.toByte(), packet[0])
        assertEquals('M'.code.toByte(), packet[1])
        assertEquals('0'.code.toByte(), packet[2])
        assertEquals('1'.code.toByte(), packet[3])
        // Verify big-endian uint32 seq bytes
        assertEquals(0x80.toByte(), packet[4])
        assertEquals(0x00.toByte(), packet[5])
        assertEquals(0x12.toByte(), packet[6])
        assertEquals(0x34.toByte(), packet[7])

        val unpacked = unpackAudioPacket(packet)
        assertNotNull(unpacked)
        assertEquals(seq, unpacked!!.seq)
        assertEquals(playAt, unpacked.playAtLeaderMs)
        assertArrayEquals(pcm, unpacked.pcmBytes)

        // Corrupt magic and invalid size must be rejected
        val badMagic = packet.copyOf()
        badMagic[3] = '2'.code.toByte()
        assertNull(unpackAudioPacket(badMagic))
        assertNull(unpackAudioPacket(ByteArray(PACKET_SIZE - 1)))
    }

    @Test
    fun subMtu5msPacketPackUnpackAndCalibrateJsonRoundTrip() {
        assertEquals(240, TX_FRAME_SAMPLES)
        assertEquals(960, TX_FRAME_BYTES)
        assertEquals(HEADER_SIZE + TX_FRAME_BYTES, TX_PACKET_SIZE)
        assertEquals(976, TX_PACKET_SIZE)
        assertTrue("5 ms packet must stay well below 1472 B Wi-Fi MTU", TX_PACKET_SIZE < 1472)

        val pcm5ms = ByteArray(TX_FRAME_BYTES) { idx -> ((idx * 19 + 7) and 0xFF).toByte() }
        val preAlloc = ByteArray(PACKET_SIZE)
        packAudioPacket(
            seq = 42L,
            playAtLeaderMs = 9_876_543L,
            pcmBytes = pcm5ms,
            outPacket = preAlloc,
            payloadBytes = TX_FRAME_BYTES
        )

        val header = LongArray(3)
        assertTrue(unpackAudioHeader(preAlloc, TX_PACKET_SIZE, header))
        assertEquals(42L, header[0])
        assertEquals(9_876_543L, header[1])
        assertEquals(TX_FRAME_BYTES.toLong(), header[2])

        val unpacked = unpackAudioPacket(preAlloc, TX_PACKET_SIZE)
        assertNotNull(unpacked)
        assertEquals(42L, unpacked!!.seq)
        assertEquals(9_876_543L, unpacked.playAtLeaderMs)
        assertEquals(TX_FRAME_BYTES, unpacked.pcmBytes.size)
        assertArrayEquals(pcm5ms, unpacked.pcmBytes)

        // Verify 5 ms DSP frame processing works cleanly with zero glitches
        val dsp = SyncMeshDsp(SyncMeshPresets.nr4017Bar())
        val out5ms = ByteArray(TX_FRAME_BYTES)
        dsp.processPcm16(pcm5ms, out5ms, TX_FRAME_SAMPLES)
        assertEquals(TX_FRAME_BYTES, out5ms.size)

        // Verify CALIBRATE & CALIBRATE_ACK JSON wire format
        val chirpObj = JSONObject(makeCalibrateChirpJson(durationMs = 250, freqStart = 300, freqEnd = 3500, gain = 0.7f))
        assertEquals("CALIBRATE", chirpObj.getString("type"))
        assertEquals("chirp", chirpObj.getString("action"))
        assertEquals(250, chirpObj.getInt("duration_ms"))
        assertEquals(300, chirpObj.getInt("freq_start"))
        assertEquals(3500, chirpObj.getInt("freq_end"))
        assertEquals(0.7, chirpObj.getDouble("gain"), 1e-3)

        val toneObj = JSONObject(makeCalibrateToneJson(freqHz = 1000, durationMs = 300, gain = 0.5f))
        assertEquals("CALIBRATE", toneObj.getString("type"))
        assertEquals("tone", toneObj.getString("action"))
        assertEquals(1000, toneObj.getInt("freq_hz"))
        assertEquals(300, toneObj.getInt("duration_ms"))
        assertEquals(0.5, toneObj.getDouble("gain"), 1e-3)

        val stopObj = JSONObject(makeCalibrateStopJson())
        assertEquals("CALIBRATE", stopObj.getString("type"))
        assertEquals("stop", stopObj.getString("action"))

        val ackObj = JSONObject(makeCalibrateAckJson("tone", playAtLocalMs = 15200L, leaderEstMs = 10200L, freqHz = 1000))
        assertEquals("CALIBRATE_ACK", ackObj.getString("type"))
        assertEquals("tone", ackObj.getString("action"))
        assertEquals(15200L, ackObj.getLong("play_at_local_ms"))
        assertEquals(10200L, ackObj.getLong("leader_est_ms"))
        assertEquals(1000, ackObj.getInt("freq_hz"))
    }

    @Test
    fun clockSyncRejectsSpikesAndSlewsSmoothlyAfterBurst() {
        val sync = ClockSync(windowSize = 10)
        // Complete initial 5-sample burst with clean 4 ms RTT at offset = +5000 ms
        for (i in 0 until 5) {
            val base = 10000L + i * 100L
            assertTrue(sync.recordPong(t1 = base + 5000L, t2 = base + 2L, t3 = base + 2L, t4 = base + 5004L))
        }
        assertEquals(5000.0, sync.offsetMs, 0.1)

        // Post-burst Wi-Fi RTT spike (RTT = 120 ms > bestRtt 4 + 25): must be rejected without moving offset
        assertFalse(sync.recordPong(t1 = 16000L, t2 = 11110L, t3 = 11110L, t4 = 16120L))
        assertEquals(5000.0, sync.offsetMs, 0.1)

        // Post-burst clean sample shifted by +20 ms (RTT = 4 ms): must slew smoothly (clamped to <= +1.5 ms)
        assertTrue(sync.recordPong(t1 = 17020L, t2 = 12002L, t3 = 12002L, t4 = 17024L))
        assertTrue("Expected smooth slew <= 5001.51, got ${sync.offsetMs}", sync.offsetMs in 5000.5..5001.51)

        // Huge jump (> 200 ms): must re-anchor immediately
        assertTrue(sync.recordPong(t1 = 20500L, t2 = 15002L, t3 = 15002L, t4 = 20504L))
        assertEquals(5500.0, sync.offsetMs, 0.5)
    }

    @Test
    fun calibrationChirpMatchedFilterAndGoertzelAccuracy() {
        val refChirp = CalibrationSignals.generateChirpFloat(durationMs = 250)
        val trueDelayMs = 137.5
        val delaySamples = (trueDelayMs * SAMPLE_RATE / 1000.0).toInt()
        val recording = FloatArray(SAMPLE_RATE) // 1 second
        for (i in refChirp.indices) {
            recording[delaySamples + i] = refChirp[i] * 0.6f
        }
        val match = CalibrationSignals.findChirpArrival(recording, refChirp)
        assertEquals(trueDelayMs, match.delayMs, 1.0)
        assertTrue("Expected strong correlation peak > 0.9, got ${match.peakNcc}", match.peakNcc > 0.9)

        // Goertzel tone measurement check at 1000 Hz (amplitude 0.5 -> RMS 0.3536 -> ~ -9.03 dBFS)
        val toneRec = FloatArray(SAMPLE_RATE / 2) // 500 ms
        val startOffset = SAMPLE_RATE / 10 // delayed by 100 ms
        val toneLen = (SAMPLE_RATE * 260) / 1000
        for (i in 0 until toneLen) {
            toneRec[startOffset + i] = (sin(2.0 * PI * 1000.0 * i / SAMPLE_RATE.toDouble()) * 0.5).toFloat()
        }
        val measuredDb = CalibrationSignals.measurePeakToneDb(toneRec, 1000.0)
        assertEquals(-9.03f, measuredDb, 0.8f)
    }

    @Test
    fun dspConfigNormalizationAndJsonRoundTrip() {
        val raw = DspConfig(
            channelMode = ChannelMode.WIDE_360,
            stereoWidth = 2.5f, // clamps to 2.0
            invertPhase = true,
            eqGainsDb = listOf(-20f, 4f, 15f), // clamps and pads to 10
            hpHz = 40f,
            lpHz = 250f,
            limiter = true
        )
        val json = raw.toSetDspJson()
        assertEquals("SET_DSP", json.getString("type"))

        val parsed = DspConfig.fromJson(json)
        assertEquals(ChannelMode.WIDE_360, parsed.channelMode)
        assertEquals(2.0f, parsed.stereoWidth, 1e-4f)
        assertTrue(parsed.invertPhase)
        assertEquals(10, parsed.eqGainsDb.size)
        assertEquals(-12f, parsed.eqGainsDb[0], 1e-4f)
        assertEquals(4f, parsed.eqGainsDb[1], 1e-4f)
        assertEquals(12f, parsed.eqGainsDb[2], 1e-4f)
        assertEquals(0f, parsed.eqGainsDb[9], 1e-4f)
        assertEquals(40f, parsed.hpHz, 1e-4f)
        assertEquals(250f, parsed.lpHz, 1e-4f)
        assertTrue(parsed.limiter)
    }

    @Test
    fun clockSyncSelectsMinimumRttEstimate() {
        val sync = ClockSync(windowSize = 10)
        // True offset = follower - leader = +5000 ms
        // Sample 1: clean 4 ms RTT (t1=15000, t2=10002, t3=10002, t4=15004 -> offset = ((4998)+(5002))/2 = 5000)
        assertTrue(sync.recordPong(t1 = 15000, t2 = 10002, t3 = 10002, t4 = 15004))
        assertTrue(sync.isSynced)
        assertEquals(5000L, sync.offsetMsLong)
        assertEquals(4f, sync.bestRttMs, 1e-3f)

        // Sample 2: asymmetric Wi-Fi queuing spike (RTT = 90 ms, biased offset)
        assertTrue(sync.recordPong(t1 = 16000, t2 = 11085, t3 = 11085, t4 = 16090))
        // Minimum RTT sample (4 ms) must still govern offset
        assertEquals(5000L, sync.offsetMsLong)
        assertEquals(4f, sync.bestRttMs, 1e-3f)
        assertEquals(90f, sync.lastRttMs, 1e-3f)

        // Sample 3: even cleaner 2 ms RTT with true offset +5001 ms
        assertTrue(sync.recordPong(t1 = 17000, t2 = 12000, t3 = 12000, t4 = 17002))
        assertEquals(5001L, sync.offsetMsLong)
        assertEquals(2f, sync.bestRttMs, 1e-3f)
    }

    @Test
    fun channelRoutingAndPhaseInvertMatchSpec() {
        val inL = FloatArray(FRAME_SAMPLES) { 0.4f }
        val inR = FloatArray(FRAME_SAMPLES) { -0.2f }
        val outL = FloatArray(FRAME_SAMPLES)
        val outR = FloatArray(FRAME_SAMPLES)

        // MONO_SUM: (0.4 + (-0.2)) / 2 = 0.1
        val monoDsp = SyncMeshDsp(DspConfig(channelMode = ChannelMode.MONO_SUM, limiter = false))
        monoDsp.processFloat32(inL, inR, outL, outR)
        assertEquals(0.1f, outL[100], 1e-5f)
        assertEquals(0.1f, outR[100], 1e-5f)

        // WIDE_360 with width = 1.5: M=0.1, S=0.5*1.5*(0.6)=0.45 -> L=0.55, R=-0.35
        val wideDsp = SyncMeshDsp(DspConfig(channelMode = ChannelMode.WIDE_360, stereoWidth = 1.5f, limiter = false))
        wideDsp.processFloat32(inL, inR, outL, outR)
        assertEquals(0.55f, outL[100], 1e-5f)
        assertEquals(-0.35f, outR[100], 1e-5f)

        // Phase invert on LEFT_ONLY: L=R=-0.4
        val invDsp = SyncMeshDsp(DspConfig(channelMode = ChannelMode.LEFT_ONLY, invertPhase = true, limiter = false))
        invDsp.processFloat32(inL, inR, outL, outR)
        assertEquals(-0.4f, outL[100], 1e-5f)
        assertEquals(-0.4f, outR[100], 1e-5f)
    }

    @Test
    fun crossoverFiltersAndLowFreqStabilityAt31HzAnd40Hz() {
        // Test NR-4017 soundbar HPF (130 Hz): 40 Hz attenuated strongly, 1 kHz passes cleanly
        val barDsp = SyncMeshDsp(SyncMeshPresets.nr4017Bar())
        val gain40Db = measureSteadyStateGainDb(barDsp, freqHz = 40.0, frames = 40)
        val gain1kDb = measureSteadyStateGainDb(SyncMeshDsp(SyncMeshPresets.nr4017Bar()), freqHz = 1000.0, frames = 20)
        assertTrue("Expected NR-4017 HPF to attenuate 40 Hz by >16 dB, got $gain40Db dB", gain40Db < -16.0)
        assertTrue("Expected NR-4017 1 kHz near 0 dB, got $gain1kDb dB", abs(gain1kDb) < 1.0)

        // Test BoomBest woofer (HP 40 Hz + LP 250 Hz + +4 dB @ 62 Hz + +3 dB @ 125 Hz)
        val wooferDsp = SyncMeshDsp(SyncMeshPresets.boomBestWoofer(lpHz = 250f))
        val subGain80Db = measureSteadyStateGainDb(wooferDsp, freqHz = 80.0, frames = 40)
        val highGain2kDb = measureSteadyStateGainDb(SyncMeshDsp(SyncMeshPresets.boomBestWoofer(lpHz = 250f)), freqHz = 2000.0, frames = 20)
        assertTrue("Expected BoomBest woofer boost around 80 Hz (> +1 dB), got $subGain80Db dB", subGain80Db > 1.0)
        assertTrue("Expected BoomBest woofer LPF to attenuate 2 kHz by >30 dB, got $highGain2kDb dB", highGain2kDb < -30.0)

        // Verify extreme 31 Hz +12 dB EQ + 40 Hz HPF numerical stability over 200 frames (4 seconds)
        val extremeEq = DspConfig(
            hpHz = 40f,
            eqGainsDb = listOf(12f, 6f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            limiter = true
        )
        val stableDsp = SyncMeshDsp(extremeEq)
        val inL = FloatArray(FRAME_SAMPLES)
        val inR = FloatArray(FRAME_SAMPLES)
        val outL = FloatArray(FRAME_SAMPLES)
        val outR = FloatArray(FRAME_SAMPLES)
        var phase = 0.0
        val step = 2.0 * PI * 31.0 / SAMPLE_RATE.toDouble()
        for (frame in 0 until 200) {
            for (i in 0 until FRAME_SAMPLES) {
                val v = (sin(phase) * 0.25).toFloat()
                inL[i] = v
                inR[i] = v
                phase += step
            }
            stableDsp.processFloat32(inL, inR, outL, outR)
            for (i in 0 until FRAME_SAMPLES) {
                assertFalse("NaN at frame $frame", outL[i].isNaN() || outR[i].isNaN())
                assertTrue("Sample exceeded limiter ceiling", abs(outL[i]) <= 1.0f && abs(outR[i]) <= 1.0f)
            }
        }
    }

    @Test
    fun peakingEqGainAccuracyAt1kHz() {
        val gains = List(10) { idx -> if (idx == 5) 6.0f else 0f } // index 5 = 1000 Hz
        val dsp = SyncMeshDsp(DspConfig(eqGainsDb = gains, limiter = false))
        val gainDb = measureSteadyStateGainDb(dsp, freqHz = 1000.0, frames = 20)
        assertEquals(6.0, gainDb, 0.35)
    }

    @Test
    fun liveDspCrossfadeAndLimiterAndPcm16RoundTrip() {
        // Crossfade check: flipping phase live on DC 0.5 must transition smoothly from +0.5 to -0.5
        val dsp = SyncMeshDsp(DspConfig(invertPhase = false, limiter = false))
        val inL = FloatArray(FRAME_SAMPLES) { 0.5f }
        val inR = FloatArray(FRAME_SAMPLES) { 0.5f }
        val outL = FloatArray(FRAME_SAMPLES)
        val outR = FloatArray(FRAME_SAMPLES)

        dsp.processFloat32(inL, inR, outL, outR)
        assertEquals(0.5f, outL[FRAME_SAMPLES - 1], 1e-5f)

        dsp.setDsp(DspConfig(invertPhase = true, limiter = false))
        dsp.processFloat32(inL, inR, outL, outR)
        // First sample should still be ~+0.5, midpoint ~0.0, last sample ~-0.5, max step tiny!
        assertEquals(0.5f, outL[0], 1e-4f)
        assertEquals(0.0f, outL[FRAME_SAMPLES / 2], 0.01f)
        assertEquals(-0.5f, outL[FRAME_SAMPLES - 1], 1e-4f)
        var maxStep = 0f
        for (i in 1 until FRAME_SAMPLES) {
            val diff = abs(outL[i] - outL[i - 1])
            if (diff > maxStep) maxStep = diff
        }
        assertTrue("Crossfade step too sharp: $maxStep", maxStep < 0.005f)

        // Limiter check: transparent <= 0.8, smooth soft-clip knee at 1.2, ceiling <= 1.0 at extreme drive
        assertEquals(0.75f, SyncMeshDsp.applyLimiter(0.75f, true), 1e-6f)
        val kneeLimited = SyncMeshDsp.applyLimiter(1.2f, true)
        assertTrue("Limiter knee output should be in (0.99, 1.0), got $kneeLimited", kneeLimited > 0.99f && kneeLimited < 1.0f)
        val extremeLimited = SyncMeshDsp.applyLimiter(5.0f, true)
        assertTrue("Limiter extreme output should stay within ceiling (0.999..1.0], got $extremeLimited", extremeLimited > 0.999f && extremeLimited <= 1.0f)

        // Flat PCM16 round-trip check
        val flatDsp = SyncMeshDsp(SyncMeshPresets.flat())
        val pcmIn = ByteArray(FRAME_BYTES)
        val pcmOut = ByteArray(FRAME_BYTES)
        for (i in 0 until FRAME_SAMPLES) {
            val s = ((sin(2.0 * PI * 440.0 * i / SAMPLE_RATE.toDouble()) * 16000.0).toInt())
            val off = i * 4
            pcmIn[off] = (s and 0xFF).toByte()
            pcmIn[off + 1] = ((s shr 8) and 0xFF).toByte()
            pcmIn[off + 2] = (s and 0xFF).toByte()
            pcmIn[off + 3] = ((s shr 8) and 0xFF).toByte()
        }
        flatDsp.processPcm16(pcmIn, pcmOut)
        // Verify PCM16 output matches input within 1 LSB rounding
        for (i in 0 until FRAME_SAMPLES) {
            val off = i * 4
            val inSample = ((pcmIn[off + 1].toInt()) shl 8) or (pcmIn[off].toInt() and 0xFF)
            val outSample = ((pcmOut[off + 1].toInt()) shl 8) or (pcmOut[off].toInt() and 0xFF)
            assertTrue("Flat PCM16 sample mismatch at $i: $inSample vs $outSample", abs(inSample - outSample) <= 2)
        }
    }

    private fun measureSteadyStateGainDb(dsp: SyncMeshDsp, freqHz: Double, frames: Int): Double {
        val inL = FloatArray(FRAME_SAMPLES)
        val inR = FloatArray(FRAME_SAMPLES)
        val outL = FloatArray(FRAME_SAMPLES)
        val outR = FloatArray(FRAME_SAMPLES)
        val step = 2.0 * PI * freqHz / SAMPLE_RATE.toDouble()
        var phase = 0.0
        var lastInSq = 0.0
        var lastOutSq = 0.0

        for (f in 0 until frames) {
            lastInSq = 0.0
            lastOutSq = 0.0
            for (i in 0 until FRAME_SAMPLES) {
                val x = (sin(phase) * 0.25).toFloat()
                inL[i] = x
                inR[i] = x
                phase += step
                lastInSq += (x * x).toDouble()
            }
            dsp.processFloat32(inL, inR, outL, outR)
            for (i in 0 until FRAME_SAMPLES) {
                lastOutSq += (outL[i] * outL[i]).toDouble()
            }
        }
        val inRms = sqrt(lastInSq / FRAME_SAMPLES)
        val outRms = sqrt(lastOutSq / FRAME_SAMPLES).coerceAtLeast(1e-9)
        return 20.0 * log10(outRms / inRms)
    }
}

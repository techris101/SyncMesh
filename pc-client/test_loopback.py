"""SyncMesh automated end-to-end loopback, DSP accuracy, click-free & RAM test suite.

Run with:
    .venv\\Scripts\\python.exe test_loopback.py
"""
from __future__ import annotations

import ctypes
import math
import os
import subprocess
import sys
import tempfile
import threading
import time
import wave
from typing import List, Tuple

import numpy as np

_PC_CLIENT_DIR = os.path.dirname(os.path.abspath(__file__))
if _PC_CLIENT_DIR not in sys.path:
    sys.path.insert(0, _PC_CLIENT_DIR)

from app import AppController
from syncmesh.audio_io import AudioSourceReader, SyncAudioPlayer, list_output_devices
from syncmesh.dsp import SyncMeshDsp
from syncmesh.network import FollowerNode, LeaderNode
from syncmesh.protocol import (
    AUDIO_PORT,
    CONTROL_PORT,
    DISCOVERY_PORT,
    FRAME_SAMPLES,
    SAMPLE_RATE,
    DspConfig,
    preset_2_1_boombest_woofer,
    preset_2_1_nr4017_bar,
    preset_flat,
)


def _tone_magnitude_db(signal: np.ndarray, freq_hz: float, fs: float = SAMPLE_RATE) -> float:
    """Measure exact RMS magnitude (dBFS) of a single frequency via windowed DFT."""
    n = signal.shape[0]
    if n == 0:
        return -120.0
    win = np.hanning(n)
    t = np.arange(n, dtype=np.float64) / float(fs)
    phasor = np.exp(-2j * math.pi * freq_hz * t)
    # Coherent gain of Hann window is 0.5; multiply by 2/sum(win) for sine amplitude
    amp = 2.0 * abs(np.sum(signal.astype(np.float64) * win * phasor)) / np.sum(win)
    return 20.0 * math.log10(max(amp, 1e-12))


def _make_dual_tone_generator(f_low: float = 60.0, f_high: float = 3000.0, amp: float = 0.35):
    def _gen(sample_index: int) -> bytes:
        t = (sample_index + np.arange(FRAME_SAMPLES, dtype=np.float64)) / float(SAMPLE_RATE)
        s = amp * np.sin(2.0 * math.pi * f_low * t) + amp * np.sin(2.0 * math.pi * f_high * t)
        stereo = np.column_stack((s, s))
        return np.rint(np.clip(stereo, -1.0, 1.0) * 32767.0).astype("<i2").tobytes()

    return _gen


def _make_pure_sine_generator(freq_hz: float = 440.0, amp: float = 0.50):
    def _gen(sample_index: int) -> bytes:
        t = (sample_index + np.arange(FRAME_SAMPLES, dtype=np.float64)) / float(SAMPLE_RATE)
        s = amp * np.sin(2.0 * math.pi * freq_hz * t)
        stereo = np.column_stack((s, s))
        return np.rint(np.clip(stereo, -1.0, 1.0) * 32767.0).astype("<i2").tobytes()

    return _gen


def _analyze_boundary_continuity(frames_i16: List[np.ndarray]) -> Tuple[float, float, float, float]:
    """Compare max 1st & 2nd order sample jumps at 20ms frame boundaries vs frame interiors.

    Returns (boundary_max_d1, interior_max_d1, boundary_max_d2, interior_max_d2) in float32 [-1, 1].
    """
    full = np.vstack(frames_i16).astype(np.float64) / 32768.0
    d1 = np.abs(np.diff(full, axis=0))
    d2 = np.abs(np.diff(full, n=2, axis=0))

    n_frames = len(frames_i16)
    boundary_indices = [k * FRAME_SAMPLES - 1 for k in range(1, n_frames)]
    b_mask_d1 = np.zeros(d1.shape[0], dtype=bool)
    b_mask_d1[boundary_indices] = True

    b_mask_d2 = np.zeros(d2.shape[0], dtype=bool)
    for b in boundary_indices:
        if 0 <= b - 1 < d2.shape[0]:
            b_mask_d2[b - 1] = True
        if 0 <= b < d2.shape[0]:
            b_mask_d2[b] = True

    b_d1 = float(np.max(d1[b_mask_d1])) if np.any(b_mask_d1) else 0.0
    i_d1 = float(np.max(d1[~b_mask_d1])) if np.any(~b_mask_d1) else 0.0
    b_d2 = float(np.max(d2[b_mask_d2])) if np.any(b_mask_d2) else 0.0
    i_d2 = float(np.max(d2[~b_mask_d2])) if np.any(~b_mask_d2) else 0.0
    return b_d1, i_d1, b_d2, i_d2


def test_1_and_2_live_loopback_and_transitions() -> dict:
    """Real UDP 47470 discovery, TCP 47471 NTP clock sync + live SET_DSP, UDP 47472 SM01 stream."""
    print("\n=== [1/4] Real Lead -> Follow Loopback (UDP 47470 / TCP 47471 / UDP 47472) ===")

    leader_frames: List[bytes] = []
    follower_capture_lock = threading.Lock()
    follower_active_frames: List[Tuple[str, np.ndarray]] = []
    current_stage = ["init"]

    def leader_sink(pcm: bytes, ts_ms: int) -> None:
        leader_frames.append(pcm)

    def follower_sink(pcm: bytes, ts_ms: int) -> None:
        arr = np.frombuffer(pcm, dtype="<i2").reshape(-1, 2).copy()
        if np.any(arr != 0):
            with follower_capture_lock:
                follower_active_frames.append((current_stage[0], arr))

    leader_source = AudioSourceReader()
    leader_source.set_custom_generator(_make_dual_tone_generator(60.0, 3000.0, amp=0.35), label="dual-tone-60-3000")

    leader_player = SyncAudioPlayer(playing=False, virtual_sink=leader_sink)
    follower_player = SyncAudioPlayer(playing=True, virtual_sink=follower_sink)

    leader = LeaderNode(
        device_name="SyncMesh-Test-Leader",
        player=leader_player,
        source=leader_source,
        discovery_port=DISCOVERY_PORT,
        control_port=CONTROL_PORT,
        audio_port=AUDIO_PORT,
        beacon_loopback=True,
    )
    follower = FollowerNode(
        device_name="SyncMesh-Test-Follower",
        player=follower_player,
        discovery_port=DISCOVERY_PORT,
        udp_audio_port=AUDIO_PORT,
        platform="windows",
    )

    try:
        follower.start()
        leader.start()

        # 1. Verify UDP 47470 discovery beacon
        discovered = []
        deadline = time.monotonic() + 3.5
        while time.monotonic() < deadline:
            discovered = follower.get_discovered_leaders()
            if any(d["name"] == "SyncMesh-Test-Leader" for d in discovered):
                break
            time.sleep(0.05)

        assert any(d["name"] == "SyncMesh-Test-Leader" for d in discovered), (
            f"UDP 47470 discovery failed! Saw: {discovered}"
        )
        disc_entry = next(d for d in discovered if d["name"] == "SyncMesh-Test-Leader")
        assert disc_entry["tcp_port"] == CONTROL_PORT
        assert disc_entry["udp_port"] == AUDIO_PORT
        print(f"  [OK] UDP 47470 discovered Leader '{disc_entry['name']}' at {disc_entry['ip']}")

        # 2. Connect TCP 47471 and verify NTP 4-timestamp clock sync
        follower.connect("127.0.0.1", CONTROL_PORT)
        deadline = time.monotonic() + 4.0
        f_status = {}
        while time.monotonic() < deadline:
            f_status = follower.get_status()
            if f_status["connected"] and f_status["clock_samples"] >= 5:
                break
            time.sleep(0.05)

        assert f_status.get("connected"), f"TCP 47471 failed to connect: {f_status}"
        assert f_status.get("clock_samples", 0) >= 5, f"Clock sync incomplete: {f_status}"
        clock_offset_ms = float(f_status["clock_offset_ms"])
        rtt_ms = float(f_status["rtt_ms"])
        print(f"  [OK] TCP 47471 NTP Clock Sync: offset = {clock_offset_ms:+.2f} ms, min RTT = {rtt_ms:.2f} ms ({f_status['clock_samples']} samples)")
        assert abs(clock_offset_ms) < 5.0, f"Clock offset {clock_offset_ms} ms exceeds 5.0 ms limit!"
        assert rtt_ms < 10.0, f"RTT {rtt_ms} ms exceeds 10.0 ms limit!"

        # Identify follower node_id on Leader
        nodes = leader.get_nodes_list()
        follower_nodes = [n for n in nodes if not n["is_leader"]]
        assert len(follower_nodes) == 1, f"Expected 1 follower on Leader, got {nodes}"
        flw_id = follower_nodes[0]["id"]
        assert follower_nodes[0]["name"] == "SyncMesh-Test-Follower"
        print(f"  [OK] Leader registered Follower id={flw_id} ({follower_nodes[0]['name']})")

        # 3. Start UDP 47472 streaming & exercise live TCP SET_DSP transitions
        current_stage[0] = "flat"
        leader.set_playing(True)

        # Wait for initial 250ms lead buffer to drain into active playback
        deadline = time.monotonic() + 2.0
        while time.monotonic() < deadline:
            with follower_capture_lock:
                if len(follower_active_frames) >= 15:
                    break
            time.sleep(0.02)

        with follower_capture_lock:
            assert len(follower_active_frames) >= 15, f"Follower did not receive streamed audio: {follower.get_status()}"
            # Reset counters snapshot after lock-in so we verify zero drops/underruns during transitions
            pre_stats = follower.player.get_stats()

        # Live transition 1: Flat -> 2.1 Bar (HP 130 Hz + WIDE_360 + EQ)
        current_stage[0] = "bar_2_1"
        leader.apply_preset("2_1_woofer_bar", swap_2_1=True)
        time.sleep(0.42)

        # Live transition 2: 2.1 Bar -> 2.1 Woofer (LP 250 Hz + HP 40 Hz + MONO_SUM + Bass EQ)
        current_stage[0] = "woofer_2_1"
        leader.apply_preset("2_1_woofer_bar", swap_2_1=False, woofer_lp_hz=250.0)
        time.sleep(0.42)

        # Live transition 3: Phase Invert ON (keep woofer DSP)
        current_stage[0] = "phase_inv_on"
        inv_cfg = preset_2_1_boombest_woofer(250.0)
        inv_cfg.invert_phase = True
        leader.update_node_dsp(flw_id, inv_cfg)
        time.sleep(0.32)

        # Live transition 4: Phase Invert OFF
        current_stage[0] = "phase_inv_off"
        norm_cfg = preset_2_1_boombest_woofer(250.0)
        norm_cfg.invert_phase = False
        leader.update_node_dsp(flw_id, norm_cfg)
        time.sleep(0.32)

        # Live transition 5: Volume ramp 1.0 -> 0.35 -> 0.85
        current_stage[0] = "vol_low"
        leader.update_node_volume(flw_id, 0.35)
        time.sleep(0.24)
        current_stage[0] = "vol_high"
        leader.update_node_volume(flw_id, 0.85)
        time.sleep(0.24)

        post_stats = follower.player.get_stats()
        leader.set_playing(False)

        with follower_capture_lock:
            captured = list(follower_active_frames)

        # Verify stream continuity (zero late drops / zero underruns during active capture)
        drops_during = post_stats["dropped_late"] - pre_stats["dropped_late"]
        silence_during = post_stats["silence_frames"] - pre_stats["silence_frames"]
        print(
            f"  [OK] Streamed {post_stats['played_frames']} frames over UDP 47472 "
            f"(drops during transitions={drops_during}, underruns={silence_during})"
        )
        assert drops_during == 0, f"Unexpected dropped frames during streaming: {drops_during}"
        assert silence_during == 0, f"Unexpected silence underruns during streaming: {silence_during}"

        # Continuity check across EVERY 20ms boundary of the entire live transition recording
        all_arrs = [arr for _, arr in captured]
        b_d1, i_d1, b_d2, i_d2 = _analyze_boundary_continuity(all_arrs)
        print(
            f"  [OK] Live Dual-Tone Transitions Continuity ({len(all_arrs)} frames): "
            f"boundary max |d1|={b_d1:.4f} (interior={i_d1:.4f}), "
            f"boundary max |d2|={b_d2:.4f} (interior={i_d2:.4f})"
        )
        assert b_d2 <= max(i_d2 * 1.6, 0.08), f"Click/pop discontinuity spike at frame boundary: b_d2={b_d2} vs i_d2={i_d2}"

        # Measure real live frequency response from Follower's streamed PCM per stage
        def _stage_signal(stage_name: str) -> np.ndarray:
            arrs = [arr for st, arr in captured if st == stage_name]
            # Skip first 3 frames (crossfade + filter settling) and last 1 frame
            settled = arrs[3:-1] if len(arrs) > 5 else arrs
            assert len(settled) >= 4, f"Too few frames captured for stage '{stage_name}': {len(arrs)}"
            return np.vstack(settled)[:, 0].astype(np.float64) / 32768.0

        sig_flat = _stage_signal("flat")
        sig_bar = _stage_signal("bar_2_1")
        sig_woofer = _stage_signal("woofer_2_1")
        sig_vol_low = _stage_signal("vol_low")
        sig_vol_high = _stage_signal("vol_high")

        flat_60 = _tone_magnitude_db(sig_flat, 60.0)
        flat_3k = _tone_magnitude_db(sig_flat, 3000.0)
        bar_60 = _tone_magnitude_db(sig_bar, 60.0)
        bar_3k = _tone_magnitude_db(sig_bar, 3000.0)
        woof_60 = _tone_magnitude_db(sig_woofer, 60.0)
        woof_3k = _tone_magnitude_db(sig_woofer, 3000.0)

        bar_60_atten = flat_60 - bar_60
        woof_3k_atten = flat_3k - woof_3k
        woof_60_boost = woof_60 - flat_60

        print(
            f"  [OK] Live TCP 2.1 Bar (HP 130Hz + EQ): 60Hz atten = -{bar_60_atten:.2f} dB, "
            f"3kHz delta = {bar_3k - flat_3k:+.2f} dB"
        )
        print(
            f"  [OK] Live TCP 2.1 Woofer (HP 40 / LP 250 + Bass EQ): 3kHz atten = -{woof_3k_atten:.2f} dB, "
            f"60Hz boost = {woof_60_boost:+.2f} dB"
        )
        assert bar_60_atten > 11.0, f"Expected HP 130Hz to attenuate 60Hz > 11 dB, got {bar_60_atten:.2f} dB"
        assert (bar_3k - flat_3k) > -1.0, f"Expected 3kHz preserved on Bar, got {bar_3k - flat_3k:+.2f} dB"
        assert woof_3k_atten > 35.0, f"Expected LP 250Hz to attenuate 3kHz > 35 dB, got {woof_3k_atten:.2f} dB"
        assert woof_60_boost > 1.5, f"Expected Woofer bass boost at 60Hz > +1.5 dB, got {woof_60_boost:+.2f} dB"

        rms_low = float(np.sqrt(np.mean(sig_vol_low * sig_vol_low)))
        rms_high = float(np.sqrt(np.mean(sig_vol_high * sig_vol_high)))
        vol_ratio = rms_high / max(rms_low, 1e-9)
        print(f"  [OK] Live Volume Ramp (0.35 -> 0.85): RMS ratio = {vol_ratio:.2f}x (expected ~2.43x)")
        assert 1.8 < vol_ratio < 3.0, f"Volume ramp ratio out of range: {vol_ratio}"

        # Also run a pure 440 Hz sine live transition test for ultra-sensitive click/pop verification
        leader_source.set_custom_generator(_make_pure_sine_generator(440.0, amp=0.45), label="pure-440hz")
        with follower_capture_lock:
            follower_active_frames.clear()
        current_stage[0] = "sine_flat"
        leader.update_node_volume(flw_id, 1.0)
        leader.update_node_dsp(flw_id, preset_flat())
        leader.set_playing(True)

        deadline = time.monotonic() + 2.0
        while time.monotonic() < deadline:
            with follower_capture_lock:
                if len(follower_active_frames) >= 10:
                    break
            time.sleep(0.02)

        for cfg in (
            preset_2_1_nr4017_bar(),
            preset_2_1_boombest_woofer(250.0),
            DspConfig(invert_phase=True),
            DspConfig(invert_phase=False),
            preset_flat(),
        ):
            leader.update_node_dsp(flw_id, cfg)
            time.sleep(0.14)
        leader.update_node_volume(flw_id, 0.25)
        time.sleep(0.10)
        leader.update_node_volume(flw_id, 1.0)
        time.sleep(0.10)
        leader.set_playing(False)

        with follower_capture_lock:
            sine_arrs = [arr for _, arr in follower_active_frames]
        sb_d1, si_d1, sb_d2, si_d2 = _analyze_boundary_continuity(sine_arrs)
        print(
            f"  [OK] Pure 440Hz Live Transition Click Check ({len(sine_arrs)} frames): "
            f"boundary max |d1|={sb_d1:.5f} (interior={si_d1:.5f}), "
            f"boundary max |d2|={sb_d2:.5f} (interior={si_d2:.5f})"
        )
        assert sb_d2 < 0.015, f"Detected click/pop on 440Hz transition! boundary max |d2|={sb_d2:.5f}"

        return {
            "clock_offset_ms": clock_offset_ms,
            "rtt_ms": rtt_ms,
            "bar_60hz_atten_db": bar_60_atten,
            "woofer_3khz_atten_db": woof_3k_atten,
            "woofer_60hz_boost_db": woof_60_boost,
            "dual_boundary_d2": b_d2,
            "sine440_boundary_d2": sb_d2,
            "sine440_interior_d2": si_d2,
        }
    finally:
        leader.stop()
        follower.stop()


def test_3_dsp_math_and_file_source() -> dict:
    """Exact verification of crossover, phase invert, channel routing, tanh limiter, and WAV resampler."""
    print("\n=== [2/4] Exact DSP Math (Crossover, Phase, Routing, Limiter) & File Resampling ===")

    # 1. Pure HP 130 Hz & Pure LP 250 Hz on 60 Hz + 3000 Hz dual-tone
    n_frames = 25
    t = np.arange(n_frames * FRAME_SAMPLES, dtype=np.float64) / float(SAMPLE_RATE)
    dual = (0.35 * np.sin(2.0 * math.pi * 60.0 * t) + 0.35 * np.sin(2.0 * math.pi * 3000.0 * t)).astype(np.float32)
    dual_stereo = np.column_stack((dual, dual))

    def _run_dsp(cfg: DspConfig, x: np.ndarray) -> np.ndarray:
        eng = SyncMeshDsp(config=cfg, volume=1.0)
        outs = []
        for i in range(0, x.shape[0], FRAME_SAMPLES):
            outs.append(eng.process_float32(x[i : i + FRAME_SAMPLES]))
        return np.vstack(outs)

    y_flat = _run_dsp(DspConfig(), dual_stereo)[5 * FRAME_SAMPLES :, 0]
    y_hp = _run_dsp(DspConfig(hp_hz=130.0), dual_stereo)[5 * FRAME_SAMPLES :, 0]
    y_lp = _run_dsp(DspConfig(lp_hz=250.0), dual_stereo)[5 * FRAME_SAMPLES :, 0]

    hp_60_atten = _tone_magnitude_db(y_flat, 60.0) - _tone_magnitude_db(y_hp, 60.0)
    hp_3k_delta = _tone_magnitude_db(y_hp, 3000.0) - _tone_magnitude_db(y_flat, 3000.0)
    lp_3k_atten = _tone_magnitude_db(y_flat, 3000.0) - _tone_magnitude_db(y_lp, 3000.0)
    lp_60_delta = _tone_magnitude_db(y_lp, 60.0) - _tone_magnitude_db(y_flat, 60.0)

    print(f"  [OK] Pure HP 130 Hz: 60 Hz atten = -{hp_60_atten:.2f} dB, 3 kHz delta = {hp_3k_delta:+.2f} dB")
    print(f"  [OK] Pure LP 250 Hz: 3 kHz atten = -{lp_3k_atten:.2f} dB, 60 Hz delta = {lp_60_delta:+.2f} dB")
    assert hp_60_atten > 12.5 and abs(hp_3k_delta) < 0.5
    assert lp_3k_atten > 40.0 and abs(lp_60_delta) < 0.5

    # 2. Phase invert exact 180° flip
    y_inv = _run_dsp(DspConfig(invert_phase=True), dual_stereo)[5 * FRAME_SAMPLES :, 0]
    max_phase_err = float(np.max(np.abs(y_inv + y_flat)))
    print(f"  [OK] Phase Invert 180 deg: max(|y_inv + y_flat|) = {max_phase_err:.2e}")
    assert max_phase_err < 1e-5

    # 3. Channel routing modes exact math
    t1 = np.arange(FRAME_SAMPLES, dtype=np.float32) / float(SAMPLE_RATE)
    sig_l = 0.40 * np.sin(2.0 * math.pi * 440.0 * t1)
    sig_r = 0.25 * np.cos(2.0 * math.pi * 1000.0 * t1)
    asym = np.column_stack((sig_l, sig_r)).astype(np.float32)

    out_stereo = SyncMeshDsp(DspConfig(channel_mode="STEREO")).process_float32(asym)
    assert np.max(np.abs(out_stereo[:, 0] - sig_l)) < 1e-5 and np.max(np.abs(out_stereo[:, 1] - sig_r)) < 1e-5

    out_left = SyncMeshDsp(DspConfig(channel_mode="LEFT_ONLY")).process_float32(asym)
    assert np.max(np.abs(out_left[:, 0] - sig_l)) < 1e-5 and np.max(np.abs(out_left[:, 1] - sig_l)) < 1e-5

    out_right = SyncMeshDsp(DspConfig(channel_mode="RIGHT_ONLY")).process_float32(asym)
    assert np.max(np.abs(out_right[:, 0] - sig_r)) < 1e-5 and np.max(np.abs(out_right[:, 1] - sig_r)) < 1e-5

    mono_exp = 0.5 * (sig_l + sig_r)
    out_mono = SyncMeshDsp(DspConfig(channel_mode="MONO_SUM")).process_float32(asym)
    assert np.max(np.abs(out_mono[:, 0] - mono_exp)) < 1e-5 and np.max(np.abs(out_mono[:, 1] - mono_exp)) < 1e-5

    w = 1.5
    mid = 0.5 * (sig_l + sig_r)
    side = 0.5 * (sig_l - sig_r) * w
    out_wide = SyncMeshDsp(DspConfig(channel_mode="WIDE_360", stereo_width=w)).process_float32(asym)
    assert np.max(np.abs(out_wide[:, 0] - (mid + side))) < 1e-5 and np.max(np.abs(out_wide[:, 1] - (mid - side))) < 1e-5
    print("  [OK] Channel Routing (STEREO / LEFT_ONLY / RIGHT_ONLY / MONO_SUM / WIDE_360): exact match (<1e-5)")

    # 4. Soft-clip tanh limiter on +12 dB boosted full-scale 1 kHz sine + analytical knee check
    # Band index 5 is 1000 Hz
    boost_cfg = DspConfig(eq_gains_db=[0, 0, 0, 0, 0, 12.0, 0, 0, 0, 0], limiter=True)
    hard_cfg = DspConfig(eq_gains_db=[0, 0, 0, 0, 0, 12.0, 0, 0, 0, 0], limiter=False)
    t_lim = np.arange(10 * FRAME_SAMPLES, dtype=np.float32) / float(SAMPLE_RATE)
    hot = (0.95 * np.sin(2.0 * math.pi * 1000.0 * t_lim)).astype(np.float32)
    hot_stereo = np.column_stack((hot, hot))
    y_lim = _run_dsp(boost_cfg, hot_stereo)[4 * FRAME_SAMPLES :, 0]
    y_hard = _run_dsp(hard_cfg, hot_stereo)[4 * FRAME_SAMPLES :, 0]
    peak_lim = float(np.max(np.abs(y_lim)))
    assert peak_lim <= 1.0 and float(np.min(y_lim)) >= -1.0, f"Limiter exceeded [-1, 1]: {peak_lim}"

    # Verify smoother knee and strictly fewer saturated samples than hard clipping
    d2_lim = float(np.max(np.abs(np.diff(y_lim.astype(np.float64), n=2))))
    d2_hard = float(np.max(np.abs(np.diff(y_hard.astype(np.float64), n=2))))
    sat_lim = int(np.sum(np.abs(y_lim) >= 0.99999))
    sat_hard = int(np.sum(np.abs(y_hard) >= 0.99999))
    assert d2_lim < d2_hard, f"Expected soft limiter max|d2| ({d2_lim:.4f}) < hard clip ({d2_hard:.4f})"
    assert sat_lim < sat_hard, f"Expected soft limiter saturated samples ({sat_lim}) < hard clip ({sat_hard})"

    # Verify exact analytical tanh transfer function on [-2.0, +2.0] sweep
    ramp = np.linspace(-2.0, 2.0, FRAME_SAMPLES, dtype=np.float32)
    y_ramp = SyncMeshDsp(DspConfig(limiter=True)).process_float32(np.column_stack((ramp, ramp)))[:, 0]
    expected_ramp = np.where(
        np.abs(ramp) <= 0.8,
        ramp,
        np.sign(ramp) * (0.8 + 0.2 * np.tanh((np.abs(ramp) - 0.8) / 0.2)),
    ).astype(np.float32)
    ramp_err = float(np.max(np.abs(y_ramp - expected_ramp)))
    assert ramp_err < 1e-6, f"tanh limiter curve mismatch: {ramp_err}"

    # Verify smooth soft-knee peak strictly < 1.0 on moderate overload (+6 dB on 0.60 -> ~1.20 internal peak)
    knee_cfg = DspConfig(eq_gains_db=[0, 0, 0, 0, 0, 6.0, 0, 0, 0, 0], limiter=True)
    mod_hot = (0.60 * np.sin(2.0 * math.pi * 1000.0 * t_lim)).astype(np.float32)
    y_knee = _run_dsp(knee_cfg, np.column_stack((mod_hot, mod_hot)))[4 * FRAME_SAMPLES :, 0]
    knee_peak = float(np.max(np.abs(y_knee)))
    assert 0.90 < knee_peak < 0.999, f"Expected smooth soft-knee peak in (0.90, 0.999), got {knee_peak}"
    print(
        f"  [OK] tanh Soft-Clip Limiter: +12dB peak={peak_lim:.6f} (in [-1,1], max|d2|={d2_lim:.4f} < hard {d2_hard:.4f}, "
        f"curve err={ramp_err:.1e}); +6dB knee peak={knee_peak:.5f} (<1.0)"
    )

    # 5. AudioSourceReader: 44.1 kHz mono WAV -> 48 kHz stereo looping smoothly
    with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tf:
        wav_path = tf.name
    try:
        sr_in = 44100
        dur_samples = int(sr_in * 0.4)
        tt = np.arange(dur_samples, dtype=np.float64) / float(sr_in)
        mono_pcm = np.rint(0.5 * np.sin(2.0 * math.pi * 440.0 * tt) * 32767.0).astype("<i2")
        with wave.open(wav_path, "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(sr_in)
            wf.writeframes(mono_pcm.tobytes())

        reader = AudioSourceReader()
        info = reader.set_file(wav_path)
        assert info["sample_rate"] == 44100 and info["channels"] == 1
        # Read 35 frames = 0.7s (loops across 0.4s EOF!)
        frames = [np.frombuffer(reader.read_frame(), dtype="<i2").reshape(-1, 2) for _ in range(35)]
        reader.close()
        cat = np.vstack(frames).astype(np.float64) / 32768.0
        assert cat.shape == (35 * FRAME_SAMPLES, 2)
        assert np.max(np.abs(cat[:, 0] - cat[:, 1])) == 0.0  # Mono duplicated identically to L & R
        mag_440 = _tone_magnitude_db(cat[2 * FRAME_SAMPLES : 15 * FRAME_SAMPLES, 0], 440.0)
        print(f"  [OK] AudioSourceReader (44.1kHz mono WAV -> 48kHz stereo loop): 440Hz level = {mag_440:.2f} dBFS")
        assert mag_440 > -10.0
    finally:
        try:
            os.remove(wav_path)
        except OSError:
            pass

    return {
        "hp_60hz_atten_db": hp_60_atten,
        "lp_3khz_atten_db": lp_3k_atten,
        "limiter_peak": peak_lim,
        "limiter_knee_peak": knee_peak,
    }


def test_4_app_controller_and_devices() -> dict:
    """Verify AppController contract, device enumeration, and preset save/load/delete."""
    print("\n=== [3/4] AppController Contract & Windows Audio Devices ===")
    devs = list_output_devices(reinit=False)
    print(f"  [OK] Enumerated {len(devs)} Windows output devices:")
    for d in devs[:6]:
        tag = " [DEFAULT]" if d["is_default"] else ""
        print(f"       id={d['id']:2d} | {d['hostapi']:<18s} | {d['name']}{tag}")

    ctrl = AppController(
        mode="lead",
        device_name="ContractTest-PC",
        discovery_port=47570,
        control_port=47571,
        audio_port=47572,
        virtual_sink=lambda pcm, ts: None,
    )
    try:
        st = ctrl.get_state()
        for key in ("mode", "device_name", "local_ips", "selected_device_id", "devices", "follow", "lead"):
            assert key in st, f"Missing top-level state key: {key}"
        assert st["mode"] == "lead"

        ctrl.apply_preset("2_1_woofer_bar", swap_2_1=False, woofer_lp_hz=220.0)
        st = ctrl.apply_preset("party_360")
        assert st["lead"]["active_preset"] == "party_360"
        st = ctrl.save_custom_preset("_test_room_preset")
        assert "_test_room_preset" in st["lead"]["custom_presets"]
        st = ctrl.delete_custom_preset("_test_room_preset")
        assert "_test_room_preset" not in st["lead"]["custom_presets"]

        st = ctrl.set_mode("follow")
        assert st["mode"] == "follow"
        print("  [OK] AppController state schema, mode switching, and presets verified.")
    finally:
        ctrl.shutdown()
    return {"device_count": len(devs)}


def test_5_process_ram_under_60mb() -> dict:
    """Spawn a standalone SyncMesh PC Client subprocess (with Web UI) and measure real Windows Working Set."""
    print("\n=== [4/4] Standalone PC Client Process RAM Benchmark (< 60 MB Working Set) ===")

    probe_code = r"""
import ctypes, ctypes.wintypes as wt, json, os, sys, time, urllib.request
sys.path.insert(0, r"%s")

from app import AppController
from syncmesh.web_ui import start_web_server

class PROCESS_MEMORY_COUNTERS_EX(ctypes.Structure):
    _fields_ = [
        ("cb", wt.DWORD),
        ("PageFaultCount", wt.DWORD),
        ("PeakWorkingSetSize", ctypes.c_size_t),
        ("WorkingSetSize", ctypes.c_size_t),
        ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
        ("QuotaPagedPoolUsage", ctypes.c_size_t),
        ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
        ("QuotaNonPagedPoolUsage", ctypes.c_size_t),
        ("PagefileUsage", ctypes.c_size_t),
        ("PeakPagefileUsage", ctypes.c_size_t),
        ("PrivateUsage", ctypes.c_size_t),
    ]

k32 = ctypes.WinDLL("kernel32", use_last_error=True)
k32.GetCurrentProcess.restype = wt.HANDLE
k32.K32GetProcessMemoryInfo.argtypes = [wt.HANDLE, ctypes.POINTER(PROCESS_MEMORY_COUNTERS_EX), wt.DWORD]
k32.K32GetProcessMemoryInfo.restype = wt.BOOL

def get_mem_mb():
    pmc = PROCESS_MEMORY_COUNTERS_EX()
    pmc.cb = ctypes.sizeof(pmc)
    ok = k32.K32GetProcessMemoryInfo(k32.GetCurrentProcess(), ctypes.byref(pmc), pmc.cb)
    if not ok:
        raise RuntimeError(f"K32GetProcessMemoryInfo failed: {ctypes.get_last_error()}")
    return {
        "working_set_mb": round(pmc.WorkingSetSize / (1024 * 1024), 2),
        "peak_working_set_mb": round(pmc.PeakWorkingSetSize / (1024 * 1024), 2),
        "private_mb": round(pmc.PrivateUsage / (1024 * 1024), 2),
    }

# Exercise full SyncMesh PC Client (Lead streaming test_tone + active DSP biquads + Web UI HTTP server)
ctrl = AppController(
    mode="lead",
    device_name="RAM-Probe-PC",
    discovery_port=47670,
    control_port=47671,
    audio_port=47672,
    virtual_sink=lambda pcm, ts: None,
)
srv = start_web_server(ctrl, host="127.0.0.1", port=18765)
ctrl.apply_preset("2_1_woofer_bar")
ctrl.set_playing(True)
time.sleep(0.8)

# Verify Web UI HTTP endpoints respond cleanly
with urllib.request.urlopen("http://127.0.0.1:18765/", timeout=3) as r:
    html_len = len(r.read())
with urllib.request.urlopen("http://127.0.0.1:18765/api/state", timeout=3) as r:
    api_state = json.loads(r.read().decode("utf-8"))

mem = get_mem_mb()
mem["played_frames"] = api_state["lead"]["nodes"][0]["stats"]["played_frames"]
mem["web_ui_html_bytes"] = html_len
mem["api_mode"] = api_state["mode"]

srv.shutdown()
srv.server_close()
ctrl.shutdown()
print(json.dumps(mem))
""" % _PC_CLIENT_DIR.replace("\\", "\\\\")

    proc = subprocess.run(
        [sys.executable, "-c", probe_code],
        capture_output=True,
        text=True,
        timeout=30,
        check=True,
    )
    import json

    result = json.loads(proc.stdout.strip().splitlines()[-1])
    ws_mb = float(result["working_set_mb"])
    peak_mb = float(result["peak_working_set_mb"])
    priv_mb = float(result["private_mb"])
    frames = int(result["played_frames"])
    print(
        f"  [OK] Standalone SyncMesh PC Client + Web UI RAM (after {frames} DSP-filtered frames): "
        f"Working Set = {ws_mb:.2f} MB | Peak WS = {peak_mb:.2f} MB | Private = {priv_mb:.2f} MB"
    )
    print(
        f"  [OK] Web UI HTTP smoke test: GET / ({result['web_ui_html_bytes']:,} B), "
        f"GET /api/state (mode={result['api_mode']})"
    )
    assert ws_mb < 60.0, f"Working Set {ws_mb:.2f} MB exceeded 60.0 MB RAM budget!"
    assert result["web_ui_html_bytes"] > 10000
    assert result["api_mode"] == "lead"
    return result


def main() -> int:
    m1 = test_1_and_2_live_loopback_and_transitions()
    m2 = test_3_dsp_math_and_file_source()
    m3 = test_4_app_controller_and_devices()
    m4 = test_5_process_ram_under_60mb()

    print("\n================ SYNCMESH TEST SUMMARY ================")
    print(f"  Clock Offset : {m1['clock_offset_ms']:+.2f} ms  (target < 5.0 ms)")
    print(f"  Min RTT      : {m1['rtt_ms']:.2f} ms  (target < 10.0 ms)")
    print(f"  440Hz Clicks : boundary max |d2| = {m1['sine440_boundary_d2']:.5f} (interior = {m1['sine440_interior_d2']:.5f})")
    print(f"  HP 130 Hz    : 60 Hz attenuated by -{m2['hp_60hz_atten_db']:.2f} dB")
    print(f"  LP 250 Hz    : 3 kHz attenuated by -{m2['lp_3khz_atten_db']:.2f} dB")
    print(f"  Soft Limiter : +12dB peak = {m2['limiter_peak']:.6f} (in [-1,1]), +6dB knee = {m2['limiter_knee_peak']:.5f}")
    print(f"  Audio Devs   : {m3['device_count']} output devices enumerated")
    print(f"  Process RAM  : {m4['working_set_mb']:.2f} MB Working Set / {m4['private_mb']:.2f} MB Private (< 60 MB)")
    print("=======================================================")
    print("ALL TESTS PASSED!")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

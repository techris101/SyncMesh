"""SyncMesh Windows Audio I/O: device enumeration, jitter-buffered playback, and audio sources."""
from __future__ import annotations

import ctypes
import heapq
import logging
import math
import os
import threading
import time
import wave
from typing import Any, Callable, Dict, List, Optional, Tuple

import numpy as np

from .dsp import SyncMeshDsp
from .protocol import (
    BYTES_PER_STEREO_SAMPLE,
    CHANNELS,
    FRAME_BYTES,
    FRAME_MS,
    FRAME_SAMPLES,
    SAMPLE_RATE,
    TX_FRAME_SAMPLES,
    DspConfig,
    clamp,
    now_ms,
    now_ms_float,
)

logger = logging.getLogger("syncmesh.audio_io")

_SILENCE_FRAME = b"\x00" * FRAME_BYTES
_MAX_QUEUED_SAMPLES = SAMPLE_RATE * 3  # 3.0 seconds safety ceiling (works for 5ms & 20ms packets)
_RING_CAPACITY = 16384  # ~341ms @ 48kHz stereo float32 (~131 KB RAM)

# Micro-PLC 5ms (240-sample) raised-cosine fade-out / fade-in curves
_PLC_SAMPLES = TX_FRAME_SAMPLES  # 240 samples = 5.0 ms @ 48 kHz
_PLC_FADE_OUT = (0.5 * (1.0 + np.cos(np.linspace(0.0, math.pi, _PLC_SAMPLES, dtype=np.float32))))[:, np.newaxis]
_PLC_FADE_IN = (0.5 * (1.0 - np.cos(np.linspace(0.0, math.pi, _PLC_SAMPLES, dtype=np.float32))))[:, np.newaxis]

# Adaptive PLL drift-control parameters
_PLL_DEADBAND_MS = 8.0       # Bit-exact 1.0x playback inside ±8 ms
_PLL_MAX_ERR_MS = 120.0      # Full proportional correction reached at 120 ms
_PLL_MAX_RATE_DELTA = 0.004  # ±0.4% max rate bend (0.996x..1.004x, <0.07 semitones, inaudible)
_HARD_RESYNC_ERR_MS = 150.0  # Smooth crossfade-resync only on large seek/reconnect
_DRY_UNLOCK_SAMPLES = int(0.150 * SAMPLE_RATE)  # Unlock stream after 150 ms of empty queue

# Ref-counted Windows 1ms multimedia timer so 20ms pacing loops avoid 15.6ms default jitter
_TIMER_LOCK = threading.Lock()
_TIMER_REFCOUNT = 0

# Track active hardware streams so refresh_devices() never tears down PortAudio mid-playback
_STREAM_LOCK = threading.Lock()
_ACTIVE_HW_STREAMS = 0


def acquire_high_res_timer() -> None:
    """Request 1ms timer resolution on Windows (no-op on other OSes)."""
    global _TIMER_REFCOUNT
    if os.name != "nt":
        return
    with _TIMER_LOCK:
        if _TIMER_REFCOUNT == 0:
            try:
                ctypes.windll.winmm.timeBeginPeriod(1)
            except Exception:
                pass
        _TIMER_REFCOUNT += 1


def release_high_res_timer() -> None:
    """Release 1ms timer resolution on Windows."""
    global _TIMER_REFCOUNT
    if os.name != "nt":
        return
    with _TIMER_LOCK:
        if _TIMER_REFCOUNT > 0:
            _TIMER_REFCOUNT -= 1
            if _TIMER_REFCOUNT == 0:
                try:
                    ctypes.windll.winmm.timeEndPeriod(1)
                except Exception:
                    pass


def _get_sounddevice():
    import sounddevice as sd

    return sd


def _hostapi_rank(name: str) -> int:
    lower = name.lower()
    if "wasapi" in lower:
        return 0
    if "directsound" in lower:
        return 1
    if "mme" in lower:
        return 2
    if "wdm-ks" in lower:
        return 99
    return 50


def list_output_devices(reinit: bool = False) -> List[Dict[str, Any]]:
    """Return available output devices cleanly ranked (WASAPI -> DirectSound -> MME).

    Each item has keys:
      id, name, hostapi, max_output_channels, default_samplerate, is_default
    """
    try:
        sd = _get_sounddevice()
    except Exception as exc:
        logger.warning("sounddevice unavailable: %s", exc)
        return []

    if reinit:
        with _STREAM_LOCK:
            if _ACTIVE_HW_STREAMS == 0:
                try:
                    sd._terminate()
                    sd._initialize()
                except Exception as exc:
                    logger.debug("PortAudio reinit skipped: %s", exc)

    try:
        devices = sd.query_devices()
        hostapis = sd.query_hostapis()
    except Exception as exc:
        logger.warning("Failed to query audio devices: %s", exc)
        return []

    default_out_id: Optional[int] = None
    try:
        default_dev = sd.default.device
        if isinstance(default_dev, (tuple, list)) and len(default_dev) >= 2:
            if default_dev[1] is not None and int(default_dev[1]) >= 0:
                default_out_id = int(default_dev[1])
        elif isinstance(default_dev, int) and default_dev >= 0:
            default_out_id = default_dev
    except Exception:
        default_out_id = None

    # Also detect WASAPI default output device so Bluetooth speakers stand out nicely
    wasapi_default_id: Optional[int] = None
    for api in hostapis:
        if "wasapi" in str(api.get("name", "")).lower():
            d_out = api.get("default_output_device", -1)
            if isinstance(d_out, int) and d_out >= 0:
                wasapi_default_id = d_out
            break

    preferred: List[Tuple[Tuple[int, int, str, int], Dict[str, Any]]] = []
    fallback_all: List[Tuple[Tuple[int, int, str, int], Dict[str, Any]]] = []

    for idx, dev in enumerate(devices):
        max_out = int(dev.get("max_output_channels", 0))
        if max_out <= 0:
            continue
        api_idx = int(dev.get("hostapi", 0))
        api_name = str(hostapis[api_idx]["name"]) if 0 <= api_idx < len(hostapis) else "Unknown"
        rank = _hostapi_rank(api_name)
        is_def = bool(idx == default_out_id or (default_out_id is None and idx == wasapi_default_id))

        entry = {
            "id": int(idx),
            "name": str(dev.get("name", f"Device {idx}")).strip(),
            "hostapi": api_name,
            "max_output_channels": max_out,
            "default_samplerate": float(dev.get("default_samplerate", SAMPLE_RATE)),
            "is_default": is_def,
        }
        sort_key = (0 if is_def else 1, rank, entry["name"].lower(), int(idx))
        fallback_all.append((sort_key, entry))
        if rank < 99:  # Prefer WASAPI / DirectSound / MME over raw WDM-KS duplicates
            preferred.append((sort_key, entry))

    chosen = preferred if preferred else fallback_all
    chosen.sort(key=lambda pair: pair[0])
    return [entry for _, entry in chosen]


class SyncAudioPlayer:
    """Jitter-buffered, PLL clock-synchronized 48kHz stereo player with real-time Float32 DSP.

    Uses a continuous 48kHz Float32 output ring buffer + continuous fractional-phase resampler so
    any hardware callback size (128, 441, 448, 480, 512, 882, 960, 1024) and any sample rate
    (44.1 / 48 / 96 kHz) renders smoothly with zero speed distortion, zero clicks, adaptive
    inaudible PLL drift correction, and 5ms cosine micro-PLC on Wi-Fi packet loss.
    """

    def __init__(
        self,
        device_id: Optional[int] = None,
        dsp_config: Optional[DspConfig] = None,
        volume: float = 1.0,
        delay_ms: float = 0.0,
        playing: bool = True,
        virtual_sink: Optional[Callable[[bytes, int], None]] = None,
    ) -> None:
        self.dsp = SyncMeshDsp(config=dsp_config, volume=volume, sample_rate=SAMPLE_RATE)
        self._device_id: Optional[int] = device_id
        self._virtual_sink = virtual_sink

        # Strict lock hierarchy: _stream_op_lock -> _render_lock -> _queue_lock -> _state_lock; _cal_lock is leaf
        self._stream_op_lock = threading.Lock()
        self._render_lock = threading.Lock()
        self._queue_lock = threading.Lock()
        self._state_lock = threading.Lock()
        self._cal_lock = threading.Lock()

        self._delay_ms: float = clamp(float(delay_ms), -300.0, 300.0)
        self._clock_offset_ms: float = 0.0
        self._playing: bool = bool(playing)

        # Min-heap of (play_at_leader_ms, seq, pcm_bytes)
        self._heap: List[Tuple[int, int, bytes]] = []
        self._queued_samples: int = 0

        # Continuous 48 kHz Float32 output ring buffer & fractional-phase resampler state
        self._ring_buf = np.zeros((_RING_CAPACITY, CHANNELS), dtype=np.float32)
        self._ring_head: int = 0
        self._ring_tail: int = 0
        self._ring_head_leader_ms: float = 0.0
        self._resample_phase: float = 0.0
        self._stream_locked: bool = False
        self._in_plc: bool = False
        self._plc_dry_samples: int = 0
        self._last_audio_tail = np.zeros((_PLC_SAMPLES, CHANNELS), dtype=np.float32)
        self._err_ema_ms: float = 0.0
        self._pll_rate: float = 1.0

        # Dedicated acoustic calibration buffer (bypasses jitter buffer & EQ, keeps HW resampler + volume)
        self._cal_buf: Optional[np.ndarray] = None
        self._cal_pos: int = 0
        self._cal_phase: float = 0.0

        # Telemetry counters
        self._rx_packets: int = 0
        self._played_frames: int = 0
        self._dropped_late: int = 0
        self._silence_frames: int = 0
        self._plc_frames: int = 0

        # Output transport state
        self._running: bool = False
        self._stream: Any = None
        self._stream_error: Optional[str] = None
        self._hw_samplerate: int = SAMPLE_RATE
        self._virtual_thread: Optional[threading.Thread] = None
        self._stop_event = threading.Event()

    @property
    def device_id(self) -> Optional[int]:
        return self._device_id

    @property
    def delay_ms(self) -> float:
        with self._state_lock:
            return self._delay_ms

    @property
    def clock_offset_ms(self) -> float:
        with self._state_lock:
            return self._clock_offset_ms

    @property
    def playing(self) -> bool:
        with self._state_lock:
            return self._playing

    @property
    def stream_error(self) -> Optional[str]:
        return self._stream_error

    @property
    def hw_samplerate(self) -> int:
        return self._hw_samplerate

    def start(self) -> None:
        with self._stream_op_lock:
            if self._running:
                return
            self._running = True
            self._stop_event.clear()
            self._stream_error = None
            if self._virtual_sink is not None:
                self._virtual_thread = threading.Thread(
                    target=self._virtual_pacing_loop,
                    name="SyncMesh-VirtualSink",
                    daemon=True,
                )
                self._virtual_thread.start()
            else:
                self._open_hw_stream_locked()

    def stop(self) -> None:
        with self._stream_op_lock:
            if not self._running:
                return
            self._running = False
            self._stop_event.set()
            vthread = self._virtual_thread
            self._virtual_thread = None
            self._close_hw_stream_locked()

        if vthread is not None and vthread.is_alive():
            vthread.join(timeout=1.0)

        self.clear_calibration()
        self.flush()

    def _open_hw_stream_locked(self) -> None:
        global _ACTIVE_HW_STREAMS
        self._close_hw_stream_locked()
        sd = _get_sounddevice()

        candidates: List[Tuple[Optional[int], int]] = []
        dev_id = self._device_id
        def_sr: Optional[int] = None
        if dev_id is not None:
            try:
                info = sd.query_devices(dev_id)
                def_sr = int(round(float(info.get("default_samplerate", SAMPLE_RATE))))
            except Exception:
                def_sr = None

        # Prefer the device's native default rate when it is a standard rate (e.g. 44100 Hz for
        # Bluetooth WASAPI headphones) so WASAPI opens immediately without extra resampling.
        if def_sr is not None and def_sr in (44100, 48000, 88200, 96000) and def_sr != SAMPLE_RATE:
            candidates.append((dev_id, def_sr))
        candidates.append((dev_id, SAMPLE_RATE))
        if def_sr is not None and def_sr > 0 and (dev_id, def_sr) not in candidates:
            candidates.append((dev_id, def_sr))
        if (dev_id, 44100) not in candidates:
            candidates.append((dev_id, 44100))
        # Fallback to system default device if selected device failed completely
        if dev_id is not None:
            candidates.append((None, SAMPLE_RATE))
            candidates.append((None, 44100))

        last_exc: Optional[Exception] = None
        for cand_dev, cand_sr in candidates:
            try:
                self._hw_samplerate = int(cand_sr)
                # blocksize=0 lets WASAPI deliver its native period (e.g. 441 @ 44.1kHz, 480 @ 48kHz)
                stream = sd.RawOutputStream(
                    samplerate=cand_sr,
                    channels=CHANNELS,
                    dtype="int16",
                    blocksize=0,
                    device=cand_dev,
                    latency="low",
                    callback=self._audio_callback,
                )
                stream.start()
                self._stream = stream
                self._stream_error = None
                with _STREAM_LOCK:
                    _ACTIVE_HW_STREAMS += 1
                logger.info(
                    "Opened audio output device=%s at %d Hz (continuous 48kHz->%dHz PLL resampler active)",
                    cand_dev,
                    cand_sr,
                    cand_sr,
                )
                return
            except Exception as exc:
                last_exc = exc

        self._stream = None
        self._stream_error = str(last_exc) if last_exc else "Failed to open any audio output device"
        logger.warning("Failed to open audio output device %s: %s", self._device_id, self._stream_error)

    def _close_hw_stream_locked(self) -> None:
        global _ACTIVE_HW_STREAMS
        if self._stream is not None:
            try:
                self._stream.stop()
            except Exception:
                pass
            try:
                self._stream.close()
            except Exception:
                pass
            self._stream = None
            with _STREAM_LOCK:
                _ACTIVE_HW_STREAMS = max(0, _ACTIVE_HW_STREAMS - 1)

    def _virtual_pacing_loop(self) -> None:
        acquire_high_res_timer()
        try:
            period_s = FRAME_MS / 1000.0
            next_tick = time.perf_counter()
            while not self._stop_event.is_set():
                now_local = now_ms_float()
                try:
                    pcm = self.pull_frame(now_local)
                except Exception as exc:
                    logger.exception("pull_frame error: %s", exc)
                    pcm = _SILENCE_FRAME
                sink = self._virtual_sink
                if sink is not None:
                    try:
                        sink(pcm, int(now_local))
                    except Exception as exc:
                        logger.error("virtual_sink error: %s", exc)

                next_tick += period_s
                now_p = time.perf_counter()
                if next_tick < now_p - 0.005:
                    # Never burst multiple 20ms frames at 0ms spacing after an OS scheduler pause
                    next_tick = now_p + period_s
                remaining = next_tick - now_p
                if remaining > 0.002:
                    self._stop_event.wait(remaining - 0.0015)
                while not self._stop_event.is_set() and time.perf_counter() < next_tick:
                    time.sleep(0)
        finally:
            release_high_res_timer()

    def _audio_callback(self, outdata: Any, frames: int, time_info: Any, status: Any) -> None:
        pcm = self.render_pcm_i16(frames, self._hw_samplerate, now_ms_float())
        out_len = len(outdata)
        if len(pcm) == out_len:
            outdata[:] = pcm
        else:
            copy_len = min(len(pcm), out_len)
            outdata[:copy_len] = pcm[:copy_len]
            if copy_len < out_len:
                outdata[copy_len:] = b"\x00" * (out_len - copy_len)

    def set_dsp(self, config: DspConfig) -> None:
        self.dsp.set_dsp(config)

    def set_volume(self, vol: float) -> None:
        self.dsp.set_volume(vol)

    def set_delay(self, delay_ms: float) -> None:
        with self._state_lock:
            self._delay_ms = clamp(float(delay_ms), -300.0, 300.0)

    def set_clock_offset(self, offset_ms: float) -> None:
        with self._state_lock:
            self._clock_offset_ms = float(offset_ms)

    def set_playing(self, playing: bool) -> None:
        playing_bool = bool(playing)
        with self._state_lock:
            was_playing = self._playing
            self._playing = playing_bool
        if not playing_bool:
            self.flush()
            self.dsp.reset_state()
        elif not was_playing:
            # Ensure fresh stream lock-in on resume
            with self._render_lock:
                self._reset_ring_locked()

    def _reset_ring_locked(self) -> None:
        self._ring_head = 0
        self._ring_tail = 0
        self._ring_head_leader_ms = 0.0
        self._resample_phase = 0.0
        self._stream_locked = False
        self._in_plc = False
        self._plc_dry_samples = 0
        self._last_audio_tail.fill(0.0)
        self._err_ema_ms = 0.0
        self._pll_rate = 1.0

    def flush(self) -> None:
        with self._render_lock:
            self._reset_ring_locked()
            with self._queue_lock:
                self._heap.clear()
                self._queued_samples = 0

    def play_calibration_pcm(self, pcm_f32: np.ndarray) -> None:
        """Queue 48kHz Float32 calibration audio (chirp/tone), bypassing jitter buffer and EQ."""
        arr = np.asarray(pcm_f32, dtype=np.float32)
        if arr.ndim == 1:
            arr = np.column_stack((arr, arr))
        elif arr.ndim == 2 and arr.shape[1] == 1:
            arr = np.repeat(arr, 2, axis=1)
        elif arr.ndim != 2 or arr.shape[1] < 2:
            raise ValueError(f"Invalid calibration PCM shape: {arr.shape}")
        if arr.shape[0] == 0:
            return
        buf = np.ascontiguousarray(arr[:, :2], dtype=np.float32)
        with self._cal_lock:
            self._cal_buf = buf
            self._cal_pos = 0
            self._cal_phase = 0.0

    def clear_calibration(self) -> None:
        """Stop any active acoustic calibration signal and resume normal stream."""
        with self._cal_lock:
            self._cal_buf = None
            self._cal_pos = 0
            self._cal_phase = 0.0

    def set_device(self, device_id: Optional[int]) -> None:
        with self._stream_op_lock:
            self._device_id = device_id
            if self._running and self._virtual_sink is None:
                self._open_hw_stream_locked()

    def enqueue_frame(self, seq: int, play_at_leader_ms: int, pcm_bytes: bytes) -> None:
        """Push an incoming timestamped stereo PCM16 frame (5ms..20ms) into the jitter buffer."""
        n_bytes = len(pcm_bytes)
        if n_bytes < BYTES_PER_STEREO_SAMPLE:
            return
        rem = n_bytes % BYTES_PER_STEREO_SAMPLE
        if rem != 0:
            pcm_bytes = pcm_bytes[: n_bytes - rem]
            n_bytes = len(pcm_bytes)
        n_samples = n_bytes // BYTES_PER_STEREO_SAMPLE

        with self._state_lock:
            is_playing = self._playing

        with self._queue_lock:
            self._rx_packets += 1
            if not is_playing:
                return
            heapq.heappush(self._heap, (int(play_at_leader_ms), int(seq), pcm_bytes))
            self._queued_samples += n_samples
            while self._queued_samples > _MAX_QUEUED_SAMPLES and self._heap:
                _, _, dropped_pcm = heapq.heappop(self._heap)
                self._queued_samples -= len(dropped_pcm) // BYTES_PER_STEREO_SAMPLE
                self._dropped_late += 1

    @staticmethod
    def _pcm16_to_f32(pcm_bytes: bytes) -> np.ndarray:
        samples = np.frombuffer(pcm_bytes, dtype="<i2").reshape(-1, CHANNELS)
        return samples.astype(np.float32) * np.float32(1.0 / 32768.0)

    def _ring_append_locked(self, chunk: np.ndarray) -> None:
        n = chunk.shape[0]
        if n <= 0:
            return
        if self._ring_tail + n > _RING_CAPACITY:
            rem = self._ring_tail - self._ring_head
            if rem > 0:
                self._ring_buf[:rem] = self._ring_buf[self._ring_head : self._ring_tail]
            self._ring_head = 0
            self._ring_tail = rem
            if self._ring_tail + n > _RING_CAPACITY:
                overflow = (self._ring_tail + n) - _RING_CAPACITY
                keep = max(0, self._ring_tail - overflow)
                if keep > 0:
                    self._ring_buf[:keep] = self._ring_buf[overflow : self._ring_tail]
                self._ring_head_leader_ms += overflow * (1000.0 / SAMPLE_RATE)
                self._ring_tail = keep
                if n > _RING_CAPACITY:
                    chunk = chunk[-_RING_CAPACITY:]
                    n = _RING_CAPACITY
        self._ring_buf[self._ring_tail : self._ring_tail + n] = chunk
        self._ring_tail += n

    def _update_last_tail_locked(self, chunk: np.ndarray) -> None:
        n = chunk.shape[0]
        if n >= _PLC_SAMPLES:
            self._last_audio_tail[:] = chunk[-_PLC_SAMPLES:]
        elif n > 0:
            keep = _PLC_SAMPLES - n
            self._last_audio_tail[:keep] = self._last_audio_tail[n:]
            self._last_audio_tail[keep:] = chunk

    def _make_plc_fadeout_locked(self, n_samples: int) -> np.ndarray:
        fade_n = min(n_samples, _PLC_SAMPLES)
        tail_rev = self._last_audio_tail[-fade_n:][::-1]
        if fade_n == _PLC_SAMPLES:
            faded = tail_rev * _PLC_FADE_OUT
        else:
            curve = (0.5 * (1.0 + np.cos(np.linspace(0.0, math.pi, fade_n, dtype=np.float32))))[:, np.newaxis]
            faded = tail_rev * curve
        if n_samples > fade_n:
            out = np.zeros((n_samples, CHANNELS), dtype=np.float32)
            out[:fade_n] = faded
            return out
        return faded

    @staticmethod
    def _apply_fade_in(chunk: np.ndarray) -> np.ndarray:
        n = chunk.shape[0]
        fade_n = min(n, _PLC_SAMPLES)
        if fade_n <= 0:
            return chunk
        out = chunk.copy()
        if fade_n == _PLC_SAMPLES:
            out[:fade_n] *= _PLC_FADE_IN
        else:
            curve = (0.5 * (1.0 - np.cos(np.linspace(0.0, math.pi, fade_n, dtype=np.float32))))[:, np.newaxis]
            out[:fade_n] *= curve
        return out

    def _crossfade_resync_locked(self, expected_leader_ms: float) -> None:
        """Smoothly crossfade-resync to the packet closest to `expected_leader_ms` when |err| > 150ms."""
        avail = self._ring_tail - self._ring_head
        if avail >= _PLC_SAMPLES:
            old_tail = self._ring_buf[self._ring_head : self._ring_head + _PLC_SAMPLES].copy()
        elif avail > 0:
            old_tail = np.zeros((_PLC_SAMPLES, CHANNELS), dtype=np.float32)
            old_tail[:avail] = self._ring_buf[self._ring_head : self._ring_tail]
            rem = _PLC_SAMPLES - avail
            old_tail[avail:] = self._make_plc_fadeout_locked(rem)
        else:
            old_tail = self._make_plc_fadeout_locked(_PLC_SAMPLES)

        self._ring_head = 0
        self._ring_tail = 0
        self._resample_phase = 0.0
        self._err_ema_ms = 0.0
        self._pll_rate = 1.0

        picked: Optional[Tuple[int, bytes]] = None
        with self._queue_lock:
            while self._heap and self._heap[0][0] < expected_leader_ms - 10.0:
                _, _, stale_pcm = heapq.heappop(self._heap)
                self._queued_samples -= len(stale_pcm) // BYTES_PER_STEREO_SAMPLE
                self._dropped_late += 1
            if self._heap and self._heap[0][0] <= expected_leader_ms + 30.0:
                pkt_ms, _, pcm_bytes = heapq.heappop(self._heap)
                self._queued_samples -= len(pcm_bytes) // BYTES_PER_STEREO_SAMPLE
                self._played_frames += 1
                picked = (pkt_ms, pcm_bytes)

        if picked is not None:
            pkt_ms, pcm_bytes = picked
            proc = self.dsp.process_float32(self._pcm16_to_f32(pcm_bytes))
            k = min(proc.shape[0], _PLC_SAMPLES)
            if k > 0:
                proc = proc.copy()
                if k == _PLC_SAMPLES:
                    proc[:k] = old_tail[:k] * _PLC_FADE_OUT + proc[:k] * _PLC_FADE_IN
                else:
                    fin = (0.5 * (1.0 - np.cos(np.linspace(0.0, math.pi, k, dtype=np.float32))))[:, np.newaxis]
                    proc[:k] = old_tail[:k] * (1.0 - fin) + proc[:k] * fin
            self._ring_head_leader_ms = float(pkt_ms)
            self._stream_locked = True
            self._in_plc = False
            self._plc_dry_samples = 0
            self._ring_append_locked(proc)
            self._update_last_tail_locked(proc)
        else:
            # Fade out gracefully and unlock to wait cleanly for future scheduled packets
            faded = old_tail * _PLC_FADE_OUT
            self._ring_head_leader_ms = expected_leader_ms
            self._ring_append_locked(faded)
            self._in_plc = True
            self._plc_dry_samples = _DRY_UNLOCK_SAMPLES
            self._stream_locked = False

    def _fill_ring_to_locked(self, need_samples: int, expected_leader_ms: float) -> bool:
        """Ensure `_ring_buf` has at least `need_samples` 48 kHz frames. Returns False if still silent."""
        if not self._stream_locked:
            picked: Optional[Tuple[int, bytes]] = None
            with self._queue_lock:
                while self._heap and self._heap[0][0] < expected_leader_ms - 45.0:
                    _, _, stale_pcm = heapq.heappop(self._heap)
                    self._queued_samples -= len(stale_pcm) // BYTES_PER_STEREO_SAMPLE
                    self._dropped_late += 1
                if not self._heap:
                    self._silence_frames += 1
                    return False
                if self._heap[0][0] > expected_leader_ms + 8.0:
                    self._silence_frames += 1
                    return False
                pkt_ms, _, pcm_bytes = heapq.heappop(self._heap)
                self._queued_samples -= len(pcm_bytes) // BYTES_PER_STEREO_SAMPLE
                self._played_frames += 1
                picked = (pkt_ms, pcm_bytes)

            pkt_ms, pcm_bytes = picked
            proc = self.dsp.process_float32(self._pcm16_to_f32(pcm_bytes))
            proc = self._apply_fade_in(proc)
            self._ring_head = 0
            self._ring_tail = 0
            self._resample_phase = 0.0
            self._ring_head_leader_ms = float(pkt_ms)
            self._stream_locked = True
            self._in_plc = False
            self._plc_dry_samples = 0
            self._err_ema_ms = float(pkt_ms) - expected_leader_ms
            self._pll_rate = 1.0
            self._ring_append_locked(proc)
            self._update_last_tail_locked(proc)

        while (self._ring_tail - self._ring_head) < need_samples:
            avail = self._ring_tail - self._ring_head
            tail_leader_ms = self._ring_head_leader_ms + avail * (1000.0 / SAMPLE_RATE)

            action = "dry"
            picked_pcm: Optional[bytes] = None
            gap_ms = 0.0
            with self._queue_lock:
                while self._heap and self._heap[0][0] < tail_leader_ms - 15.0:
                    _, _, stale_pcm = heapq.heappop(self._heap)
                    self._queued_samples -= len(stale_pcm) // BYTES_PER_STEREO_SAMPLE
                    self._dropped_late += 1
                if self._heap:
                    pkt_ms = self._heap[0][0]
                    gap_ms = float(pkt_ms) - tail_leader_ms
                    if gap_ms <= 2.5:
                        _, _, picked_pcm = heapq.heappop(self._heap)
                        self._queued_samples -= len(picked_pcm) // BYTES_PER_STEREO_SAMPLE
                        self._played_frames += 1
                        action = "pop"
                    elif gap_ms <= 120.0:
                        action = "gap"
                    else:
                        action = "big_gap"

            if action == "pop" and picked_pcm is not None:
                proc = self.dsp.process_float32(self._pcm16_to_f32(picked_pcm))
                if self._in_plc:
                    proc = self._apply_fade_in(proc)
                    self._in_plc = False
                    self._plc_dry_samples = 0
                self._ring_append_locked(proc)
                self._update_last_tail_locked(proc)
            elif action == "gap":
                gap_samples = max(1, int(round(gap_ms * SAMPLE_RATE / 1000.0)))
                fill_n = min(gap_samples, max(_PLC_SAMPLES, need_samples - avail))
                if not self._in_plc:
                    plc_chunk = self._make_plc_fadeout_locked(fill_n)
                    self._in_plc = True
                    self._plc_dry_samples = fill_n
                else:
                    plc_chunk = np.zeros((fill_n, CHANNELS), dtype=np.float32)
                    self._plc_dry_samples += fill_n
                with self._queue_lock:
                    self._plc_frames += 1
                self._ring_append_locked(plc_chunk)
            elif action == "big_gap":
                rem_need = max(1, need_samples - avail)
                if not self._in_plc:
                    fade_n = max(rem_need, _PLC_SAMPLES)
                    self._ring_append_locked(self._make_plc_fadeout_locked(fade_n))
                    self._in_plc = True
                    with self._queue_lock:
                        self._plc_frames += 1
                else:
                    self._ring_append_locked(np.zeros((rem_need, CHANNELS), dtype=np.float32))
                    with self._queue_lock:
                        self._silence_frames += 1
                self._stream_locked = False
                break
            else:
                # Queue genuinely dry
                rem_need = max(1, need_samples - avail)
                if not self._in_plc:
                    fade_n = max(rem_need, _PLC_SAMPLES)
                    self._ring_append_locked(self._make_plc_fadeout_locked(fade_n))
                    self._in_plc = True
                    self._plc_dry_samples = fade_n
                    with self._queue_lock:
                        self._plc_frames += 1
                else:
                    self._ring_append_locked(np.zeros((rem_need, CHANNELS), dtype=np.float32))
                    self._plc_dry_samples += rem_need
                    with self._queue_lock:
                        self._silence_frames += 1
                if self._plc_dry_samples >= _DRY_UNLOCK_SAMPLES:
                    self._stream_locked = False
                    break

        return (self._ring_tail - self._ring_head) > 0

    def _render_calibration_if_active(self, frames: int, hw_sr: int) -> Optional[np.ndarray]:
        """Pull & resample calibration audio if queued (bypasses jitter buffer & EQ, keeps volume)."""
        with self._cal_lock:
            buf = self._cal_buf
            if buf is None:
                return None
            total = buf.shape[0]
            rem = total - self._cal_pos
            if rem <= 0:
                self._cal_buf = None
                self._cal_pos = 0
                self._cal_phase = 0.0
                return None

            step = float(SAMPLE_RATE) / float(hw_sr)
            exact_copy = abs(step - 1.0) < 1e-9 and self._cal_phase < 1e-9
            need = frames if exact_copy else (int(math.floor(self._cal_phase + frames * step)) + 2)

            if rem >= need:
                src = buf[self._cal_pos : self._cal_pos + need]
            else:
                src = np.zeros((need, CHANNELS), dtype=np.float32)
                src[:rem] = buf[self._cal_pos : total]

            if exact_copy:
                out = src[:frames].copy()
                int_adv = frames
                new_phase = 0.0
            else:
                pos = self._cal_phase + np.arange(frames, dtype=np.float64) * step
                i0 = np.floor(pos).astype(np.int32)
                frac = (pos - i0).astype(np.float32)[:, np.newaxis]
                out = src[i0] * (1.0 - frac) + src[i0 + 1] * frac
                next_phase = self._cal_phase + frames * step
                int_adv = int(math.floor(next_phase))
                new_phase = next_phase - int_adv

            self._cal_pos += int_adv
            self._cal_phase = new_phase
            if self._cal_pos >= total:
                self._cal_buf = None
                self._cal_pos = 0
                self._cal_phase = 0.0

        vol = self.dsp.volume
        if vol != 1.0:
            out = out * np.float32(vol)
        np.clip(out, -1.0, 1.0, out=out)

        # Ensure normal stream re-locks cleanly once calibration finishes
        with self._render_lock:
            if self._stream_locked:
                self._reset_ring_locked()
        return out

    def render_float32(self, frames: int, hw_sr: int = SAMPLE_RATE, now_local_ms: Optional[float] = None) -> np.ndarray:
        """Render `frames` stereo float32 samples at `hw_sr` Hz via continuous PLL + fractional resampler."""
        if frames <= 0:
            return np.zeros((0, CHANNELS), dtype=np.float32)

        # 1. Calibration signal takes priority (works even when normal playback is paused!)
        cal_out = self._render_calibration_if_active(frames, hw_sr)
        if cal_out is not None:
            return cal_out

        now_val = now_ms_float() if now_local_ms is None else float(now_local_ms)

        with self._state_lock:
            if not self._playing:
                return np.zeros((frames, CHANNELS), dtype=np.float32)
            offset_ms = self._clock_offset_ms
            delay_ms = self._delay_ms

        expected_leader_ms = now_val - offset_ms - delay_ms

        with self._render_lock:
            if self._stream_locked:
                playhead_leader_ms = self._ring_head_leader_ms + self._resample_phase * (1000.0 / SAMPLE_RATE)
                err_ms = playhead_leader_ms - expected_leader_ms
                if abs(err_ms) > _HARD_RESYNC_ERR_MS:
                    self._crossfade_resync_locked(expected_leader_ms)
                else:
                    self._err_ema_ms = 0.85 * self._err_ema_ms + 0.15 * err_ms
                    if abs(self._err_ema_ms) <= _PLL_DEADBAND_MS:
                        self._pll_rate = 1.0
                    else:
                        mag = min(
                            1.0,
                            (abs(self._err_ema_ms) - _PLL_DEADBAND_MS) / (_PLL_MAX_ERR_MS - _PLL_DEADBAND_MS),
                        )
                        corr = _PLL_MAX_RATE_DELTA * mag
                        # err > 0 (ahead) -> slow down (<1.0); err < 0 (behind) -> speed up (>1.0)
                        self._pll_rate = 1.0 - math.copysign(corr, self._err_ema_ms)

            step = (float(SAMPLE_RATE) / float(hw_sr)) * self._pll_rate
            exact_copy = abs(step - 1.0) < 1e-9 and self._resample_phase < 1e-9
            need = frames if exact_copy else (int(math.floor(self._resample_phase + frames * step)) + 2)

            if not self._fill_ring_to_locked(need, expected_leader_ms):
                return np.zeros((frames, CHANNELS), dtype=np.float32)

            avail = self._ring_tail - self._ring_head
            if avail < need:
                self._ring_append_locked(np.zeros((need - avail, CHANNELS), dtype=np.float32))

            if exact_copy:
                out = self._ring_buf[self._ring_head : self._ring_head + frames].copy()
                self._ring_head += frames
                self._ring_head_leader_ms += frames * (1000.0 / SAMPLE_RATE)
            else:
                src = self._ring_buf[self._ring_head : self._ring_head + need]
                pos = self._resample_phase + np.arange(frames, dtype=np.float64) * step
                i0 = np.floor(pos).astype(np.int32)
                frac = (pos - i0).astype(np.float32)[:, np.newaxis]
                out = src[i0] * (1.0 - frac) + src[i0 + 1] * frac
                next_phase = self._resample_phase + frames * step
                int_adv = int(math.floor(next_phase))
                self._ring_head += int_adv
                self._ring_head_leader_ms += int_adv * (1000.0 / SAMPLE_RATE)
                self._resample_phase = next_phase - int_adv

            if self._ring_head >= self._ring_tail:
                self._ring_head = 0
                self._ring_tail = 0

            return out

    def render_pcm_i16(self, frames: int, hw_sr: int = SAMPLE_RATE, now_local_ms: Optional[float] = None) -> bytes:
        """Render `frames` stereo PCM16 LE samples at `hw_sr` Hz."""
        if frames <= 0:
            return b""
        out_f32 = self.render_float32(frames, hw_sr, now_local_ms)
        if not np.any(out_f32):
            return b"\x00" * (frames * BYTES_PER_STEREO_SAMPLE)
        out_i16 = np.rint(np.clip(out_f32, -1.0, 1.0) * np.float32(32767.0)).astype("<i2")
        return out_i16.tobytes()

    def pull_frame(self, now_local_ms: Optional[float] = None) -> bytes:
        """Render the next 20ms (960 stereo frames @ 48kHz) PCM16 frame."""
        now_val = now_ms_float() if now_local_ms is None else float(now_local_ms)
        return self.render_pcm_i16(FRAME_SAMPLES, SAMPLE_RATE, now_val)

    def get_stats(self) -> Dict[str, Any]:
        with self._queue_lock:
            rx = self._rx_packets
            played = self._played_frames
            dropped = self._dropped_late
            silence = self._silence_frames
            plc = self._plc_frames
            qdepth = len(self._heap)
        rms_l, rms_r = self.dsp.last_rms
        with self._state_lock:
            playing = self._playing
        if not playing:
            rms_l, rms_r = 0.0, 0.0
        return {
            "rx_packets": rx,
            "played_frames": played,
            "dropped_late": dropped,
            "silence_frames": silence,
            "plc_frames": plc,
            "queue_depth": qdepth,
            "pll_rate": round(float(self._pll_rate), 6),
            "sync_error_ms": round(float(self._err_ema_ms), 2),
            "hw_samplerate": int(self._hw_samplerate),
            "rms_l": round(float(rms_l), 4),
            "rms_r": round(float(rms_r), 4),
            "stream_active": bool(self._running and (self._virtual_sink is not None or self._stream is not None)),
            "stream_error": self._stream_error,
        }


class AudioSourceReader:
    """Continuous 48kHz stereo PCM16 frame generator supporting built-in test groove and audio files.

    File playback supports WAV (stdlib `wave` for PCM16 with zero extra RAM) as well as
    MP3/FLAC/OGG/24-bit WAV (lazy-loaded `soundfile`), automatically duplicating mono to stereo,
    resampling to 48,000 Hz via `scipy.signal.resample_poly` when needed, and looping seamlessly.
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._mode: str = "test_tone"  # "test_tone" | "file" | "custom"
        self._custom_generator: Optional[Callable[[int], bytes]] = None

        # Test tone phase sample index (monotonically increasing for click-free continuity)
        self._sample_index: int = 0

        # File playback state
        self._file_path: Optional[str] = None
        self._file_name: Optional[str] = None
        self._backend: Optional[str] = None  # "wave" | "soundfile"
        self._wave_handle: Optional[wave.Wave_read] = None
        self._sf_handle: Any = None
        self._src_rate: int = SAMPLE_RATE
        self._src_channels: int = CHANNELS
        self._total_src_frames: int = 0
        self._src_pos_frames: int = 0
        self._resample_up: int = 1
        self._resample_down: int = 1
        self._pcm_buf = bytearray()
        self._prev_tail: Optional[np.ndarray] = None  # For seamless chunked resampling

    def set_test_tone(self) -> None:
        with self._lock:
            self._close_file_locked()
            self._mode = "test_tone"
            self._custom_generator = None
            self._pcm_buf.clear()

    def set_custom_generator(self, fn: Callable[[int], bytes], label: str = "custom") -> None:
        """Install a custom generator `fn(sample_index) -> PCM16 bytes` (useful for tests)."""
        with self._lock:
            self._close_file_locked()
            self._mode = "custom"
            self._custom_generator = fn
            self._file_name = label
            self._sample_index = 0
            self._pcm_buf.clear()

    def set_file(self, path: str) -> Dict[str, Any]:
        """Open a local WAV/MP3/FLAC/OGG file for seamless 48kHz stereo looped playback."""
        abs_path = os.path.abspath(path)
        if not os.path.isfile(abs_path):
            raise FileNotFoundError(f"Audio file not found: {abs_path}")

        backend: str
        wave_handle: Optional[wave.Wave_read] = None
        sf_handle: Any = None
        src_rate: int
        src_channels: int
        total_frames: int

        ext = os.path.splitext(abs_path)[1].lower()
        opened_with_wave = False
        if ext == ".wav":
            try:
                wf = wave.open(abs_path, "rb")
                if wf.getcomptype() == "NONE" and wf.getsampwidth() == 2 and wf.getnframes() > 0:
                    wave_handle = wf
                    backend = "wave"
                    src_rate = int(wf.getframerate())
                    src_channels = int(wf.getnchannels())
                    total_frames = int(wf.getnframes())
                    opened_with_wave = True
                else:
                    wf.close()
            except Exception:
                pass

        if not opened_with_wave:
            import soundfile as sf

            sf_handle = sf.SoundFile(abs_path, mode="r")
            if len(sf_handle) <= 0:
                sf_handle.close()
                raise ValueError(f"Audio file is empty: {abs_path}")
            backend = "soundfile"
            src_rate = int(sf_handle.samplerate)
            src_channels = int(sf_handle.channels)
            total_frames = int(len(sf_handle))

        g = math.gcd(SAMPLE_RATE, src_rate)
        up = SAMPLE_RATE // g
        down = src_rate // g

        with self._lock:
            self._close_file_locked()
            self._mode = "file"
            self._custom_generator = None
            self._file_path = abs_path
            self._file_name = os.path.basename(abs_path)
            self._backend = backend
            self._wave_handle = wave_handle
            self._sf_handle = sf_handle
            self._src_rate = src_rate
            self._src_channels = src_channels
            self._total_src_frames = total_frames
            self._src_pos_frames = 0
            self._resample_up = up
            self._resample_down = down
            self._pcm_buf.clear()
            self._prev_tail = None

        return self.get_info()

    def close(self) -> None:
        with self._lock:
            self._close_file_locked()

    def _close_file_locked(self) -> None:
        if self._wave_handle is not None:
            try:
                self._wave_handle.close()
            except Exception:
                pass
            self._wave_handle = None
        if self._sf_handle is not None:
            try:
                self._sf_handle.close()
            except Exception:
                pass
            self._sf_handle = None
        self._file_path = None
        self._file_name = None
        self._backend = None
        self._src_rate = SAMPLE_RATE
        self._src_channels = CHANNELS
        self._total_src_frames = 0
        self._src_pos_frames = 0
        self._resample_up = 1
        self._resample_down = 1
        self._pcm_buf.clear()
        self._prev_tail = None

    def get_info(self) -> Dict[str, Any]:
        with self._lock:
            duration = (self._total_src_frames / self._src_rate) if self._src_rate > 0 and self._total_src_frames > 0 else 0.0
            position = (self._src_pos_frames / self._src_rate) if self._src_rate > 0 and self._total_src_frames > 0 else 0.0
            return {
                "type": self._mode,
                "file_path": self._file_path,
                "file_name": self._file_name or ("Built-in Musical Test Groove" if self._mode == "test_tone" else self._mode),
                "sample_rate": self._src_rate,
                "channels": self._src_channels,
                "duration_sec": round(duration, 2),
                "position_sec": round(position, 2),
            }

    def read_frame(self, samples: int = FRAME_SAMPLES) -> bytes:
        """Return the next `samples` stereo frames @ 48kHz PCM16 (`samples * 4` bytes)."""
        n_samples = max(1, int(samples))
        need_bytes = n_samples * BYTES_PER_STEREO_SAMPLE
        with self._lock:
            if self._mode == "custom" and self._custom_generator is not None:
                while len(self._pcm_buf) < need_bytes:
                    chunk = self._custom_generator(self._sample_index)
                    if not chunk:
                        self._pcm_buf.extend(b"\x00" * need_bytes)
                        break
                    self._sample_index += len(chunk) // BYTES_PER_STEREO_SAMPLE
                    self._pcm_buf.extend(chunk)
                data = bytes(self._pcm_buf[:need_bytes])
                del self._pcm_buf[:need_bytes]
                return data
            if self._mode == "file" and (self._wave_handle is not None or self._sf_handle is not None):
                try:
                    return self._read_file_frame_locked(n_samples)
                except Exception as exc:
                    logger.warning("File read failed, falling back to test tone: %s", exc)
                    self._close_file_locked()
                    self._mode = "test_tone"
            return self._generate_test_tone_locked(n_samples)

    def _generate_test_tone_locked(self, n_samples: int = FRAME_SAMPLES) -> bytes:
        """Warm 62/125Hz sub-bass pulse + 440/880Hz stereo mids + 4kHz L/R panning shimmer."""
        idx = self._sample_index
        self._sample_index += n_samples
        t = (idx + np.arange(n_samples, dtype=np.float64)) / float(SAMPLE_RATE)
        two_pi = 2.0 * math.pi

        # 120 BPM warm bass pulse envelope (2 Hz)
        bass_env = 0.50 + 0.50 * (0.5 - 0.5 * np.cos(two_pi * 2.0 * t))
        sub_bass = (0.30 * np.sin(two_pi * 62.0 * t) + 0.16 * np.sin(two_pi * 125.0 * t)) * bass_env

        # Warm stereo mid harmonics (440 Hz & 880 Hz with gentle L/R stereo contrast)
        mid_env = 0.65 + 0.35 * np.sin(two_pi * 0.5 * t)
        mid_l = (0.14 * np.sin(two_pi * 440.0 * t) + 0.08 * np.sin(two_pi * 659.25 * t) + 0.06 * np.sin(two_pi * 880.0 * t)) * mid_env
        mid_r = (0.14 * np.sin(two_pi * 440.0 * t + 0.35) + 0.08 * np.sin(two_pi * 554.37 * t) + 0.06 * np.sin(two_pi * 880.0 * t + 0.7)) * mid_env

        # 4 kHz stereo shimmer smoothly panning L <-> R every 4 seconds (0.25 Hz)
        pan_angle = (0.5 + 0.5 * np.sin(two_pi * 0.25 * t)) * (math.pi * 0.5)
        shimmer = 0.07 * np.sin(two_pi * 4000.0 * t) * (0.6 + 0.4 * np.sin(two_pi * 4.0 * t))
        shim_l = shimmer * np.cos(pan_angle)
        shim_r = shimmer * np.sin(pan_angle)

        left = sub_bass + mid_l + shim_l
        right = sub_bass + mid_r + shim_r

        stereo = np.empty((n_samples, 2), dtype=np.float64)
        stereo[:, 0] = left
        stereo[:, 1] = right
        pcm = np.rint(np.clip(stereo, -1.0, 1.0) * 32767.0).astype("<i2")
        return pcm.tobytes()

    def _read_raw_stereo_float_locked(self, n_frames: int) -> np.ndarray:
        """Read `n_frames` stereo float32 samples from the open file, looping seamlessly at EOF."""
        chunks: List[np.ndarray] = []
        remaining = n_frames

        while remaining > 0:
            if self._backend == "wave" and self._wave_handle is not None:
                raw = self._wave_handle.readframes(remaining)
                if not raw:
                    self._wave_handle.rewind()
                    self._src_pos_frames = 0
                    raw = self._wave_handle.readframes(remaining)
                    if not raw:
                        break
                arr = np.frombuffer(raw, dtype="<i2")
                got = arr.size // self._src_channels
                if got == 0:
                    self._wave_handle.rewind()
                    self._src_pos_frames = 0
                    continue
                arr = arr[: got * self._src_channels].reshape(got, self._src_channels).astype(np.float32) * np.float32(1.0 / 32768.0)
                self._src_pos_frames = self._wave_handle.tell()
            elif self._backend == "soundfile" and self._sf_handle is not None:
                arr = self._sf_handle.read(remaining, dtype="float32", always_2d=True)
                got = arr.shape[0]
                if got == 0:
                    self._sf_handle.seek(0)
                    self._src_pos_frames = 0
                    arr = self._sf_handle.read(remaining, dtype="float32", always_2d=True)
                    got = arr.shape[0]
                    if got == 0:
                        break
                self._src_pos_frames = int(self._sf_handle.tell())
            else:
                break

            if arr.shape[1] == 1:
                stereo = np.repeat(arr, 2, axis=1)
            elif arr.shape[1] == 2:
                stereo = arr
            else:
                stereo = arr[:, :2]

            chunks.append(stereo)
            remaining -= got
            if got < remaining and self._total_src_frames > 0 and self._src_pos_frames >= self._total_src_frames:
                if self._backend == "wave" and self._wave_handle is not None:
                    self._wave_handle.rewind()
                elif self._backend == "soundfile" and self._sf_handle is not None:
                    self._sf_handle.seek(0)
                self._src_pos_frames = 0

        if not chunks:
            return np.zeros((n_frames, 2), dtype=np.float32)
        out = chunks[0] if len(chunks) == 1 else np.vstack(chunks)
        if out.shape[0] < n_frames:
            pad = np.zeros((n_frames - out.shape[0], 2), dtype=np.float32)
            out = np.vstack((out, pad))
        return out

    def _read_file_frame_locked(self, n_samples: int = FRAME_SAMPLES) -> bytes:
        need_bytes = n_samples * BYTES_PER_STEREO_SAMPLE
        while len(self._pcm_buf) < need_bytes:
            if self._src_rate == SAMPLE_RATE:
                # Direct 48kHz read in 100ms chunks (4800 frames) for efficiency
                block = self._read_raw_stereo_float_locked(FRAME_SAMPLES * 5)
                pcm = np.rint(np.clip(block, -1.0, 1.0) * 32767.0).astype("<i2")
                self._pcm_buf.extend(pcm.tobytes())
            else:
                # Lazy import scipy.signal.resample_poly only when resampling is actually needed
                from scipy.signal import resample_poly

                # Choose an exact multiple of `down` around ~0.25s so output frames align cleanly
                mult = max(1, int(round((self._src_rate * 0.25) / self._resample_down)))
                in_frames = mult * self._resample_down
                block = self._read_raw_stereo_float_locked(in_frames)

                # Prepend a small overlap from previous block to avoid polyphase edge transients
                pad_in = min(64, self._resample_down)
                if self._prev_tail is not None and self._prev_tail.shape[0] == pad_in:
                    ext = np.vstack((self._prev_tail, block))
                    resampled_ext = resample_poly(ext, self._resample_up, self._resample_down, axis=0, padtype="line")
                    skip_out = int(round(pad_in * self._resample_up / self._resample_down))
                    expected_out = mult * self._resample_up
                    resampled = resampled_ext[skip_out : skip_out + expected_out]
                else:
                    resampled = resample_poly(block, self._resample_up, self._resample_down, axis=0, padtype="line")

                self._prev_tail = block[-pad_in:].copy() if block.shape[0] >= pad_in else None
                pcm = np.rint(np.clip(resampled, -1.0, 1.0) * 32767.0).astype("<i2")
                self._pcm_buf.extend(pcm.tobytes())

        frame = bytes(self._pcm_buf[:need_bytes])
        del self._pcm_buf[:need_bytes]
        return frame

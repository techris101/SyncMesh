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
    CHANNELS,
    FRAME_BYTES,
    FRAME_MS,
    FRAME_SAMPLES,
    SAMPLE_RATE,
    DspConfig,
    clamp,
    now_ms,
    now_ms_float,
)

logger = logging.getLogger("syncmesh.audio_io")

_SILENCE_FRAME = b"\x00" * FRAME_BYTES
_MAX_QUEUE_FRAMES = 120  # 2.4 seconds safety ceiling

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
    """Jitter-buffered, clock-synchronized 48kHz stereo PCM16 player with real-time Float32 DSP.

    Supports both hardware playback via PortAudio (`sounddevice.RawOutputStream`) and headless
    virtual sink playback (`virtual_sink(pcm_bytes, local_ms)`) using the exact same jitter buffer
    and DSP chain for deterministic automated testing.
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

        self._state_lock = threading.Lock()
        self._queue_lock = threading.Lock()
        self._stream_op_lock = threading.Lock()

        self._delay_ms: float = clamp(float(delay_ms), -300.0, 300.0)
        self._clock_offset_ms: float = 0.0
        self._playing: bool = bool(playing)
        self._in_stream: bool = False

        # Min-heap of (play_at_leader_ms, seq, pcm_bytes)
        self._heap: List[Tuple[int, int, bytes]] = []

        # Telemetry counters
        self._rx_packets: int = 0
        self._played_frames: int = 0
        self._dropped_late: int = 0
        self._silence_frames: int = 0

        # Output transport state
        self._running: bool = False
        self._stream: Any = None
        self._stream_error: Optional[str] = None
        self._hw_samplerate: int = SAMPLE_RATE
        self._hw_blocksize: int = FRAME_SAMPLES
        self._resample_prev: Optional[np.ndarray] = None
        self._resample_i0: Optional[np.ndarray] = None
        self._resample_i1: Optional[np.ndarray] = None
        self._resample_frac: Optional[np.ndarray] = None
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

        self.flush()

    def _configure_output_resampler_locked(self, hw_sr: int, hw_blocksize: int) -> None:
        self._hw_samplerate = int(hw_sr)
        self._hw_blocksize = int(hw_blocksize)
        self._resample_prev = np.zeros((1, CHANNELS), dtype=np.float32)
        if self._hw_samplerate == SAMPLE_RATE and self._hw_blocksize == FRAME_SAMPLES:
            self._resample_i0 = None
            self._resample_i1 = None
            self._resample_frac = None
        else:
            # Map output indices [0..hw_blocksize-1] onto padded [prev_last, cur_0..cur_959]
            # where index 1.0 corresponds to cur_0 and index 960.0 corresponds to cur_959.
            pos = 1.0 + np.arange(self._hw_blocksize, dtype=np.float64) * (
                float(FRAME_SAMPLES) / float(self._hw_blocksize)
            )
            pos = np.clip(pos, 0.0, float(FRAME_SAMPLES))
            i0 = np.floor(pos).astype(np.int32)
            i1 = np.minimum(i0 + 1, FRAME_SAMPLES)
            frac = (pos - i0).astype(np.float32)[:, np.newaxis]
            self._resample_i0 = i0
            self._resample_i1 = i1
            self._resample_frac = frac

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

        # 1. Preferred: selected device at 48kHz (zero resampling)
        candidates.append((dev_id, SAMPLE_RATE))
        # 2. Selected device at its native default_samplerate (e.g. 44100 Hz for BT WASAPI speakers)
        if def_sr is not None and def_sr > 0 and def_sr != SAMPLE_RATE:
            candidates.append((dev_id, def_sr))
        if (dev_id, 44100) not in candidates:
            candidates.append((dev_id, 44100))
        # 3. Fallback to system default device if selected device failed completely
        if dev_id is not None:
            candidates.append((None, SAMPLE_RATE))
            candidates.append((None, 44100))

        last_exc: Optional[Exception] = None
        for cand_dev, cand_sr in candidates:
            blocksize = max(64, int(round(cand_sr * FRAME_MS / 1000.0)))
            try:
                self._configure_output_resampler_locked(cand_sr, blocksize)
                stream = sd.RawOutputStream(
                    samplerate=cand_sr,
                    channels=CHANNELS,
                    dtype="int16",
                    blocksize=blocksize,
                    device=cand_dev,
                    latency="low",
                    callback=self._audio_callback,
                )
                stream.start()
                self._stream = stream
                self._stream_error = None
                with _STREAM_LOCK:
                    _ACTIVE_HW_STREAMS += 1
                if cand_sr != SAMPLE_RATE or cand_dev != dev_id:
                    logger.info(
                        "Opened audio output device=%s at %d Hz (blocksize=%d; live 48kHz->%dHz resample active)",
                        cand_dev,
                        cand_sr,
                        blocksize,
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
        pcm = self.pull_frame(now_ms_float())
        out_len = len(outdata)
        if self._resample_i0 is not None and self._resample_i1 is not None and self._resample_frac is not None:
            cur = np.frombuffer(pcm, dtype="<i2").reshape(FRAME_SAMPLES, CHANNELS).astype(np.float32)
            prev = self._resample_prev if self._resample_prev is not None else np.zeros((1, CHANNELS), dtype=np.float32)
            padded = np.vstack((prev, cur))
            self._resample_prev = cur[-1:, :]
            i0 = self._resample_i0
            i1 = self._resample_i1
            frac = self._resample_frac
            if frames == self._hw_blocksize:
                interp = padded[i0] * (1.0 - frac) + padded[i1] * frac
            else:
                pos = 1.0 + np.arange(frames, dtype=np.float64) * (float(FRAME_SAMPLES) / float(max(1, frames)))
                pos = np.clip(pos, 0.0, float(FRAME_SAMPLES))
                fi0 = np.floor(pos).astype(np.int32)
                fi1 = np.minimum(fi0 + 1, FRAME_SAMPLES)
                ffrac = (pos - fi0).astype(np.float32)[:, np.newaxis]
                interp = padded[fi0] * (1.0 - ffrac) + padded[fi1] * ffrac
            pcm = np.rint(np.clip(interp, -32768.0, 32767.0)).astype("<i2").tobytes()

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
            with self._queue_lock:
                self._in_stream = False

    def flush(self) -> None:
        with self._queue_lock:
            self._heap.clear()
            self._in_stream = False

    def set_device(self, device_id: Optional[int]) -> None:
        with self._stream_op_lock:
            self._device_id = device_id
            if self._running and self._virtual_sink is None:
                self._open_hw_stream_locked()

    def enqueue_frame(self, seq: int, play_at_leader_ms: int, pcm_bytes: bytes) -> None:
        """Push an incoming timestamped 20ms stereo PCM16 frame into the jitter buffer."""
        if len(pcm_bytes) != FRAME_BYTES:
            if len(pcm_bytes) < FRAME_BYTES:
                pcm_bytes = pcm_bytes + b"\x00" * (FRAME_BYTES - len(pcm_bytes))
            else:
                pcm_bytes = pcm_bytes[:FRAME_BYTES]

        with self._state_lock:
            is_playing = self._playing

        with self._queue_lock:
            self._rx_packets += 1
            if not is_playing:
                return
            heapq.heappush(self._heap, (int(play_at_leader_ms), int(seq), pcm_bytes))
            while len(self._heap) > _MAX_QUEUE_FRAMES:
                heapq.heappop(self._heap)
                self._dropped_late += 1

    def pull_frame(self, now_local_ms: Optional[float] = None) -> bytes:
        """Pop the frame due at `now_local_ms`, run DSP, or return 20ms silence."""
        now_val = now_ms_float() if now_local_ms is None else float(now_local_ms)

        with self._state_lock:
            if not self._playing:
                return _SILENCE_FRAME
            offset_ms = self._clock_offset_ms
            delay_ms = self._delay_ms

        pcm_to_play: Optional[bytes] = None
        with self._queue_lock:
            # 1. Drop stale frames (>45ms past their scheduled local playback instant)
            while self._heap:
                play_at_leader_ms = self._heap[0][0]
                target_local_ms = play_at_leader_ms + offset_ms + delay_ms
                if target_local_ms < now_val - 45.0:
                    heapq.heappop(self._heap)
                    self._dropped_late += 1
                    self._in_stream = False
                else:
                    break

            # 2. Check whether next frame is due
            if not self._heap:
                self._silence_frames += 1
                self._in_stream = False
            else:
                play_at_leader_ms = self._heap[0][0]
                target_local_ms = play_at_leader_ms + offset_ms + delay_ms
                # On cold start (after silence), wait until within +8ms of target so steady-state
                # playback sits comfortably inside [-25ms, +20ms] without boundary chatter.
                early_threshold = 20.0 if self._in_stream else 8.0
                if target_local_ms > now_val + early_threshold:
                    self._silence_frames += 1
                    self._in_stream = False
                else:
                    _, _, pcm_to_play = heapq.heappop(self._heap)
                    self._played_frames += 1
                    self._in_stream = True

        if pcm_to_play is None:
            return _SILENCE_FRAME

        return self.dsp.process_pcm16(pcm_to_play)

    def get_stats(self) -> Dict[str, Any]:
        with self._queue_lock:
            rx = self._rx_packets
            played = self._played_frames
            dropped = self._dropped_late
            silence = self._silence_frames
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
            "queue_depth": qdepth,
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

    def set_custom_generator(self, fn: Callable[[int], bytes], label: str = "custom") -> None:
        """Install a custom generator `fn(sample_index) -> 3840 bytes PCM16` (useful for tests)."""
        with self._lock:
            self._close_file_locked()
            self._mode = "custom"
            self._custom_generator = fn
            self._file_name = label
            self._sample_index = 0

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

    def read_frame(self) -> bytes:
        """Return the next 3840 bytes (960 stereo frames @ 48kHz PCM16)."""
        with self._lock:
            if self._mode == "custom" and self._custom_generator is not None:
                data = self._custom_generator(self._sample_index)
                self._sample_index += FRAME_SAMPLES
                return data
            if self._mode == "file" and (self._wave_handle is not None or self._sf_handle is not None):
                try:
                    return self._read_file_frame_locked()
                except Exception as exc:
                    logger.warning("File read failed, falling back to test tone: %s", exc)
                    self._close_file_locked()
                    self._mode = "test_tone"
            return self._generate_test_tone_locked()

    def _generate_test_tone_locked(self) -> bytes:
        """Warm 62/125Hz sub-bass pulse + 440/880Hz stereo mids + 4kHz L/R panning shimmer."""
        idx = self._sample_index
        self._sample_index += FRAME_SAMPLES
        t = (idx + np.arange(FRAME_SAMPLES, dtype=np.float64)) / float(SAMPLE_RATE)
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

        stereo = np.empty((FRAME_SAMPLES, 2), dtype=np.float64)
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

    def _read_file_frame_locked(self) -> bytes:
        while len(self._pcm_buf) < FRAME_BYTES:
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

        frame = bytes(self._pcm_buf[:FRAME_BYTES])
        del self._pcm_buf[:FRAME_BYTES]
        return frame

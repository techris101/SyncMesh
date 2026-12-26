"""Real-time Float32 DSP Engine for SyncMesh (Windows PC).

Uses vectorized NumPy + C-backed scipy.signal.sosfilt with preserved zi filter state
across 20ms frame boundaries and 1-frame raised-cosine crossfades on parameter updates
for guaranteed click-free, pop-free live DSP switching.
"""
from __future__ import annotations

import glob
import importlib.util
import math
import os
import sys
import threading
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Optional, Tuple

import numpy as np

from .protocol import EQ_BANDS_HZ, EQ_Q, FRAME_SAMPLES, SAMPLE_RATE, TX_FRAME_SAMPLES, DspConfig


def _load_fast_sosfilt() -> Optional[Callable[..., Any]]:
    """Load SciPy's compiled C `_sosfilt` extension directly without importing all of `scipy.signal`.

    Saves ~58 MB of Windows Working Set RAM while remaining bit-exact with `scipy.signal.sosfilt`.
    """
    try:
        for base in sys.path:
            if not base:
                continue
            sig_dir = os.path.join(base, "scipy", "signal")
            if not os.path.isdir(sig_dir):
                continue
            for pattern in ("_sosfilt*.pyd", "_sosfilt*.so"):
                hits = glob.glob(os.path.join(sig_dir, pattern))
                if hits:
                    spec = importlib.util.spec_from_file_location("_sosfilt", hits[0])
                    if spec is not None and spec.loader is not None:
                        mod = importlib.util.module_from_spec(spec)
                        spec.loader.exec_module(mod)
                        fn = getattr(mod, "_sosfilt", None)
                        if callable(fn):
                            return fn
    except Exception:
        pass
    return None


_FAST_SOSFILT = _load_fast_sosfilt()

_BUTTERWORTH_Q = 1.0 / math.sqrt(2.0)
_LIMITER_THRESHOLD = 0.8
_LIMITER_HEADROOM = 1.0 - _LIMITER_THRESHOLD

def _build_curves(n: int) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    fade_in = (0.5 * (1.0 - np.cos(np.linspace(0.0, math.pi, n, dtype=np.float32))))[:, np.newaxis]
    fade_out = (1.0 - fade_in).astype(np.float32)
    linear_ramp = np.linspace(0.0, 1.0, n, dtype=np.float32)[:, np.newaxis]
    return fade_in, fade_out, linear_ramp


# Precomputed raised-cosine crossfade & volume ramp curves for 5ms (240) and 20ms (960) frames
_CURVES_BY_N: Dict[int, Tuple[np.ndarray, np.ndarray, np.ndarray]] = {
    TX_FRAME_SAMPLES: _build_curves(TX_FRAME_SAMPLES),
    FRAME_SAMPLES: _build_curves(FRAME_SAMPLES),
}
_FADE_IN, _FADE_OUT, _LINEAR_RAMP = _CURVES_BY_N[FRAME_SAMPLES]


def _rbj_highpass(fc: float, fs: float = SAMPLE_RATE) -> np.ndarray:
    f0 = max(10.0, min(float(fc), 0.45 * fs))
    w0 = 2.0 * math.pi * f0 / fs
    c = math.cos(w0)
    s = math.sin(w0)
    alpha = s / (2.0 * _BUTTERWORTH_Q)

    b0 = (1.0 + c) * 0.5
    b1 = -(1.0 + c)
    b2 = (1.0 + c) * 0.5
    a0 = 1.0 + alpha
    a1 = -2.0 * c
    a2 = 1.0 - alpha
    return np.array([b0 / a0, b1 / a0, b2 / a0, 1.0, a1 / a0, a2 / a0], dtype=np.float64)


def _rbj_lowpass(fc: float, fs: float = SAMPLE_RATE) -> np.ndarray:
    f0 = max(10.0, min(float(fc), 0.45 * fs))
    w0 = 2.0 * math.pi * f0 / fs
    c = math.cos(w0)
    s = math.sin(w0)
    alpha = s / (2.0 * _BUTTERWORTH_Q)

    b0 = (1.0 - c) * 0.5
    b1 = 1.0 - c
    b2 = (1.0 - c) * 0.5
    a0 = 1.0 + alpha
    a1 = -2.0 * c
    a2 = 1.0 - alpha
    return np.array([b0 / a0, b1 / a0, b2 / a0, 1.0, a1 / a0, a2 / a0], dtype=np.float64)


def _rbj_peaking(fc: float, gain_db: float, q: float = EQ_Q, fs: float = SAMPLE_RATE) -> np.ndarray:
    f0 = max(10.0, min(float(fc), 0.45 * fs))
    w0 = 2.0 * math.pi * f0 / fs
    c = math.cos(w0)
    s = math.sin(w0)
    a_amp = 10.0 ** (float(gain_db) / 40.0)
    alpha = s / (2.0 * q)

    b0 = 1.0 + alpha * a_amp
    b1 = -2.0 * c
    b2 = 1.0 - alpha * a_amp
    a0 = 1.0 + alpha / a_amp
    a1 = -2.0 * c
    a2 = 1.0 - alpha / a_amp
    return np.array([b0 / a0, b1 / a0, b2 / a0, 1.0, a1 / a0, a2 / a0], dtype=np.float64)


def build_sos_matrix(config: DspConfig, fs: float = SAMPLE_RATE) -> Optional[np.ndarray]:
    """Build cascaded Second-Order Sections (SOS) matrix for HPF + LPF + 10-band RBJ EQ."""
    sections: List[np.ndarray] = []
    if config.hp_hz > 0.0:
        sections.append(_rbj_highpass(config.hp_hz, fs))
    if config.lp_hz > 0.0:
        sections.append(_rbj_lowpass(config.lp_hz, fs))
    for fc, gain_db in zip(EQ_BANDS_HZ, config.eq_gains_db):
        if abs(gain_db) >= 0.01:
            sections.append(_rbj_peaking(fc, gain_db, EQ_Q, fs))
    if not sections:
        return None
    return np.vstack(sections)


def _apply_routing_and_phase(audio: np.ndarray, config: DspConfig) -> np.ndarray:
    """Apply Stage 1 (Channel Routing & Spatial Width) and Stage 2 (Phase Alignment).

    audio shape: (N, 2) float32/float64. Returns new array of shape (N, 2).
    """
    mode = config.channel_mode
    left = audio[:, 0]
    right = audio[:, 1]

    if mode == "STEREO":
        out = audio.copy()
    elif mode == "LEFT_ONLY":
        out = np.column_stack((left, left))
    elif mode == "RIGHT_ONLY":
        out = np.column_stack((right, right))
    elif mode == "MONO_SUM":
        mono = (left + right) * 0.5
        out = np.column_stack((mono, mono))
    elif mode == "WIDE_360":
        mid = (left + right) * 0.5
        side = (left - right) * (0.5 * config.stereo_width)
        out = np.column_stack((mid + side, mid - side))
    else:
        out = audio.copy()

    if config.invert_phase:
        np.negative(out, out=out)
    return out


def _apply_soft_limiter(audio: np.ndarray, enabled: bool) -> np.ndarray:
    """Apply Stage 5: C1-smooth tanh soft-clip limiter (threshold 0.8, ceiling 1.0)."""
    if not enabled:
        return np.clip(audio, -1.0, 1.0)
    abs_x = np.abs(audio)
    over = abs_x > _LIMITER_THRESHOLD
    if not np.any(over):
        return audio
    out = audio.copy()
    excess = (abs_x[over] - _LIMITER_THRESHOLD) / _LIMITER_HEADROOM
    compressed = _LIMITER_THRESHOLD + _LIMITER_HEADROOM * np.tanh(excess)
    out[over] = np.copysign(compressed, audio[over])
    return out


@dataclass
class _FilterChain:
    config: DspConfig
    sos: Optional[np.ndarray]
    zi: Optional[np.ndarray]

    @classmethod
    def create(cls, config: DspConfig, fs: float = SAMPLE_RATE) -> "_FilterChain":
        sos = build_sos_matrix(config, fs)
        if sos is not None:
            sos = np.ascontiguousarray(sos, dtype=np.float64)
            if _FAST_SOSFILT is not None:
                # Direct C `_sosfilt` expects zi shape (n_channels, n_sections, 2)
                zi = np.zeros((2, sos.shape[0], 2), dtype=np.float64)
            else:
                # Fallback `scipy.signal.sosfilt` with axis=0 expects (n_sections, 2, n_channels)
                zi = np.zeros((sos.shape[0], 2, 2), dtype=np.float64)
        else:
            zi = None
        return cls(config=config, sos=sos, zi=zi)

    def process(self, stereo_f32: np.ndarray) -> np.ndarray:
        routed = _apply_routing_and_phase(stereo_f32, self.config)
        if self.sos is None:
            return routed.astype(np.float32, copy=False)
        # Run C-backed sosfilt in float64 precision for low-frequency biquad accuracy (31Hz/40Hz)
        if _FAST_SOSFILT is not None:
            x = np.ascontiguousarray(routed.T, dtype=np.float64)
            _FAST_SOSFILT(self.sos, x, self.zi)
            return x.T.astype(np.float32, copy=False)
        from scipy.signal import sosfilt

        y, self.zi = sosfilt(self.sos, routed.astype(np.float64, copy=False), axis=0, zi=self.zi)
        return y.astype(np.float32, copy=False)


class SyncMeshDsp:
    """Thread-safe real-time Float32 DSP processor for 48kHz stereo 20ms frames."""

    def __init__(
        self,
        config: Optional[DspConfig] = None,
        volume: float = 1.0,
        sample_rate: int = SAMPLE_RATE,
    ) -> None:
        self._lock = threading.Lock()
        self._fs = sample_rate
        cfg = (config or DspConfig()).normalized()
        self._active = _FilterChain.create(cfg, self._fs)
        self._pending_config: Optional[DspConfig] = None
        self._current_volume: float = max(0.0, min(1.0, float(volume)))
        self._target_volume: float = self._current_volume
        self._last_rms: Tuple[float, float] = (0.0, 0.0)

    @property
    def config(self) -> DspConfig:
        with self._lock:
            return self._pending_config or self._active.config

    @property
    def volume(self) -> float:
        with self._lock:
            return self._target_volume

    @property
    def last_rms(self) -> Tuple[float, float]:
        return self._last_rms

    def set_dsp(self, config: DspConfig) -> None:
        norm = config.normalized()
        with self._lock:
            current = self._pending_config or self._active.config
            if norm != current:
                self._pending_config = norm

    def set_volume(self, volume: float) -> None:
        v = max(0.0, min(1.0, float(volume)))
        with self._lock:
            self._target_volume = v

    def reset_state(self) -> None:
        """Reset biquad filter memory (e.g., on playback stop/flush)."""
        with self._lock:
            cfg = self._pending_config or self._active.config
            self._active = _FilterChain.create(cfg, self._fs)
            self._pending_config = None
            self._last_rms = (0.0, 0.0)

    def process_float32(self, stereo_f32: np.ndarray) -> np.ndarray:
        """Process shape (N, 2) float32 array in [-1.0, 1.0] -> shape (N, 2) float32."""
        with self._lock:
            pending = self._pending_config
            self._pending_config = None
            target_vol = self._target_volume

        n = stereo_f32.shape[0]
        if n == 0:
            return stereo_f32
        curves = _CURVES_BY_N.get(n)
        if pending is not None:
            new_chain = _FilterChain.create(pending, self._fs)
            y_old = self._active.process(stereo_f32)
            y_new = new_chain.process(stereo_f32)
            if curves is not None:
                fade_in, fade_out, _ = curves
                y = y_old * fade_out + y_new * fade_in
            else:
                fade_in = (0.5 * (1.0 - np.cos(np.linspace(0.0, math.pi, n, dtype=np.float32))))[:, np.newaxis]
                y = y_old * (1.0 - fade_in) + y_new * fade_in
            self._active = new_chain
        else:
            y = self._active.process(stereo_f32)

        # Stage 4: Smooth volume ramp across the frame
        prev_vol = self._current_volume
        if abs(target_vol - prev_vol) > 1e-5:
            if curves is not None:
                gain = prev_vol + (target_vol - prev_vol) * curves[2]
            else:
                gain = np.linspace(prev_vol, target_vol, n, dtype=np.float32)[:, np.newaxis]
            y = y * gain
            self._current_volume = target_vol
        elif target_vol != 1.0:
            y = y * np.float32(target_vol)

        # Stage 5: Soft-clip limiter
        y = _apply_soft_limiter(y, self._active.config.limiter)

        # Lightweight RMS metering for UI
        rms_l = float(np.sqrt(np.mean(y[:, 0] * y[:, 0])))
        rms_r = float(np.sqrt(np.mean(y[:, 1] * y[:, 1])))
        self._last_rms = (rms_l, rms_r)
        return y

    def process_pcm16(self, pcm_bytes: bytes) -> bytes:
        """Convert PCM16 stereo bytes -> Float32 -> DSP chain -> PCM16 stereo bytes."""
        samples = np.frombuffer(pcm_bytes, dtype="<i2").reshape(-1, 2)
        f32 = samples.astype(np.float32) * np.float32(1.0 / 32768.0)
        out_f32 = self.process_float32(f32)
        out_i16 = np.rint(np.clip(out_f32, -1.0, 1.0) * np.float32(32767.0)).astype("<i2")
        return out_i16.tobytes()

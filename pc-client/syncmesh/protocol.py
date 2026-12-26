"""SyncMesh shared wire protocol constants, packet codecs, DSP schema, and room presets."""
from __future__ import annotations

import json
import struct
import time
from dataclasses import asdict, dataclass, field
from typing import Any, Dict, List, Optional, Tuple

# Network Ports
DISCOVERY_PORT = 47470
CONTROL_PORT = 47471
AUDIO_PORT = 47472

# Audio Stream Constants
SAMPLE_RATE = 48000
CHANNELS = 2
BYTES_PER_STEREO_SAMPLE = CHANNELS * 2  # 4 bytes per stereo PCM16 sample
FRAME_MS = 20
FRAME_SAMPLES = 960  # Legacy 20ms @ 48kHz
FRAME_BYTES = FRAME_SAMPLES * BYTES_PER_STEREO_SAMPLE  # 3840 bytes PCM16 stereo
TX_FRAME_MS = 5
TX_FRAME_SAMPLES = 240  # Sub-MTU 5ms @ 48kHz
TX_FRAME_BYTES = TX_FRAME_SAMPLES * BYTES_PER_STEREO_SAMPLE  # 960 bytes PCM16 stereo
MIN_FRAME_SAMPLES = 60
MAX_FRAME_SAMPLES = 960
MIN_FRAME_BYTES = MIN_FRAME_SAMPLES * BYTES_PER_STEREO_SAMPLE  # 240 bytes
MAX_FRAME_BYTES = MAX_FRAME_SAMPLES * BYTES_PER_STEREO_SAMPLE  # 3840 bytes
LEAD_BUFFER_MS = 250

# Binary Packet Format: [4B magic "SM01"][4B seq uint32 BE][8B play_at_leader_ms int64 BE][N*4B PCM16 LE]
# Default TX is 5ms (240 samples = 960B payload -> 976B total < 1472B Wi-Fi MTU, zero IP fragmentation).
# Accepts any N in [60..960] samples (including legacy 20ms = 3856B packets).
PACKET_MAGIC = b"SM01"
HEADER_STRUCT = struct.Struct("!4sIq")
HEADER_SIZE = HEADER_STRUCT.size  # 16 bytes
PACKET_SIZE = HEADER_SIZE + FRAME_BYTES  # 3856 bytes (legacy 20ms)
TX_PACKET_SIZE = HEADER_SIZE + TX_FRAME_BYTES  # 976 bytes (sub-MTU 5ms)

# EQ Center Frequencies (Hz) and Q
EQ_BANDS_HZ: Tuple[int, ...] = (31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
EQ_Q: float = 1.41
VALID_CHANNEL_MODES: Tuple[str, ...] = (
    "STEREO",
    "LEFT_ONLY",
    "RIGHT_ONLY",
    "MONO_SUM",
    "WIDE_360",
)


def now_ms() -> int:
    """High-resolution monotonic timestamp in milliseconds (immune to wall-clock jumps).

    Uses `perf_counter_ns` so Windows achieves sub-millisecond precision instead of the
    15.625 ms `GetTickCount64` quantization of `time.monotonic_ns`.
    """
    return time.perf_counter_ns() // 1_000_000


def now_ms_float() -> float:
    """High-precision monotonic timestamp in milliseconds."""
    return time.perf_counter_ns() / 1_000_000.0


def clamp(val: float, lo: float, hi: float) -> float:
    return lo if val < lo else (hi if val > hi else val)


@dataclass
class DspConfig:
    channel_mode: str = "STEREO"
    stereo_width: float = 1.0
    invert_phase: bool = False
    eq_gains_db: List[float] = field(default_factory=lambda: [0.0] * 10)
    hp_hz: float = 0.0
    lp_hz: float = 0.0
    limiter: bool = True

    def normalized(self) -> "DspConfig":
        mode = str(self.channel_mode).upper()
        if mode not in VALID_CHANNEL_MODES:
            mode = "STEREO"
        gains = list(self.eq_gains_db) if self.eq_gains_db else [0.0] * 10
        if len(gains) < 10:
            gains.extend([0.0] * (10 - len(gains)))
        gains = [round(clamp(float(g), -12.0, 12.0), 2) for g in gains[:10]]

        hp = float(self.hp_hz)
        hp = 0.0 if hp <= 0.0 else round(clamp(hp, 15.0, 18000.0), 1)
        lp = float(self.lp_hz)
        lp = 0.0 if lp <= 0.0 else round(clamp(lp, 40.0, 20000.0), 1)

        return DspConfig(
            channel_mode=mode,
            stereo_width=round(clamp(float(self.stereo_width), 0.0, 2.0), 2),
            invert_phase=bool(self.invert_phase),
            eq_gains_db=gains,
            hp_hz=hp,
            lp_hz=lp,
            limiter=bool(self.limiter),
        )

    def to_message(self) -> Dict[str, Any]:
        c = self.normalized()
        return {
            "type": "SET_DSP",
            "channel_mode": c.channel_mode,
            "stereo_width": c.stereo_width,
            "invert_phase": c.invert_phase,
            "eq_gains_db": c.eq_gains_db,
            "hp_hz": c.hp_hz,
            "lp_hz": c.lp_hz,
            "limiter": c.limiter,
        }

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self.normalized())

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "DspConfig":
        return cls(
            channel_mode=data.get("channel_mode", "STEREO"),
            stereo_width=data.get("stereo_width", 1.0),
            invert_phase=data.get("invert_phase", False),
            eq_gains_db=data.get("eq_gains_db", [0.0] * 10),
            hp_hz=data.get("hp_hz", 0.0),
            lp_hz=data.get("lp_hz", 0.0),
            limiter=data.get("limiter", True),
        ).normalized()


def pack_audio_packet(seq: int, play_at_leader_ms: int, pcm_bytes: bytes) -> bytes:
    """Pack a 16-byte SM01 header + variable PCM16 stereo payload (N*4 bytes, N in [60..960])."""
    n_bytes = len(pcm_bytes)
    rem = n_bytes % BYTES_PER_STEREO_SAMPLE
    if rem != 0:
        pcm_bytes = pcm_bytes + b"\x00" * (BYTES_PER_STEREO_SAMPLE - rem)
        n_bytes = len(pcm_bytes)
    if n_bytes < MIN_FRAME_BYTES:
        pcm_bytes = pcm_bytes + b"\x00" * (MIN_FRAME_BYTES - n_bytes)
    elif n_bytes > MAX_FRAME_BYTES:
        pcm_bytes = pcm_bytes[:MAX_FRAME_BYTES]
    return HEADER_STRUCT.pack(PACKET_MAGIC, seq & 0xFFFFFFFF, int(play_at_leader_ms)) + pcm_bytes


def unpack_audio_packet(packet: bytes) -> Optional[Tuple[int, int, bytes]]:
    """Unpack an SM01 UDP packet into (seq, play_at_leader_ms, pcm_bytes) or None if invalid."""
    payload_len = len(packet) - HEADER_SIZE
    if payload_len < MIN_FRAME_BYTES or payload_len > MAX_FRAME_BYTES:
        return None
    if (payload_len % BYTES_PER_STEREO_SAMPLE) != 0:
        return None
    magic, seq, play_at_leader_ms = HEADER_STRUCT.unpack_from(packet, 0)
    if magic != PACKET_MAGIC:
        return None
    return seq, play_at_leader_ms, packet[HEADER_SIZE:]


def encode_json_line(msg: Dict[str, Any]) -> bytes:
    return (json.dumps(msg, separators=(",", ":")) + "\n").encode("utf-8")


def decode_json_line(line: bytes) -> Optional[Dict[str, Any]]:
    try:
        obj = json.loads(line.decode("utf-8").strip())
        return obj if isinstance(obj, dict) else None
    except (UnicodeDecodeError, json.JSONDecodeError):
        return None


def make_beacon(name: str, tcp_port: int = CONTROL_PORT, udp_port: int = AUDIO_PORT) -> bytes:
    return json.dumps(
        {
            "type": "BEACON",
            "name": name,
            "tcp_port": tcp_port,
            "udp_port": udp_port,
            "sample_rate": SAMPLE_RATE,
            "channels": CHANNELS,
        },
        separators=(",", ":"),
    ).encode("utf-8")


# Built-in Room Presets matching the SyncMesh hardware setup (NR-4017 + BoomBest)
def preset_2_1_nr4017_bar() -> DspConfig:
    """NR-4017 soundbar: WIDE_360, width 1.4, HP 130 Hz, +2 dB at 2k/4k/8k Hz."""
    return DspConfig(
        channel_mode="WIDE_360",
        stereo_width=1.4,
        invert_phase=False,
        # Bands: [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
        eq_gains_db=[0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 2.0, 2.0, 2.0, 0.0],
        hp_hz=130.0,
        lp_hz=0.0,
        limiter=True,
    )


def preset_2_1_boombest_woofer(lp_hz: float = 250.0) -> DspConfig:
    """BoomBest woofer: MONO_SUM, HP 40 Hz, LP 250 Hz (adjustable), +4 dB @ 62 Hz, +3 dB @ 125 Hz."""
    return DspConfig(
        channel_mode="MONO_SUM",
        stereo_width=1.0,
        invert_phase=False,
        # Bands: [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
        eq_gains_db=[0.0, 4.0, 3.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
        hp_hz=40.0,
        lp_hz=lp_hz,
        limiter=True,
    )


def preset_party_360() -> DspConfig:
    """360° Party Mode: WIDE_360 (1.5) with subtle bass & air lift."""
    return DspConfig(
        channel_mode="WIDE_360",
        stereo_width=1.5,
        invert_phase=False,
        eq_gains_db=[1.5, 2.5, 1.5, 0.0, 0.0, 0.0, 1.0, 1.5, 2.0, 2.5],
        hp_hz=0.0,
        lp_hz=0.0,
        limiter=True,
    )


def preset_flat() -> DspConfig:
    return DspConfig()

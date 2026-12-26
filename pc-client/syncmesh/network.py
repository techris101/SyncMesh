"""SyncMesh networking engine: UDP discovery, TCP control + NTP clock sync, UDP SM01 streaming."""
from __future__ import annotations

import collections
import json
import logging
import math
import os
import socket
import statistics
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Deque, Dict, List, Optional, Tuple

import numpy as np

from .audio_io import (
    AudioSourceReader,
    SyncAudioPlayer,
    acquire_high_res_timer,
    release_high_res_timer,
)
from .protocol import (
    AUDIO_PORT,
    CHANNELS,
    CONTROL_PORT,
    DISCOVERY_PORT,
    FRAME_MS,
    LEAD_BUFFER_MS,
    SAMPLE_RATE,
    TX_FRAME_MS,
    TX_FRAME_SAMPLES,
    DspConfig,
    clamp,
    decode_json_line,
    encode_json_line,
    make_beacon,
    now_ms,
    pack_audio_packet,
    preset_2_1_boombest_woofer,
    preset_2_1_nr4017_bar,
    preset_flat,
    preset_party_360,
    unpack_audio_packet,
)

logger = logging.getLogger("syncmesh.network")

_UDP_SOCK_BUF_BYTES = 262144  # 256 KB OS socket buffers for jitter-free UDP bursts
_DISCOVERY_TTL_SEC = 5.0
_CLOCK_WINDOW_SIZE = 10
_CLOCK_STARTUP_BURST = 5
_CLOCK_OUTLIER_THRESHOLD_MS = 25.0
_CLOCK_SLEW_ALPHA = 0.10
_CLOCK_MAX_STEP_MS = 1.5
_CLOCK_REANCHOR_DRIFT_MS = 200.0
_PING_BURST_COUNT = 5
_PING_BURST_INTERVAL_SEC = 0.06
_PING_STEADY_INTERVAL_SEC = 1.5


def get_local_ipv4_addresses() -> List[str]:
    """Return local non-loopback IPv4 addresses (primary outbound route first)."""
    ips: List[str] = []

    # 1. Detect primary outbound IPv4 via dummy UDP route lookup (no packet sent)
    for probe_ip in ("8.8.8.8", "10.255.255.255", "192.168.1.1"):
        sock = None
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.connect((probe_ip, 1))
            local_ip = sock.getsockname()[0]
            if local_ip and not local_ip.startswith("127.") and not local_ip.startswith("169.254."):
                if local_ip not in ips:
                    ips.append(local_ip)
                break
        except OSError:
            pass
        finally:
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass

    # 2. Gather any additional interface IPv4 addresses
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            addr = info[4][0]
            if addr and not addr.startswith("127.") and not addr.startswith("169.254."):
                if addr not in ips:
                    ips.append(addr)
    except OSError:
        pass

    return ips if ips else ["127.0.0.1"]


def get_broadcast_targets() -> List[str]:
    """Return 255.255.255.255 plus /24 subnet broadcasts for every active local IPv4."""
    targets: List[str] = ["255.255.255.255"]
    for ip in get_local_ipv4_addresses():
        if ip.startswith("127."):
            continue
        parts = ip.split(".")
        if len(parts) == 4:
            bcast = f"{parts[0]}.{parts[1]}.{parts[2]}.255"
            if bcast not in targets:
                targets.append(bcast)
    return targets


class ClockSync:
    """NTP-style 4-timestamp monotonic clock synchronizer with startup lock & smooth slewing."""

    def __init__(self, window_size: int = _CLOCK_WINDOW_SIZE) -> None:
        self._lock = threading.Lock()
        self._samples: Deque[Tuple[float, float]] = collections.deque(maxlen=window_size)
        self._offset_ms: float = 0.0
        self._rtt_ms: float = 0.0
        self._last_rtt_ms: float = 0.0
        self._total_samples: int = 0
        self._consecutive_outliers: int = 0

    def reset(self) -> None:
        with self._lock:
            self._samples.clear()
            self._offset_ms = 0.0
            self._rtt_ms = 0.0
            self._last_rtt_ms = 0.0
            self._total_samples = 0
            self._consecutive_outliers = 0

    def add_sample(self, t1: float, t2: float, t3: float, t4: float) -> Tuple[float, float]:
        """Record a PING/PONG exchange and return (estimated_offset_ms, min_rtt_ms)."""
        rtt = max(0.0, (float(t4) - float(t1)) - (float(t3) - float(t2)))
        offset = ((float(t1) - float(t2)) + (float(t4) - float(t3))) / 2.0

        with self._lock:
            self._total_samples += 1
            self._last_rtt_ms = rtt

            if self._total_samples <= _CLOCK_STARTUP_BURST:
                # Lock immediately during initial 5-ping startup burst (take minimum-RTT sample)
                self._samples.append((rtt, offset))
                self._consecutive_outliers = 0
                best_rtt, best_off = min(self._samples, key=lambda s: s[0])
                self._offset_ms = float(best_off)
                self._rtt_ms = float(best_rtt)
                return self._offset_ms, self._rtt_ms

            cur_min_rtt = min(s[0] for s in self._samples) if self._samples else self._rtt_ms
            if rtt > cur_min_rtt + _CLOCK_OUTLIER_THRESHOLD_MS and self._consecutive_outliers < 5:
                self._consecutive_outliers += 1
                return self._offset_ms, self._rtt_ms

            if self._consecutive_outliers >= 5 and rtt > cur_min_rtt + _CLOCK_OUTLIER_THRESHOLD_MS:
                # Network baseline RTT shifted permanently; reset window cleanly
                self._samples.clear()
            self._consecutive_outliers = 0

            if abs(offset - self._offset_ms) > _CLOCK_REANCHOR_DRIFT_MS:
                # Reconnect / re-anchor jump (>200 ms)
                self._samples.clear()
                self._samples.append((rtt, offset))
                self._offset_ms = float(offset)
                self._rtt_ms = float(rtt)
                return self._offset_ms, self._rtt_ms

            self._samples.append((rtt, offset))
            min_rtt = min(s[0] for s in self._samples)
            cluster = [off for r, off in self._samples if r <= min_rtt + 5.0]
            target = float(statistics.median(cluster)) if cluster else float(offset)
            delta = target - self._offset_ms
            if abs(delta) > _CLOCK_REANCHOR_DRIFT_MS:
                self._offset_ms = target
            else:
                step = clamp(delta * _CLOCK_SLEW_ALPHA, -_CLOCK_MAX_STEP_MS, _CLOCK_MAX_STEP_MS)
                self._offset_ms += step
            self._rtt_ms = float(min_rtt)
            return self._offset_ms, self._rtt_ms

    @property
    def offset_ms(self) -> float:
        with self._lock:
            return self._offset_ms

    @property
    def rtt_ms(self) -> float:
        with self._lock:
            return self._rtt_ms

    @property
    def synced(self) -> bool:
        with self._lock:
            return self._total_samples > 0

    def get_stats(self) -> Dict[str, Any]:
        with self._lock:
            return {
                "offset_ms": round(self._offset_ms, 2),
                "rtt_ms": round(self._rtt_ms, 2),
                "last_rtt_ms": round(self._last_rtt_ms, 2),
                "samples": self._total_samples,
                "synced": self._total_samples > 0,
            }


class FollowerNode:
    """SyncMesh Follower node: UDP discovery, TCP control/clock-sync, UDP SM01 receiver."""

    def __init__(
        self,
        device_name: str,
        player: SyncAudioPlayer,
        discovery_port: int = DISCOVERY_PORT,
        udp_audio_port: int = AUDIO_PORT,
        platform: str = "windows",
    ) -> None:
        self._lock = threading.Lock()
        self.device_name: str = device_name
        self.player: SyncAudioPlayer = player
        self.discovery_port: int = int(discovery_port)
        self.udp_audio_port: int = int(udp_audio_port)
        self.platform: str = platform
        self.clock_sync = ClockSync()

        self._stop_event = threading.Event()
        self._running = False

        # Discovered leaders keyed by IPv4 address
        self._discovered: Dict[str, Dict[str, Any]] = {}

        # Active TCP connection target & state
        self._target_ip: Optional[str] = None
        self._target_port: int = CONTROL_PORT
        self._leader_name: Optional[str] = None
        self._connected: bool = False
        self._connecting: bool = False
        self._error: Optional[str] = None
        self._last_explicit_pause_ms: int = 0
        self._tcp_sock: Optional[socket.socket] = None
        self._tcp_send_lock = threading.Lock()
        self._tcp_stop_event = threading.Event()

        self._discovery_thread: Optional[threading.Thread] = None
        self._udp_thread: Optional[threading.Thread] = None
        self._tcp_thread: Optional[threading.Thread] = None

    def start(self) -> None:
        with self._lock:
            if self._running:
                return
            self._running = True
            self._stop_event.clear()

        self.player.start()

        self._discovery_thread = threading.Thread(
            target=self._discovery_loop,
            name="SyncMesh-FollowerDiscovery",
            daemon=True,
        )
        self._udp_thread = threading.Thread(
            target=self._udp_audio_loop,
            name="SyncMesh-FollowerAudioUDP",
            daemon=True,
        )
        self._discovery_thread.start()
        self._udp_thread.start()

    def stop(self) -> None:
        self.disconnect()
        with self._lock:
            if not self._running:
                return
            self._running = False
            self._stop_event.set()

        for th in (self._discovery_thread, self._udp_thread):
            if th is not None and th.is_alive():
                th.join(timeout=1.5)
        self._discovery_thread = None
        self._udp_thread = None
        self.player.stop()

    def set_device_name(self, name: str) -> None:
        with self._lock:
            self.device_name = name
            sock = self._tcp_sock if self._connected else None
        if sock is not None:
            self._send_json(
                sock,
                {
                    "type": "HELLO",
                    "name": name,
                    "platform": self.platform,
                    "udp_port": self.udp_audio_port,
                },
            )

    def connect(self, ip: str, tcp_port: int = CONTROL_PORT) -> None:
        """Connect (with auto-reconnect) to a SyncMesh Leader."""
        self.disconnect()
        ip_clean = str(ip).strip()
        if not ip_clean:
            raise ValueError("Leader IP address is required")

        with self._lock:
            self._target_ip = ip_clean
            self._target_port = int(tcp_port)
            self._leader_name = self._discovered.get(ip_clean, {}).get("name")
            self._connected = False
            self._connecting = True
            self._error = None
            self._tcp_stop_event.clear()

        self._tcp_thread = threading.Thread(
            target=self._tcp_client_loop,
            args=(ip_clean, int(tcp_port)),
            name=f"SyncMesh-FollowerTCP-{ip_clean}",
            daemon=True,
        )
        self._tcp_thread.start()

    def disconnect(self) -> None:
        with self._lock:
            self._tcp_stop_event.set()
            sock = self._tcp_sock
            self._tcp_sock = None
            self._connected = False
            self._connecting = False
            self._target_ip = None
            self._leader_name = None
            self._error = None
            th = self._tcp_thread
            self._tcp_thread = None

        if sock is not None:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass

        if th is not None and th.is_alive() and th is not threading.current_thread():
            th.join(timeout=1.5)

        self.clock_sync.reset()
        self.player.set_clock_offset(0.0)
        self.player.flush()
        self.player.dsp.reset_state()

    def get_discovered_leaders(self) -> List[Dict[str, Any]]:
        now = time.monotonic()
        with self._lock:
            stale = [ip for ip, info in self._discovered.items() if (now - info["last_seen"]) > _DISCOVERY_TTL_SEC]
            for ip in stale:
                del self._discovered[ip]
            items = []
            for info in self._discovered.values():
                ago = round(max(0.0, now - info["last_seen"]), 1)
                items.append(
                    {
                        "ip": info["ip"],
                        "name": info["name"],
                        "tcp_port": info["tcp_port"],
                        "udp_port": info["udp_port"],
                        "sample_rate": info["sample_rate"],
                        "channels": info["channels"],
                        "last_seen_ago_s": ago,
                        "age_sec": ago,
                    }
                )
        items.sort(key=lambda x: (x["name"].lower(), x["ip"]))
        return items

    def get_status(self) -> Dict[str, Any]:
        with self._lock:
            connected = self._connected
            connecting = self._connecting
            leader_ip = self._target_ip
            leader_port = self._target_port
            leader_name = self._leader_name
            err = self._error
        cs = self.clock_sync.get_stats()
        return {
            "connected": connected,
            "connecting": connecting,
            "leader_ip": leader_ip,
            "leader_port": leader_port,
            "leader_name": leader_name,
            "error": err,
            "clock_offset_ms": cs["offset_ms"],
            "rtt_ms": cs["rtt_ms"],
            "clock_synced": cs["synced"],
            "clock_samples": cs["samples"],
            "delay_ms": round(self.player.delay_ms, 1),
            "volume": round(self.player.dsp.volume, 3),
            "playing": self.player.playing,
            "dsp": self.player.dsp.config.to_dict(),
            "stats": self.player.get_stats(),
            "discovered_leaders": self.get_discovered_leaders(),
            "udp_audio_port": self.udp_audio_port,
        }

    def _discovery_loop(self) -> None:
        sock: Optional[socket.socket] = None
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", self.discovery_port))
            sock.settimeout(0.5)
        except OSError as exc:
            logger.warning("Discovery listener failed on UDP %d: %s", self.discovery_port, exc)
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass
            return

        try:
            while not self._stop_event.is_set():
                try:
                    data, addr = sock.recvfrom(2048)
                except socket.timeout:
                    continue
                except OSError:
                    if self._stop_event.is_set():
                        break
                    continue

                msg = decode_json_line(data)
                if not msg or msg.get("type") != "BEACON":
                    continue
                sender_ip = str(addr[0])
                with self._lock:
                    self._discovered[sender_ip] = {
                        "ip": sender_ip,
                        "name": str(msg.get("name", sender_ip)),
                        "tcp_port": int(msg.get("tcp_port", CONTROL_PORT)),
                        "udp_port": int(msg.get("udp_port", AUDIO_PORT)),
                        "sample_rate": int(msg.get("sample_rate", SAMPLE_RATE)),
                        "channels": int(msg.get("channels", CHANNELS)),
                        "last_seen": time.monotonic(),
                    }
                    if self._target_ip == sender_ip:
                        self._leader_name = str(msg.get("name", sender_ip))
        finally:
            try:
                sock.close()
            except OSError:
                pass

    def _udp_audio_loop(self) -> None:
        sock: Optional[socket.socket] = None
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, _UDP_SOCK_BUF_BYTES)
            except OSError:
                pass
            sock.bind(("0.0.0.0", self.udp_audio_port))
            sock.settimeout(0.5)
        except OSError as exc:
            logger.error("UDP audio receiver failed on port %d: %s", self.udp_audio_port, exc)
            with self._lock:
                self._error = f"UDP audio bind failed on port {self.udp_audio_port}: {exc}"
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass
            return

        try:
            while not self._stop_event.is_set():
                try:
                    packet, _addr = sock.recvfrom(4096)
                except socket.timeout:
                    continue
                except OSError:
                    if self._stop_event.is_set():
                        break
                    continue

                unpacked = unpack_audio_packet(packet)
                if unpacked is None:
                    continue
                seq, play_at_leader_ms, pcm_bytes = unpacked
                with self._lock:
                    is_conn = self._connected
                    last_pause = self._last_explicit_pause_ms
                if is_conn and self.clock_sync.synced:
                    if not self.player.playing and (now_ms() - last_pause) > 1000:
                        self.player.set_playing(True)
                    self.player.enqueue_frame(seq, play_at_leader_ms, pcm_bytes)
        finally:
            try:
                sock.close()
            except OSError:
                pass

    def _send_json(self, sock: socket.socket, msg: Dict[str, Any]) -> bool:
        payload = encode_json_line(msg)
        with self._tcp_send_lock:
            try:
                sock.sendall(payload)
                return True
            except OSError:
                return False

    def _tcp_client_loop(self, ip: str, tcp_port: int) -> None:
        backoff = 0.5
        ping_seq = 0

        while not self._stop_event.is_set() and not self._tcp_stop_event.is_set():
            sock: Optional[socket.socket] = None
            try:
                with self._lock:
                    self._connecting = True
                    self._connected = False
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                sock.settimeout(3.0)
                sock.connect((ip, tcp_port))
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                try:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
                except OSError:
                    pass
                sock.settimeout(0.05)

                self.clock_sync.reset()
                with self._lock:
                    self._tcp_sock = sock
                    self._connected = True
                    self._connecting = False
                    self._error = None
                    dev_name = self.device_name

                backoff = 0.5
                if not self._send_json(
                    sock,
                    {
                        "type": "HELLO",
                        "name": dev_name,
                        "platform": self.platform,
                        "udp_port": self.udp_audio_port,
                    },
                ):
                    raise OSError("Failed to send HELLO")

                recv_buf = bytearray()
                burst_sent = 0
                next_ping_at = time.monotonic()

                while not self._stop_event.is_set() and not self._tcp_stop_event.is_set():
                    now_mono = time.monotonic()
                    if now_mono >= next_ping_at:
                        ping_seq += 1
                        if not self._send_json(
                            sock,
                            {"type": "PING", "seq": ping_seq, "t1": now_ms()},
                        ):
                            raise OSError("Failed to send PING")
                        burst_sent += 1
                        if burst_sent < _PING_BURST_COUNT:
                            next_ping_at = now_mono + _PING_BURST_INTERVAL_SEC
                        else:
                            next_ping_at = now_mono + _PING_STEADY_INTERVAL_SEC

                    try:
                        chunk = sock.recv(4096)
                    except socket.timeout:
                        continue

                    if not chunk:
                        raise OSError("Leader closed control connection")

                    recv_buf.extend(chunk)
                    while True:
                        nl_idx = recv_buf.find(b"\n")
                        if nl_idx < 0:
                            break
                        raw_line = bytes(recv_buf[:nl_idx])
                        del recv_buf[: nl_idx + 1]
                        if not raw_line.strip():
                            continue
                        msg = decode_json_line(raw_line)
                        if msg is not None:
                            self._handle_leader_message(msg)

            except OSError as exc:
                if not self._stop_event.is_set() and not self._tcp_stop_event.is_set():
                    with self._lock:
                        self._error = f"Reconnecting to {ip}:{tcp_port} ({exc})"
            finally:
                with self._lock:
                    if self._tcp_sock is sock:
                        self._tcp_sock = None
                    self._connected = False
                if sock is not None:
                    try:
                        sock.close()
                    except OSError:
                        pass

            if self._stop_event.is_set() or self._tcp_stop_event.is_set():
                break

            self._tcp_stop_event.wait(backoff)
            backoff = min(2.0, backoff * 1.5)

        with self._lock:
            self._connected = False
            self._connecting = False

    def _handle_leader_message(self, msg: Dict[str, Any]) -> None:
        mtype = msg.get("type")
        if mtype == "PONG":
            t4 = now_ms()
            try:
                t1 = float(msg["t1"])
                t2 = float(msg["t2"])
                t3 = float(msg["t3"])
            except (KeyError, TypeError, ValueError):
                return
            offset_ms, _ = self.clock_sync.add_sample(t1, t2, t3, float(t4))
            self.player.set_clock_offset(offset_ms)
        elif mtype == "SET_DELAY":
            try:
                self.player.set_delay(float(msg.get("delay_ms", 0.0)))
            except (TypeError, ValueError):
                pass
        elif mtype == "SET_VOLUME":
            try:
                self.player.set_volume(float(msg.get("volume", 1.0)))
            except (TypeError, ValueError):
                pass
        elif mtype == "PLAY_STATE":
            playing = bool(msg.get("playing", False))
            if not playing:
                with self._lock:
                    self._last_explicit_pause_ms = now_ms()
            self.player.set_playing(playing)
        elif mtype == "SET_DSP":
            try:
                cfg = DspConfig.from_dict(msg)
                self.player.set_dsp(cfg)
            except Exception as exc:
                logger.warning("Invalid SET_DSP message ignored: %s", exc)
        elif mtype == "CALIBRATE":
            self._handle_calibrate(msg)
        # Unknown message types ignored for forward compatibility

    @staticmethod
    def _generate_calibration_chirp(
        duration_ms: float = 250.0,
        freq_start: float = 300.0,
        freq_end: float = 3500.0,
        gain: float = 0.7,
    ) -> np.ndarray:
        """Generate a smooth cosine-tapered stereo linear chirp at 48 kHz."""
        dur_ms = clamp(float(duration_ms), 20.0, 5000.0)
        f0 = clamp(float(freq_start), 20.0, 20000.0)
        f1 = clamp(float(freq_end), 20.0, 20000.0)
        g = clamp(float(gain), 0.0, 1.0)
        n = max(1, int(round(dur_ms * SAMPLE_RATE / 1000.0)))
        dur_s = n / float(SAMPLE_RATE)
        t = np.arange(n, dtype=np.float64) / float(SAMPLE_RATE)
        phase = 2.0 * math.pi * (f0 * t + 0.5 * ((f1 - f0) / dur_s) * t * t)
        sig = np.sin(phase)
        taper = min(int(round(0.010 * SAMPLE_RATE)), n // 4)
        if taper > 1:
            ramp = 0.5 * (1.0 - np.cos(np.linspace(0.0, math.pi, taper, dtype=np.float64)))
            sig[:taper] *= ramp
            sig[-taper:] *= ramp[::-1]
        mono = (sig * g).astype(np.float32)
        return np.column_stack((mono, mono))

    @staticmethod
    def _generate_calibration_tone(
        freq_hz: float = 1000.0,
        duration_ms: float = 300.0,
        gain: float = 0.5,
    ) -> np.ndarray:
        """Generate a smooth Hann-tapered stereo pure sine tone at 48 kHz."""
        freq = clamp(float(freq_hz), 20.0, 20000.0)
        dur_ms = clamp(float(duration_ms), 20.0, 5000.0)
        g = clamp(float(gain), 0.0, 1.0)
        n = max(1, int(round(dur_ms * SAMPLE_RATE / 1000.0)))
        t = np.arange(n, dtype=np.float64) / float(SAMPLE_RATE)
        sig = np.sin(2.0 * math.pi * freq * t)
        taper = min(int(round(0.020 * SAMPLE_RATE)), n // 4)
        if taper > 1:
            ramp = 0.5 * (1.0 - np.cos(np.linspace(0.0, math.pi, taper, dtype=np.float64)))
            sig[:taper] *= ramp
            sig[-taper:] *= ramp[::-1]
        mono = (sig * g).astype(np.float32)
        return np.column_stack((mono, mono))

    def _handle_calibrate(self, msg: Dict[str, Any]) -> None:
        action = str(msg.get("action", "")).strip().lower()
        if action == "stop":
            self.player.clear_calibration()
            return

        with self._lock:
            sock = self._tcp_sock

        if action == "chirp":
            try:
                pcm_f32 = self._generate_calibration_chirp(
                    duration_ms=float(msg.get("duration_ms", 250.0)),
                    freq_start=float(msg.get("freq_start", 300.0)),
                    freq_end=float(msg.get("freq_end", 3500.0)),
                    gain=float(msg.get("gain", 0.7)),
                )
            except (TypeError, ValueError) as exc:
                logger.warning("Invalid CALIBRATE chirp parameters: %s", exc)
                return
            self.player.play_calibration_pcm(pcm_f32)
            local_ts = now_ms()
            leader_est = int(round(local_ts - self.clock_sync.offset_ms))
            if sock is not None:
                self._send_json(
                    sock,
                    {
                        "type": "CALIBRATE_ACK",
                        "action": "chirp",
                        "play_at_local_ms": int(local_ts),
                        "leader_est_ms": leader_est,
                    },
                )
        elif action == "tone":
            try:
                freq_hz = float(msg.get("freq_hz", 1000.0))
                pcm_f32 = self._generate_calibration_tone(
                    freq_hz=freq_hz,
                    duration_ms=float(msg.get("duration_ms", 300.0)),
                    gain=float(msg.get("gain", 0.5)),
                )
            except (TypeError, ValueError) as exc:
                logger.warning("Invalid CALIBRATE tone parameters: %s", exc)
                return
            self.player.play_calibration_pcm(pcm_f32)
            local_ts = now_ms()
            leader_est = int(round(local_ts - self.clock_sync.offset_ms))
            if sock is not None:
                self._send_json(
                    sock,
                    {
                        "type": "CALIBRATE_ACK",
                        "action": "tone",
                        "freq_hz": freq_hz,
                        "play_at_local_ms": int(local_ts),
                        "leader_est_ms": leader_est,
                    },
                )


@dataclass
class _ManagedFollower:
    node_id: str
    ip: str
    peer_port: int
    sock: socket.socket
    name: str
    platform: str = "unknown"
    udp_port: int = AUDIO_PORT
    delay_ms: float = 0.0
    volume: float = 1.0
    dsp: DspConfig = field(default_factory=DspConfig)
    connected_at: float = field(default_factory=time.monotonic)
    last_ping_ms: int = 0
    send_lock: threading.Lock = field(default_factory=threading.Lock)

    def send_json(self, msg: Dict[str, Any]) -> bool:
        data = encode_json_line(msg)
        with self.send_lock:
            try:
                self.sock.sendall(data)
                return True
            except OSError:
                return False

    def to_node_dict(self) -> Dict[str, Any]:
        return {
            "id": self.node_id,
            "name": self.name,
            "platform": self.platform,
            "ip": self.ip,
            "udp_port": self.udp_port,
            "is_leader": False,
            "connected": True,
            "delay_ms": round(self.delay_ms, 1),
            "volume": round(self.volume, 3),
            "dsp": self.dsp.to_dict(),
            "stats": {},
        }


class LeaderNode:
    """SyncMesh Leader node: UDP beacon, multi-follower TCP control, drift-free UDP SM01 stream."""

    def __init__(
        self,
        device_name: str,
        player: SyncAudioPlayer,
        source: Optional[AudioSourceReader] = None,
        discovery_port: int = DISCOVERY_PORT,
        control_port: int = CONTROL_PORT,
        audio_port: int = AUDIO_PORT,
        presets_path: Optional[str] = None,
        beacon_loopback: bool = False,
    ) -> None:
        self._lock = threading.Lock()
        self.device_name: str = device_name
        self.player: SyncAudioPlayer = player
        self.source: AudioSourceReader = source or AudioSourceReader()
        self.discovery_port: int = int(discovery_port)
        self.control_port: int = int(control_port)
        self.audio_port: int = int(audio_port)
        self.beacon_loopback: bool = bool(beacon_loopback)

        if presets_path is None:
            pc_client_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
            presets_path = os.path.join(pc_client_dir, "presets.json")
        self._presets_path: str = presets_path

        self._stop_event = threading.Event()
        self._play_event = threading.Event()
        self._running = False
        self._playing = False
        self._seq: int = 0
        self._tx_packets: int = 0

        # Active room preset state
        self._active_preset: str = "flat"
        self._swap_2_1: bool = False
        self._woofer_lp_hz: float = 250.0
        self._custom_presets: Dict[str, Dict[str, Any]] = self._load_custom_presets()

        # Followers keyed by node_id (insertion order = join order)
        self._followers: Dict[str, _ManagedFollower] = {}
        # Remember per-follower settings across brief reconnects by (ip, name)
        self._remembered: Dict[Tuple[str, str], Tuple[DspConfig, float, float]] = {}

        self._server_sock: Optional[socket.socket] = None
        self._udp_tx_sock: Optional[socket.socket] = None
        self._beacon_thread: Optional[threading.Thread] = None
        self._tcp_thread: Optional[threading.Thread] = None
        self._stream_thread: Optional[threading.Thread] = None

    def start(self) -> None:
        with self._lock:
            if self._running:
                return
            self._running = True
            self._stop_event.clear()

        # Local player starts silent until set_playing(True)
        self.player.set_clock_offset(0.0)
        self.player.set_playing(self._playing)
        self.player.start()

        # Open UDP sender socket
        udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            udp_sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, _UDP_SOCK_BUF_BYTES)
        except OSError:
            pass
        self._udp_tx_sock = udp_sock

        # Open TCP server socket synchronously so clients can connect immediately after start()
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("0.0.0.0", self.control_port))
        srv.listen(16)
        srv.settimeout(0.5)
        self._server_sock = srv

        self._beacon_thread = threading.Thread(
            target=self._beacon_loop,
            name="SyncMesh-LeaderBeacon",
            daemon=True,
        )
        self._tcp_thread = threading.Thread(
            target=self._tcp_server_loop,
            name="SyncMesh-LeaderTCP",
            daemon=True,
        )
        self._stream_thread = threading.Thread(
            target=self._audio_stream_loop,
            name="SyncMesh-LeaderAudioTX",
            daemon=True,
        )
        self._beacon_thread.start()
        self._tcp_thread.start()
        self._stream_thread.start()

    def stop(self) -> None:
        self.set_playing(False)
        with self._lock:
            if not self._running:
                return
            self._running = False
            self._stop_event.set()
            self._play_event.set()
            srv = self._server_sock
            self._server_sock = None
            followers = list(self._followers.values())
            self._followers.clear()

        if srv is not None:
            try:
                srv.close()
            except OSError:
                pass

        for flw in followers:
            try:
                flw.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                flw.sock.close()
            except OSError:
                pass

        for th in (self._beacon_thread, self._tcp_thread, self._stream_thread):
            if th is not None and th.is_alive():
                th.join(timeout=1.5)
        self._beacon_thread = None
        self._tcp_thread = None
        self._stream_thread = None

        if self._udp_tx_sock is not None:
            try:
                self._udp_tx_sock.close()
            except OSError:
                pass
            self._udp_tx_sock = None

        self.player.stop()

    def set_device_name(self, name: str) -> None:
        with self._lock:
            self.device_name = name

    def set_playing(self, playing: bool) -> bool:
        play_bool = bool(playing)
        with self._lock:
            self._playing = play_bool
            followers = list(self._followers.values())
        if play_bool:
            self.player.set_playing(True)
            self._play_event.set()
        else:
            self._play_event.clear()
            self.player.set_playing(False)

        msg = {"type": "PLAY_STATE", "playing": play_bool}
        for flw in followers:
            flw.send_json(msg)
        return play_bool

    def update_node_dsp(self, node_id: str, dsp: DspConfig) -> bool:
        norm = dsp.normalized()
        if node_id == "leader":
            self.player.set_dsp(norm)
            return True

        with self._lock:
            flw = self._followers.get(node_id)
            if flw is None:
                return False
            flw.dsp = norm
            self._remembered[(flw.ip, flw.name)] = (flw.dsp, flw.delay_ms, flw.volume)
        flw.send_json(norm.to_message())
        return True

    def update_node_delay(self, node_id: str, delay_ms: float) -> bool:
        clamped = round(clamp(float(delay_ms), -300.0, 300.0), 1)
        if node_id == "leader":
            self.player.set_delay(clamped)
            return True

        with self._lock:
            flw = self._followers.get(node_id)
            if flw is None:
                return False
            flw.delay_ms = clamped
            self._remembered[(flw.ip, flw.name)] = (flw.dsp, flw.delay_ms, flw.volume)
        flw.send_json({"type": "SET_DELAY", "delay_ms": clamped})
        return True

    def update_node_volume(self, node_id: str, volume: float) -> bool:
        clamped = round(clamp(float(volume), 0.0, 1.0), 3)
        if node_id == "leader":
            self.player.set_volume(clamped)
            return True

        with self._lock:
            flw = self._followers.get(node_id)
            if flw is None:
                return False
            flw.volume = clamped
            self._remembered[(flw.ip, flw.name)] = (flw.dsp, flw.delay_ms, flw.volume)
        flw.send_json({"type": "SET_VOLUME", "volume": clamped})
        return True

    def apply_preset(
        self,
        preset_id: str,
        swap_2_1: Optional[bool] = None,
        woofer_lp_hz: Optional[float] = None,
    ) -> str:
        """Apply a built-in room preset or saved custom preset across all active nodes."""
        with self._lock:
            if swap_2_1 is not None:
                self._swap_2_1 = bool(swap_2_1)
            if woofer_lp_hz is not None:
                self._woofer_lp_hz = round(clamp(float(woofer_lp_hz), 60.0, 500.0), 1)
            swap = self._swap_2_1
            lp_hz = self._woofer_lp_hz
            ordered_ids = ["leader"] + list(self._followers.keys())
            custom = self._custom_presets.get(preset_id)

        if preset_id == "2_1_woofer_bar":
            bar_cfg = preset_2_1_nr4017_bar()
            woofer_cfg = preset_2_1_boombest_woofer(lp_hz)
            for idx, nid in enumerate(ordered_ids):
                if idx == 0:
                    cfg = woofer_cfg if swap else bar_cfg
                elif idx == 1:
                    cfg = bar_cfg if swap else woofer_cfg
                else:
                    cfg = bar_cfg
                self.update_node_dsp(nid, cfg)
            with self._lock:
                self._active_preset = preset_id
            return preset_id

        if preset_id == "true_stereo":
            for idx, nid in enumerate(ordered_ids):
                mode = "LEFT_ONLY" if (idx % 2 == 0) else "RIGHT_ONLY"
                self.update_node_dsp(nid, DspConfig(channel_mode=mode))
            with self._lock:
                self._active_preset = preset_id
            return preset_id

        if preset_id == "party_360":
            cfg = preset_party_360()
            for nid in ordered_ids:
                self.update_node_dsp(nid, cfg)
            with self._lock:
                self._active_preset = preset_id
            return preset_id

        if preset_id == "flat":
            cfg = preset_flat()
            for nid in ordered_ids:
                self.update_node_dsp(nid, cfg)
            with self._lock:
                self._active_preset = preset_id
            return preset_id

        if custom is not None:
            by_id: Dict[str, Any] = custom.get("nodes_by_id", {})
            by_idx: List[Dict[str, Any]] = custom.get("nodes_by_index", [])
            for idx, nid in enumerate(ordered_ids):
                entry = by_id.get(nid)
                if entry is None and idx < len(by_idx):
                    entry = by_idx[idx]
                if entry is not None:
                    if "dsp" in entry:
                        self.update_node_dsp(nid, DspConfig.from_dict(entry["dsp"]))
                    if "delay_ms" in entry:
                        self.update_node_delay(nid, float(entry["delay_ms"]))
                    if "volume" in entry:
                        self.update_node_volume(nid, float(entry["volume"]))
            with self._lock:
                self._active_preset = preset_id
            return preset_id

        raise ValueError(f"Unknown preset: {preset_id}")

    def save_custom_preset(self, name: str) -> Dict[str, Any]:
        clean = str(name).strip()
        if not clean:
            raise ValueError("Preset name cannot be empty")
        if clean in ("2_1_woofer_bar", "true_stereo", "party_360", "flat"):
            raise ValueError(f"Cannot overwrite built-in preset '{clean}'")

        nodes = self.get_nodes_list()
        snapshot = {
            "name": clean,
            "nodes_by_id": {
                n["id"]: {
                    "dsp": n["dsp"],
                    "delay_ms": n["delay_ms"],
                    "volume": n["volume"],
                }
                for n in nodes
            },
            "nodes_by_index": [
                {
                    "dsp": n["dsp"],
                    "delay_ms": n["delay_ms"],
                    "volume": n["volume"],
                }
                for n in nodes
            ],
        }
        with self._lock:
            self._custom_presets[clean] = snapshot
            self._active_preset = clean
            self._persist_custom_presets_locked()
        return snapshot

    def delete_custom_preset(self, name: str) -> bool:
        clean = str(name).strip()
        with self._lock:
            if clean not in self._custom_presets:
                return False
            del self._custom_presets[clean]
            if self._active_preset == clean:
                self._active_preset = "flat"
            self._persist_custom_presets_locked()
            return True

    def list_custom_presets(self) -> List[str]:
        with self._lock:
            return sorted(self._custom_presets.keys())

    def _load_custom_presets(self) -> Dict[str, Dict[str, Any]]:
        if not os.path.isfile(self._presets_path):
            return {}
        try:
            with open(self._presets_path, "r", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, dict):
                return data
        except Exception as exc:
            logger.warning("Failed to load presets from %s: %s", self._presets_path, exc)
        return {}

    def _persist_custom_presets_locked(self) -> None:
        try:
            parent = os.path.dirname(self._presets_path)
            if parent:
                os.makedirs(parent, exist_ok=True)
            with open(self._presets_path, "w", encoding="utf-8") as fh:
                json.dump(self._custom_presets, fh, indent=2)
        except Exception as exc:
            logger.warning("Failed to save presets to %s: %s", self._presets_path, exc)

    def get_nodes_list(self) -> List[Dict[str, Any]]:
        leader_entry = {
            "id": "leader",
            "name": self.device_name,
            "platform": "windows",
            "ip": "local",
            "udp_port": self.audio_port,
            "is_leader": True,
            "connected": True,
            "delay_ms": round(self.player.delay_ms, 1),
            "volume": round(self.player.dsp.volume, 3),
            "dsp": self.player.dsp.config.to_dict(),
            "stats": self.player.get_stats(),
        }
        with self._lock:
            followers = [flw.to_node_dict() for flw in self._followers.values()]
        return [leader_entry] + followers

    def get_status(self) -> Dict[str, Any]:
        with self._lock:
            playing = self._playing
            tx = self._tx_packets
            active_preset = self._active_preset
            swap_2_1 = self._swap_2_1
            woofer_lp_hz = self._woofer_lp_hz
            custom_presets = sorted(self._custom_presets.keys())
        src_info = self.source.get_info()
        return {
            "playing": playing,
            "tx_packets": tx,
            "control_port": self.control_port,
            "audio_port": self.audio_port,
            "discovery_port": self.discovery_port,
            "source_type": src_info["type"],
            "source_label": src_info["file_name"],
            "source_path": src_info["file_path"],
            "source": src_info,
            "active_preset": active_preset,
            "swap_2_1": swap_2_1,
            "woofer_lp_hz": woofer_lp_hz,
            "custom_presets": custom_presets,
            "nodes": self.get_nodes_list(),
        }

    def _beacon_loop(self) -> None:
        sock: Optional[socket.socket] = None
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        except OSError as exc:
            logger.warning("Failed to create UDP beacon socket: %s", exc)
            return

        try:
            while not self._stop_event.is_set():
                with self._lock:
                    name = self.device_name
                payload = make_beacon(name, self.control_port, self.audio_port)
                targets = get_broadcast_targets()
                if self.beacon_loopback and "127.0.0.1" not in targets:
                    targets.append("127.0.0.1")

                sent_any = False
                for target in targets:
                    try:
                        sock.sendto(payload, (target, self.discovery_port))
                        sent_any = True
                    except OSError:
                        pass

                # Fallback to loopback if host has no active LAN/hotspot broadcast route
                if not sent_any:
                    try:
                        sock.sendto(payload, ("127.0.0.1", self.discovery_port))
                    except OSError:
                        pass

                self._stop_event.wait(1.0)
        finally:
            try:
                sock.close()
            except OSError:
                pass

    def _tcp_server_loop(self) -> None:
        srv = self._server_sock
        if srv is None:
            return
        while not self._stop_event.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                if self._stop_event.is_set():
                    break
                continue

            th = threading.Thread(
                target=self._handle_follower_client,
                args=(conn, addr),
                name=f"SyncMesh-FollowerHandler-{addr[0]}:{addr[1]}",
                daemon=True,
            )
            th.start()

    def _initial_dsp_for_new_follower_locked(self, follower_index: int) -> DspConfig:
        preset = self._active_preset
        if preset == "2_1_woofer_bar":
            if follower_index == 1:
                return preset_2_1_nr4017_bar() if self._swap_2_1 else preset_2_1_boombest_woofer(self._woofer_lp_hz)
            return preset_2_1_nr4017_bar()
        if preset == "true_stereo":
            return DspConfig(channel_mode="RIGHT_ONLY" if (follower_index % 2 == 1) else "LEFT_ONLY")
        if preset == "party_360":
            return preset_party_360()
        return DspConfig()

    def _handle_follower_client(self, conn: socket.socket, addr: Tuple[str, int]) -> None:
        ip, peer_port = str(addr[0]), int(addr[1])
        node_id = f"follower-{ip}:{peer_port}"

        try:
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            try:
                conn.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            except OSError:
                pass
            conn.settimeout(0.5)
        except OSError:
            try:
                conn.close()
            except OSError:
                pass
            return

        with self._lock:
            follower_index = 1 + len(self._followers)
            init_dsp = self._initial_dsp_for_new_follower_locked(follower_index)
            flw = _ManagedFollower(
                node_id=node_id,
                ip=ip,
                peer_port=peer_port,
                sock=conn,
                name=f"Speaker ({ip})",
                udp_port=self.audio_port,
                dsp=init_dsp,
            )
            self._followers[node_id] = flw

        recv_buf = bytearray()
        try:
            while not self._stop_event.is_set():
                try:
                    chunk = conn.recv(4096)
                except socket.timeout:
                    continue
                except OSError:
                    break

                if not chunk:
                    break

                recv_buf.extend(chunk)
                while True:
                    nl_idx = recv_buf.find(b"\n")
                    if nl_idx < 0:
                        break
                    raw_line = bytes(recv_buf[:nl_idx])
                    del recv_buf[: nl_idx + 1]
                    if not raw_line.strip():
                        continue
                    msg = decode_json_line(raw_line)
                    if msg is None:
                        continue

                    mtype = msg.get("type")
                    if mtype == "PING":
                        t2 = now_ms()
                        flw.last_ping_ms = t2
                        flw.send_json(
                            {
                                "type": "PONG",
                                "seq": msg.get("seq", 0),
                                "t1": msg.get("t1", 0),
                                "t2": t2,
                                "t3": now_ms(),
                            }
                        )
                    elif mtype == "HELLO":
                        with self._lock:
                            new_name = str(msg.get("name", flw.name)).strip() or flw.name
                            flw.name = new_name
                            flw.platform = str(msg.get("platform", "unknown")).lower()
                            try:
                                flw.udp_port = int(msg.get("udp_port", self.audio_port))
                            except (TypeError, ValueError):
                                flw.udp_port = self.audio_port

                            saved = self._remembered.get((flw.ip, flw.name))
                            if saved is not None:
                                flw.dsp, flw.delay_ms, flw.volume = saved
                            dsp_msg = flw.dsp.to_message()
                            delay_val = flw.delay_ms
                            vol_val = flw.volume
                            is_playing = self._playing

                        flw.send_json(dsp_msg)
                        flw.send_json({"type": "SET_DELAY", "delay_ms": delay_val})
                        flw.send_json({"type": "SET_VOLUME", "volume": vol_val})
                        flw.send_json({"type": "PLAY_STATE", "playing": is_playing})
                    # Unknown types silently ignored per SPEC.md
        finally:
            with self._lock:
                self._followers.pop(node_id, None)
            try:
                conn.close()
            except OSError:
                pass

    def _audio_stream_loop(self) -> None:
        acquire_high_res_timer()
        period_s = TX_FRAME_MS / 1000.0
        try:
            while not self._stop_event.is_set():
                if not self._playing:
                    self._play_event.wait(0.1)
                    continue

                start_perf = time.perf_counter()
                base_play_ms = now_ms() + LEAD_BUFFER_MS
                frame_idx = 0

                while self._playing and not self._stop_event.is_set():
                    pcm_bytes = self.source.read_frame(TX_FRAME_SAMPLES)
                    play_at_leader_ms = base_play_ms + frame_idx * TX_FRAME_MS

                    # Re-anchor if the OS suspended the process so we never stream stale timestamps
                    cur_ms = now_ms()
                    if play_at_leader_ms < cur_ms + 80:
                        start_perf = time.perf_counter()
                        base_play_ms = cur_ms + LEAD_BUFFER_MS
                        frame_idx = 0
                        play_at_leader_ms = base_play_ms

                    seq = self._seq
                    self._seq = (seq + 1) & 0xFFFFFFFF

                    # 1. Deliver to Leader's own local speaker player
                    self.player.enqueue_frame(seq, play_at_leader_ms, pcm_bytes)

                    # 2. Fan out sub-MTU 5ms (976 B) UDP SM01 packet to all connected Followers
                    with self._lock:
                        targets = [(f.ip, f.udp_port) for f in self._followers.values()]
                        self._tx_packets += 1

                    udp_sock = self._udp_tx_sock
                    if targets and udp_sock is not None:
                        pkt = pack_audio_packet(seq, play_at_leader_ms, pcm_bytes)
                        for dst in targets:
                            try:
                                udp_sock.sendto(pkt, dst)
                            except OSError:
                                pass

                    frame_idx += 1
                    next_tick = start_perf + frame_idx * period_s
                    remaining = next_tick - time.perf_counter()
                    if remaining > 0.002:
                        self._stop_event.wait(remaining - 0.0015)
                    while not self._stop_event.is_set() and self._playing and time.perf_counter() < next_tick:
                        time.sleep(0)
        finally:
            release_high_res_timer()

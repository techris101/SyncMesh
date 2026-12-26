"""SyncMesh Windows PC Client entrypoint and AppController."""
from __future__ import annotations

import argparse
import inspect
import logging
import os
import signal
import socket
import sys
import threading
import webbrowser
from typing import Any, Dict, List, Optional

# Ensure local pc-client directory is importable regardless of CWD
_PC_CLIENT_DIR = os.path.dirname(os.path.abspath(__file__))
if _PC_CLIENT_DIR not in sys.path:
    sys.path.insert(0, _PC_CLIENT_DIR)

from syncmesh.audio_io import AudioSourceReader, SyncAudioPlayer, list_output_devices
from syncmesh.network import FollowerNode, LeaderNode, get_local_ipv4_addresses
from syncmesh.protocol import AUDIO_PORT, CONTROL_PORT, DISCOVERY_PORT, DspConfig

logger = logging.getLogger("syncmesh.app")


def _empty_player_stats() -> Dict[str, Any]:
    return {
        "rx_packets": 0,
        "played_frames": 0,
        "dropped_late": 0,
        "silence_frames": 0,
        "queue_depth": 0,
        "rms_l": 0.0,
        "rms_r": 0.0,
        "stream_active": False,
        "stream_error": None,
    }


class AppController:
    """Thread-safe application controller bridging the SyncMesh engine and Web UI."""

    def __init__(
        self,
        mode: str = "follow",
        device_name: Optional[str] = None,
        selected_device_id: Optional[int] = None,
        discovery_port: int = DISCOVERY_PORT,
        control_port: int = CONTROL_PORT,
        audio_port: int = AUDIO_PORT,
        auto_start: bool = True,
        virtual_sink: Any = None,
    ) -> None:
        self._lock = threading.RLock()
        self._mode: str = "lead" if str(mode).lower() == "lead" else "follow"
        self._device_name: str = (device_name or socket.gethostname() or "SyncMesh-PC").strip()
        self._discovery_port = int(discovery_port)
        self._control_port = int(control_port)
        self._audio_port = int(audio_port)
        self._virtual_sink = virtual_sink

        self._devices: List[Dict[str, Any]] = list_output_devices(reinit=False)
        self._selected_device_id: Optional[int] = self._resolve_initial_device(selected_device_id)

        self._source = AudioSourceReader()
        self._player: Optional[SyncAudioPlayer] = None
        self._follower: Optional[FollowerNode] = None
        self._leader: Optional[LeaderNode] = None
        self._presets_path = os.path.join(_PC_CLIENT_DIR, "presets.json")

        if auto_start:
            self._start_mode_locked(self._mode)

    def _resolve_initial_device(self, requested: Optional[int]) -> Optional[int]:
        if requested is not None:
            return int(requested)
        for dev in self._devices:
            if dev.get("is_default"):
                return int(dev["id"])
        if self._devices:
            return int(self._devices[0]["id"])
        return None

    def _stop_active_node_locked(self) -> None:
        if self._follower is not None:
            try:
                self._follower.stop()
            except Exception as exc:
                logger.warning("Error stopping FollowerNode: %s", exc)
            self._follower = None

        if self._leader is not None:
            try:
                self._leader.stop()
            except Exception as exc:
                logger.warning("Error stopping LeaderNode: %s", exc)
            self._leader = None

        self._player = None

    def _start_mode_locked(self, mode: str) -> None:
        self._stop_active_node_locked()
        self._mode = mode

        if mode == "lead":
            player = SyncAudioPlayer(
                device_id=self._selected_device_id,
                playing=False,
                virtual_sink=self._virtual_sink,
            )
            leader = LeaderNode(
                device_name=self._device_name,
                player=player,
                source=self._source,
                discovery_port=self._discovery_port,
                control_port=self._control_port,
                audio_port=self._audio_port,
                presets_path=self._presets_path,
            )
            leader.start()
            self._player = player
            self._leader = leader
        else:
            player = SyncAudioPlayer(
                device_id=self._selected_device_id,
                playing=True,
                virtual_sink=self._virtual_sink,
            )
            follower = FollowerNode(
                device_name=self._device_name,
                player=player,
                discovery_port=self._discovery_port,
                udp_audio_port=self._audio_port,
                platform="windows",
            )
            follower.start()
            self._player = player
            self._follower = follower

    def shutdown(self) -> None:
        with self._lock:
            self._stop_active_node_locked()
            self._source.close()

    def get_state(self) -> Dict[str, Any]:
        with self._lock:
            mode = self._mode
            device_name = self._device_name
            selected_dev = self._selected_device_id
            devices = list(self._devices)
            follower = self._follower
            leader = self._leader

        follow_state = (
            follower.get_status()
            if follower is not None
            else {
                "connected": False,
                "connecting": False,
                "leader_ip": None,
                "leader_port": self._control_port,
                "leader_name": None,
                "error": None,
                "clock_offset_ms": 0.0,
                "rtt_ms": 0.0,
                "clock_synced": False,
                "clock_samples": 0,
                "delay_ms": 0.0,
                "volume": 1.0,
                "playing": False,
                "dsp": DspConfig().to_dict(),
                "stats": _empty_player_stats(),
                "discovered_leaders": [],
                "udp_audio_port": self._audio_port,
            }
        )

        src_info = self._source.get_info()
        lead_state = (
            leader.get_status()
            if leader is not None
            else {
                "playing": False,
                "tx_packets": 0,
                "control_port": self._control_port,
                "audio_port": self._audio_port,
                "discovery_port": self._discovery_port,
                "source_type": src_info["type"],
                "source_label": src_info["file_name"],
                "source_path": src_info["file_path"],
                "source": src_info,
                "active_preset": "flat",
                "swap_2_1": False,
                "woofer_lp_hz": 250.0,
                "custom_presets": [],
                "nodes": [],
            }
        )

        return {
            "mode": mode,
            "device_name": device_name,
            "local_ips": get_local_ipv4_addresses(),
            "selected_device_id": selected_dev,
            "devices": devices,
            "follow": follow_state,
            "lead": lead_state,
        }

    def set_mode(self, mode: str) -> Dict[str, Any]:
        target = str(mode).strip().lower()
        if target not in ("follow", "lead"):
            raise ValueError(f"Invalid mode '{mode}'. Expected 'follow' or 'lead'.")
        with self._lock:
            if target != self._mode or (self._follower is None and self._leader is None):
                self._start_mode_locked(target)
        return self.get_state()

    def set_device_name(self, name: str) -> Dict[str, Any]:
        clean = str(name).strip()
        if not clean:
            raise ValueError("Device name cannot be empty")
        with self._lock:
            self._device_name = clean
            if self._follower is not None:
                self._follower.set_device_name(clean)
            if self._leader is not None:
                self._leader.set_device_name(clean)
        return self.get_state()

    def set_output_device(self, device_id: Optional[int]) -> Dict[str, Any]:
        parsed: Optional[int]
        if device_id is None or str(device_id).strip() in ("", "default", "none", "null"):
            parsed = None
        else:
            parsed = int(device_id)
        with self._lock:
            self._selected_device_id = parsed
            if self._player is not None:
                self._player.set_device(parsed)
        return self.get_state()

    def refresh_devices(self) -> List[Dict[str, Any]]:
        devices = list_output_devices(reinit=True)
        with self._lock:
            self._devices = devices
            valid_ids = {d["id"] for d in devices}
            if self._selected_device_id is not None and self._selected_device_id not in valid_ids:
                self._selected_device_id = self._resolve_initial_device(None)
        return devices

    def connect_leader(self, ip: str, tcp_port: int = CONTROL_PORT) -> Dict[str, Any]:
        with self._lock:
            if self._mode != "follow" or self._follower is None:
                self._start_mode_locked("follow")
            assert self._follower is not None
            self._follower.connect(ip, int(tcp_port))
        return self.get_state()

    def disconnect_leader(self) -> Dict[str, Any]:
        with self._lock:
            if self._follower is not None:
                self._follower.disconnect()
        return self.get_state()

    def set_source_file(self, path: str) -> Dict[str, Any]:
        self._source.set_file(path)
        return self.get_state()

    def set_source_test_tone(self) -> Dict[str, Any]:
        self._source.set_test_tone()
        return self.get_state()

    def set_playing(self, playing: bool) -> Dict[str, Any]:
        with self._lock:
            if self._mode != "lead" or self._leader is None:
                self._start_mode_locked("lead")
            assert self._leader is not None
            self._leader.set_playing(bool(playing))
        return self.get_state()

    def update_node_dsp(self, node_id: str, dsp_dict: Dict[str, Any]) -> Dict[str, Any]:
        with self._lock:
            leader = self._leader
            follower = self._follower

        if leader is not None:
            # Merge partial DSP updates cleanly with node's current config
            current_dict = DspConfig().to_dict()
            for node in leader.get_nodes_list():
                if node["id"] == node_id:
                    current_dict = dict(node["dsp"])
                    break
            merged = {**current_dict, **(dsp_dict or {})}
            cfg = DspConfig.from_dict(merged)
            if not leader.update_node_dsp(node_id, cfg):
                raise KeyError(f"Unknown node_id: {node_id}")
        elif follower is not None:
            merged = {**follower.player.dsp.config.to_dict(), **(dsp_dict or {})}
            follower.player.set_dsp(DspConfig.from_dict(merged))
        return self.get_state()

    def update_node_delay(self, node_id: str, delay_ms: float) -> Dict[str, Any]:
        with self._lock:
            leader = self._leader
            follower = self._follower

        if leader is not None:
            if not leader.update_node_delay(node_id, float(delay_ms)):
                raise KeyError(f"Unknown node_id: {node_id}")
        elif follower is not None:
            follower.player.set_delay(float(delay_ms))
        return self.get_state()

    def update_node_volume(self, node_id: str, volume: float) -> Dict[str, Any]:
        with self._lock:
            leader = self._leader
            follower = self._follower

        if leader is not None:
            if not leader.update_node_volume(node_id, float(volume)):
                raise KeyError(f"Unknown node_id: {node_id}")
        elif follower is not None:
            follower.player.set_volume(float(volume))
        return self.get_state()

    def apply_preset(
        self,
        preset_id: str,
        swap_2_1: Optional[bool] = None,
        woofer_lp_hz: Optional[float] = None,
    ) -> Dict[str, Any]:
        with self._lock:
            if self._mode != "lead" or self._leader is None:
                self._start_mode_locked("lead")
            assert self._leader is not None
            leader = self._leader
        leader.apply_preset(preset_id, swap_2_1=swap_2_1, woofer_lp_hz=woofer_lp_hz)
        return self.get_state()

    def save_custom_preset(self, name: str) -> Dict[str, Any]:
        with self._lock:
            if self._mode != "lead" or self._leader is None:
                self._start_mode_locked("lead")
            assert self._leader is not None
            leader = self._leader
        leader.save_custom_preset(name)
        return self.get_state()

    def delete_custom_preset(self, name: str) -> Dict[str, Any]:
        with self._lock:
            if self._leader is not None:
                self._leader.delete_custom_preset(name)
        return self.get_state()


def _resolve_cli_device(spec: Optional[str]) -> Optional[int]:
    if spec is None:
        return None
    s = str(spec).strip()
    if not s:
        return None
    try:
        return int(s)
    except ValueError:
        pass
    needle = s.lower()
    for dev in list_output_devices(reinit=False):
        if needle in dev["name"].lower():
            return int(dev["id"])
    logger.warning("Audio device matching '%s' not found; using system default.", spec)
    return None


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        prog="syncmesh",
        description="SyncMesh PC Client — Synchronized Multi-Speaker Audio & Real-Time DSP",
    )
    parser.add_argument("--mode", choices=("follow", "lead"), default="follow", help="Initial mode (default: follow)")
    parser.add_argument("--port", type=int, default=8765, help="Local Web UI HTTP port (default: 8765)")
    parser.add_argument("--host", default="127.0.0.1", help="Local Web UI bind host (default: 127.0.0.1)")
    parser.add_argument("--leader-ip", default=None, help="Auto-connect to Leader IP in follow mode")
    parser.add_argument("--name", default=None, help="Speaker / PC display name (default: hostname)")
    parser.add_argument("--device", default=None, help="Output audio device ID or partial name (e.g. 'NR-4017')")
    parser.add_argument("--no-browser", action="store_true", help="Do not auto-open the Web UI in browser")
    parser.add_argument("--log-level", default="INFO", help="Logging level (DEBUG, INFO, WARNING)")
    args = parser.parse_args(argv)

    logging.basicConfig(
        level=getattr(logging, str(args.log_level).upper(), logging.INFO),
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )

    device_id = _resolve_cli_device(args.device)
    controller = AppController(
        mode=args.mode,
        device_name=args.name,
        selected_device_id=device_id,
        auto_start=True,
    )

    if args.mode == "follow" and args.leader_ip:
        controller.connect_leader(args.leader_ip, CONTROL_PORT)

    url = f"http://{args.host}:{args.port}"
    print(f"SyncMesh PC Client running ({args.mode.upper()} mode) -> {url}", flush=True)
    print(f"Local IPs: {', '.join(get_local_ipv4_addresses())}", flush=True)

    stop_event = threading.Event()

    def _handle_sig(_signum: int, _frame: Any) -> None:
        stop_event.set()

    try:
        signal.signal(signal.SIGINT, _handle_sig)
        signal.signal(signal.SIGTERM, _handle_sig)
    except Exception:
        pass

    server = None
    try:
        from syncmesh.web_ui import start_web_server

        sig = inspect.signature(start_web_server)
        kwargs: Dict[str, Any] = {}
        if "host" in sig.parameters:
            kwargs["host"] = args.host
        if "port" in sig.parameters:
            kwargs["port"] = args.port
        if "open_browser" in sig.parameters:
            kwargs["open_browser"] = not args.no_browser

        server = start_web_server(controller, **kwargs)
        if not args.no_browser and "open_browser" not in sig.parameters:
            threading.Timer(0.5, lambda: webbrowser.open(url)).start()

        # Keep main thread alive while daemon web_ui server serves requests
        while not stop_event.is_set():
            stop_event.wait(0.5)
    except KeyboardInterrupt:
        pass
    finally:
        print("\nShutting down SyncMesh PC Client...", flush=True)
        if server is not None:
            try:
                server.shutdown()
                server.server_close()
            except Exception:
                pass
        controller.shutdown()

    return 0


if __name__ == "__main__":
    raise SystemExit(main())

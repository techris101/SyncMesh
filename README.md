# SyncMesh

**SyncMesh** is a lightweight, cross-platform multi-speaker audio synchronization and real-time spatial DSP system for **Android (Kotlin + Jetpack Compose)** and **Windows PC (Python 3 + SciPy/NumPy)**.

Stream one untouched 48 kHz stereo PCM16 audio feed over local Wi-Fi or a phone hotspot from a **LEAD** device to itself and one or more **FOLLOW** devices—each outputting to its own paired Bluetooth speaker—with live, click-free per-speaker spatial routing, crossover, phase alignment, sync delay compensation, and 10-band EQ.

---

## Primary Hardware Profile
- **Android Lead/Follow:** Tecno Spark 40 (Android 15 / API 35)
- **Windows PC Lead/Follow:** F47BlackBird (Intel Celeron N4120, 4 GB RAM, 64-bit, <60 MB RAM footprint)
- **Primary 2.1 Test Pair:**
  - **NR-4017** (compact stereo soundbar, 2×52mm drivers) — handles `WIDE_360` mids, vocals, and highs (`HP 130 Hz`)
  - **BoomBest** (woofer + upper drivers) — handles `MONO_SUM` sub-bass & punch (`HP 40 Hz`, `LP 250 Hz` adjustable)

---

## Monorepo Layout
- [`/protocol/SPEC.md`](protocol/SPEC.md) — Wire protocol (`SM01`), UDP discovery (47470), TCP control/NTP sync/live DSP (47471), UDP audio framing (47472), and exact RBJ biquad equations.
- [`/pc-client/`](pc-client/) — Ultra-lightweight Windows Python 3 client (`sounddevice`, `numpy`, `scipy.signal.sosfilt`, stdlib `http.server` web UI at `http://localhost:8765`, PowerShell setup + firewall script, automated loopback test).
- [`/android-app/`](android-app/) — Native Kotlin + Jetpack Compose Android app (`minSdk 29`, `targetSdk 35`) with zero-allocation Float32 biquad DSP, Foreground Service, Speaker Control Deck, and One-Tap Room Presets.
- [`/.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml) — GitHub Actions CI (`ubuntu-latest`, JDK 17) that runs unit tests, builds `SyncMesh-debug.apk`, and publishes it as a workflow artifact.

---

## Quick Start (Windows PC Client)

1. Run setup (creates `.venv`, installs prebuilt wheels, adds Windows Defender Firewall rules):
   ```powershell
   cd pc-client
   powershell -ExecutionPolicy Bypass -File .\setup.ps1
   ```
2. Launch the SyncMesh PC Client (opens `http://localhost:8765`):
   ```powershell
   .\.venv\Scripts\python.exe app.py
   ```

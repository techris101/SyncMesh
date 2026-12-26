# SyncMesh Protocol & DSP Specification (`SM01`)

SyncMesh synchronizes multi-speaker audio playback across heterogeneous LAN / mobile hotspot devices (Android & Windows) using a single leader-clocked stereo PCM16 stream and identical real-time Float32 DSP chains on every playback node.

---

## 1. Network Ports & Transport

| Port  | Transport | Direction            | Purpose                                         |
|-------|-----------|----------------------|-------------------------------------------------|
| 47470 | UDP       | Leader -> Broadcast  | Auto-discovery beacon (1 Hz)                    |
| 47471 | TCP       | Bidirectional        | Control, NTP-style clock sync, live DSP updates |
| 47472 | UDP       | Leader -> Followers  | Timestamped 48 kHz stereo PCM16 audio frames    |

---

## 2. Discovery Beacon (UDP Port 47470)

Every `1000 ms`, the Leader broadcasts a UTF-8 JSON datagram to `255.255.255.255:47470` (and active interface subnet broadcast addresses):

```json
{
  "type": "BEACON",
  "name": "Tecno Spark 40",
  "tcp_port": 47471,
  "udp_port": 47472,
  "sample_rate": 48000,
  "channels": 2
}
```

Followers bind `0.0.0.0:47470` (`SO_REUSEADDR`) to auto-discover the Leader's IPv4 address from the datagram source address, with manual IP entry as fallback.

---

## 3. Control, Clock Sync & Live DSP (TCP Port 47471)

All messages are UTF-8 JSON objects delimited by `\n` (LF). Unknown fields and unknown `type` values MUST be ignored for forward compatibility.

### 3.1 `HELLO` (Follower -> Leader, on connect)
```json
{
  "type": "HELLO",
  "name": "F47BlackBird (NR-4017)",
  "platform": "windows",
  "udp_port": 47472
}
```
- `platform`: `"windows"` or `"android"`
- `udp_port`: optional (defaults to `47472`). Leader sends UDP audio packets to `(peer_ip, udp_port)`.

### 3.2 `PING` / `PONG` (NTP-Style 4-Timestamp Clock Sync)
All timestamps are **monotonic milliseconds** (`int64`, e.g., `time.perf_counter_ns() // 1_000_000` on Windows, `System.nanoTime() / 1_000_000L` on Android) so wall-clock adjustments never disturb sync.

1. Follower records `t1` and sends:
   ```json
   {"type": "PING", "seq": 1, "t1": 18422010}
   ```
2. Leader immediately records receive time `t2` and send time `t3` on Leader's monotonic clock and replies:
   ```json
   {"type": "PONG", "seq": 1, "t1": 18422010, "t2": 910440, "t3": 910441}
   ```
3. Follower records receive time `t4` and computes:
   - Round-trip time: $\text{rtt} = (t_4 - t_1) - (t_3 - t_2)$
   - Clock offset (Follower minus Leader):
     $$\text{clock\_offset} = \frac{(t_1 - t_2) + (t_4 - t_3)}{2}$$
4. Follower locks immediately during the initial 5-ping startup burst (selecting the minimum-RTT estimate). After lock, RTT outliers (`rtt > min_rtt + 25 ms`) are rejected and `clock_offset` is smoothly slewed toward the minimum-RTT cluster (`alpha = 0.10`, clamped to `±1.5 ms` per update unless drift exceeds `200 ms`) to eliminate Wi-Fi queuing step-jumps.

### 3.3 `SET_DELAY` (Leader -> Follower)
```json
{"type": "SET_DELAY", "delay_ms": 0}
```
- `delay_ms`: `-300` to `+300` ms (compensates for Bluetooth codec/speaker latency differences).

### 3.4 `SET_VOLUME` (Leader -> Follower)
```json
{"type": "SET_VOLUME", "volume": 1.0}
```
- `volume`: `0.0` to `1.0` linear gain.

### 3.5 `PLAY_STATE` (Leader -> Follower)
```json
{"type": "PLAY_STATE", "playing": true}
```
- When `playing` is `false`, nodes flush pending queued audio and output silence without disconnecting.

### 3.6 `SET_DSP` (Leader -> Follower, or applied locally on Leader)
```json
{
  "type": "SET_DSP",
  "channel_mode": "STEREO",
  "stereo_width": 1.0,
  "invert_phase": false,
  "eq_gains_db": [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
  "hp_hz": 0,
  "lp_hz": 0,
  "limiter": true
}
```
- `channel_mode`: `"STEREO" | "LEFT_ONLY" | "RIGHT_ONLY" | "MONO_SUM" | "WIDE_360"`
- `stereo_width`: `0.0` to `2.0` (used by `WIDE_360`)
- `invert_phase`: `bool` (multiplies audio by `-1.0` for phase alignment)
- `eq_gains_db`: 10 floats (`-12.0` to `+12.0` dB) at `[31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]` Hz
- `hp_hz`: 2nd-order Butterworth High-Pass cutoff in Hz (`0` = bypassed)
- `lp_hz`: 2nd-order Butterworth Low-Pass cutoff in Hz (`0` = bypassed)
- `limiter`: enables smooth `tanh` soft-clip limiter

### 3.7 `CALIBRATE` / `CALIBRATE_ACK` (Acoustic Latency & Loudness Calibration)
Leader can trigger calibrated test signals on a Follower (bypassing the jitter buffer and EQ/crossover DSP, while applying the hardware resampler and current speaker volume):

- **Chirp** (Leader -> Follower):
  ```json
  {"type": "CALIBRATE", "action": "chirp", "duration_ms": 250, "freq_start": 300, "freq_end": 3500, "gain": 0.7}
  ```
  Follower plays a cosine-tapered linear chirp at 48 kHz and immediately replies:
  ```json
  {"type": "CALIBRATE_ACK", "action": "chirp", "play_at_local_ms": 18422500, "leader_est_ms": 910930}
  ```
- **Tone** (Leader -> Follower):
  ```json
  {"type": "CALIBRATE", "action": "tone", "freq_hz": 1000.0, "duration_ms": 300, "gain": 0.5}
  ```
  Follower plays a Hann-tapered sine tone and immediately replies:
  ```json
  {"type": "CALIBRATE_ACK", "action": "tone", "freq_hz": 1000.0, "play_at_local_ms": 18422900, "leader_est_ms": 911330}
  ```
- **Stop** (Leader -> Follower):
  ```json
  {"type": "CALIBRATE", "action": "stop"}
  ```
  Follower clears any queued calibration signal and resumes normal stream playback.

---

## 4. Audio Stream Binary Packet Format (UDP Port 47472)

Each UDP packet consists of a 16-byte `SM01` header followed by `N * 4` bytes of interleaved stereo PCM16 audio (`N` in `[60..960]` stereo frames at 48,000 Hz). Leaders transmit **5 ms sub-MTU packets** by default (**976 bytes total** = 16 B header + 960 B payload, strictly under the 1472 B Wi-Fi UDP MTU for **zero IP fragmentation**); receivers also accept legacy 20 ms packets (**3856 bytes** = 960 frames).

| Offset | Size           | Type              | Description                                                      |
|--------|----------------|-------------------|------------------------------------------------------------------|
| `0`    | 4 B            | ASCII bytes       | Magic `"SM01"` (`0x53 0x4D 0x30 0x31`)                           |
| `4`    | 4 B            | `uint32` (BE)     | Monotonically increasing frame sequence number                   |
| `8`    | 8 B            | `int64` (BE)      | `play_at_leader_ms` — target Leader monotonic timestamp (ms)     |
| `16`   | `960 B` (var)  | `int16` LE stereo | Default 240 stereo frames × 2 ch × 2 B = 5.0 ms @ 48 kHz (supports `60..960` frames) |

- Leader schedules `play_at_leader_ms = leader_now_ms + 250` (250 ms jitter buffer lead time) and advances by exact `5.0 ms` per packet while streaming.
- Every playback node (Leader local output with `clock_offset = 0`, and every Follower) computes:
  $$\text{expected\_leader\_ms} = \text{local\_now\_ms} - \text{clock\_offset} - \text{delay\_ms}$$
- Nodes track `playhead_leader_ms` against `expected_leader_ms` using a continuous adaptive PLL (`±8 ms` bit-exact deadband, up to `±0.4%` smooth pitch-inaudible rate correction between `8..120 ms`, and crossfade-resync only if `|err| > 150 ms`) plus 5 ms cosine fade-out/fade-in micro-PLC on genuine packet loss.

---

## 5. Real-Time Float32 DSP Chain

Every node converts PCM16 stereo -> Float32 `[-1.0, 1.0]` (`sample / 32768.0`), runs stages 1–5 locally, and converts back to PCM16 (`round(clamp(y, -1.0, 1.0) * 32767.0)`).

### Stage 1: Channel Routing & Spatial Width
- `STEREO`: $L' = L,\; R' = R$
- `LEFT_ONLY`: $L' = L,\; R' = L$
- `RIGHT_ONLY`: $L' = R,\; R' = R$
- `MONO_SUM`: $M = 0.5(L + R);\; L' = M,\; R' = M$
- `WIDE_360`: $M = 0.5(L + R),\; S = 0.5(L - R) \cdot w$ ($w \in [0, 2]$); $L' = M + S,\; R' = M - S$

### Stage 2: Phase Alignment
- If `invert_phase == true`: $L' = -L',\; R' = -R'$

### Stage 3: Crossover + 10-Band RBJ Biquad EQ ($f_s = 48000\text{ Hz}$)
All biquads use the normalized transfer function:
$$H(z) = \frac{(b_0/a_0) + (b_1/a_0) z^{-1} + (b_2/a_0) z^{-2}}{1 + (a_1/a_0) z^{-1} + (a_2/a_0) z^{-2}}$$

With $\omega_0 = \frac{2\pi f_0}{f_s}$, $c = \cos\omega_0$, $s = \sin\omega_0$:

1. **2nd-Order Butterworth High-Pass (`hp_hz > 0`, $Q = \frac{1}{\sqrt{2}}$):**
   $$\alpha = \frac{s}{2Q},\quad b_0 = \frac{1+c}{2},\; b_1 = -(1+c),\; b_2 = \frac{1+c}{2},\; a_0 = 1+\alpha,\; a_1 = -2c,\; a_2 = 1-\alpha$$

2. **2nd-Order Butterworth Low-Pass (`lp_hz > 0`, $Q = \frac{1}{\sqrt{2}}$):**
   $$\alpha = \frac{s}{2Q},\quad b_0 = \frac{1-c}{2},\; b_1 = 1-c,\; b_2 = \frac{1-c}{2},\; a_0 = 1+\alpha,\; a_1 = -2c,\; a_2 = 1-\alpha$$

3. **10-Band RBJ Peaking EQ ($f_0 \in [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]\text{ Hz}$, $Q = 1.41$, $G \in [-12, +12]\text{ dB}$):**
   $$A = 10^{G/40},\quad \alpha = \frac{s}{2Q}$$
   $$b_0 = 1 + \alpha A,\; b_1 = -2c,\; b_2 = 1 - \alpha A,\; a_0 = 1 + \frac{\alpha}{A},\; a_1 = -2c,\; a_2 = 1 - \frac{\alpha}{A}$$
   Bands with $|G| < 0.01\text{ dB}$ are bypassed.

Filter states (`zi` / Direct Form II Transposed `z1`, `z2`) are preserved across consecutive 20 ms frames. Whenever DSP settings change, the engine computes both the outgoing and incoming filter/routing paths for one 20 ms frame and blends them using a raised-cosine crossfade $\alpha[n] = 0.5\left(1 - \cos\frac{\pi n}{959}\right)$ for click-free, pop-free transitions.

### Stage 4: Smooth Volume Gain
Linear volume gain is ramped smoothly over 1 frame (20 ms) from the previous volume to the target volume.

### Stage 5: Soft-Clip Limiter (`tanh`)
With threshold $T = 0.8$:
$$y(x) = \begin{cases} x & |x| \le T \\ \operatorname{sgn}(x)\left(T + (1-T)\tanh\left(\frac{|x|-T}{1-T}\right)\right) & |x| > T \end{cases}$$
$C^1$-continuous at $|x| = T$, transparent below $-1.94\text{ dBFS}$, asymptotically bounded to $(-1.0, +1.0)$.

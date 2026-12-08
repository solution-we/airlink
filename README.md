# AirLink — Android → Android relay → Windows streaming for mobile gamers

Free, open-source, no accounts, no cloud. Phone A (gaming, SIM, hotspot) streams its screen and audio; Phone B (no SIM, joined to A's hotspot, USB-tethered to the PC) relays the encoded packets untouched; the PC decodes, shows the live screen and gives OBS a clean window to capture.

```
 Phone A  (Sender)                Phone B  (Relay)                    Windows PC (Receiver)
 MediaProjection ─► HW MediaCodec  Wi-Fi client of A's hotspot         USB tethering network
 + game audio / mic ─► UDP ───────►  verifies MAC, forwards bytes ───► UDP ─► reassemble ─► ffmpeg decode ─► window ─► OBS
        ▲  hotspot Wi-Fi                 (no decode / no re-encode)        │
        └──────────── NACK · feedback · ping · control ◄── via relay ◄─────┘
 QR (shown on PC):  airlink://pair?…  =  Phone B's hotspot-side IP + port + one-time token + session id + expiry
```

## Status — read this first

| Part | State |
|---|---|
| Wire protocol, MAC auth, key derivation (Kotlin **and** C#, byte-identical) | ✅ built & tested here |
| Relay engine (forwarding, replay/forgery rejection, pairing expiry, reconnect/resume) | ✅ built & tested over real sockets |
| Loss recovery (NACK + key-frame request), frame reassembly | ✅ tested: 300/300 frames intact at 3 % and 10 % packet loss |
| Adaptive Maximum controller (bitrate AIMD, profile ladder, thermal clamp) | ✅ tested against a simulated varying link |
| QR encoder (dependency-free) | ✅ decoded by ZBar and OpenCV (verified on hundreds of codes) |
| FFmpeg decoder wrapper (H.264, HEVC → BGRA) | ✅ tested on real streams; 143 fps @1080p, 85 fps @1440p software on a single shared VM core |
| Android Sender/Relay **logic** (capture, encoder, audio, link, services) | ✅ compiles against the real Android 34 API; ⚠️ **never run on a phone** |
| Android Compose UI, CameraX/ZXing scanner | ⚠️ written, **not compiled** (no SDK/Maven access where this was built) — CI builds it |
| Windows WPF app, installer | ⚠️ written, **not compiled or run** (WPF needs Windows) — CI builds it |
| AV1, 90/120/144 FPS, native resolution, your phones' hotspot+USB-tether behaviour | ❓ **unverified until tested on your devices** (see `docs/TESTING.md`) |

I did not claim anything above that was not run. Expect a first-compile fix or two in the UI layers on CI, and expect device-specific surprises; `docs/TESTING.md` is the checklist.

## Build

*Everything is built by GitHub Actions* (`.github/workflows/build.yml`): push the repo to GitHub → Actions → artifacts **airlink-apks** (sender + relay, debug-signed so they install directly) and **airlink-windows** (`AirLink-Setup.exe` + portable folder).

Locally:
* **Android**: JDK 17 + Android SDK 34 → `cd android && ./gradlew :sender:assembleDebug :relay:assembleDebug` → `*/build/outputs/apk/debug/*.apk`. Install both APKs (Sender on Phone A, Relay on Phone B; enable "install unknown apps").
* **Windows**: .NET 8 SDK (+ Inno Setup 6 for the installer) → `pwsh tools/build-windows.ps1`. The script downloads an LGPL ffmpeg build, publishes a self-contained win-x64 app, and builds `windows/installer/Output/AirLink-Setup.exe`.
* **Tests (Linux/macOS/WSL)**: `tools/test-all.sh` (needs kotlinc, dotnet 8, ffmpeg, zbar-tools, opencv-python-headless).

## Use

1. **Phone A**: turn on Wi-Fi hotspot. Install *AirLink Sender*.
2. **Phone B** (no SIM needed): join Phone A's hotspot, plug into the PC by USB, enable **USB tethering**, open *AirLink Relay* → **Start**. Disable battery optimisation for it (button in the app). All four rows turn green as things come up.
3. **PC**: open *AirLink Receiver*. It finds Phone B over USB and shows a QR code (valid 2 minutes).
4. **Phone A**: *Scan QR code* → allow screen capture → play. The PC window shows Phone A's screen, with the stats overlay on **F9**.
5. **OBS**: see `docs/OBS.md` (Window Capture on "AirLink Output", **F10** = clean output).

PC internet keeps working through Phone B's USB tethering. Reconnects (hotspot blip, USB re-plug, app restart on the PC) resume without rescanning while the session is alive (15 min idle limit).

## Design decisions (and why)

* **Relay listens, nothing initiates toward the PC.** USB tethering NATs the PC behind Phone B, so Phone A cannot dial the PC. The QR therefore carries Phone B's *hotspot-side* address; the PC reaches Phone B over the USB network (its default gateway), registers its UDP port and receives forwarded datagrams. The relay's control port binds to the USB interface only, so hotspot clients cannot touch it.
* **Auth, not encryption.** Every datagram has an 8-byte HMAC-SHA256 tag keyed per session (derived from the QR token + both sides' fresh nonces). The relay drops anything unauthenticated, from the wrong source, or replayed; tokens expire after 120 s for first pairing. Video is **not** encrypted — it relies on the WPA2/3 hotspot and USB cable. Documented limitation.
* **Codec policy.** Auto = hardware HEVC, else hardware H.264. AV1 is manual-only (offered only if the phone reports an encoder) because AV1 phone encoders are young and untested here. Every resolution/FPS offered is confirmed through `MediaCodec`'s own capability queries; nothing is advertised on faith.
* **Decoder = bundled ffmpeg (LGPL)** in low-latency mode, hardware decode first (D3D11VA/DXVA), automatic software fallback. A pipe to a child process is simple and robust; an in-process libavcodec/D3D11 path would shave a little latency and is the obvious next optimisation. Audio is raw PCM (48 kHz stereo, 5 ms packets): no codec latency, ~1.5 Mbit/s.
* **Recovery**: sender keeps a retransmit cache; receiver NACKs only fragments proven missing; frames that cannot be completed in 70 ms are skipped and a key frame is requested — latency never accumulates in a queue.
* **No FEC yet.** NACK retransmission is fast on a sub-5 ms LAN path; on a very lossy hotspot, XOR/Reed-Solomon FEC would help. Not implemented.
* **No native OBS plugin.** Window Capture of a dedicated, clean window is the supported integration (no paid plugin needed). NDI/Spout/virtual-camera output are possible future work.

## Layout

```
android/protocol   pure-Kotlin: wire format, crypto, packetizer, adaptive engine, relay engine, net discovery (+ tests)
android/sender     Phone A app: MediaProjection, MediaCodec, AudioPlaybackCapture, link, adaptive, Compose UI
android/relay      Phone B app: foreground service supervising Wi-Fi + USB interfaces, Compose UI
windows/AirLink.Core         C#: wire format, reassembler, receiver session, QR encoder, relay discovery
windows/AirLink.Receiver     WPF app (decoder, audio, window, OBS clean mode)
windows/AirLink.Core.Tests, AirLink.E2E, AirLink.DecoderCheck    dependency-free test programs
protocol-vectors   reference bytes produced by Kotlin and verified by C#
tools, docs, .github
```

Licences: AirLink is yours to license (e.g. MIT). Dependencies: ZXing core (Apache-2.0), AndroidX/Compose (Apache-2.0), FFmpeg LGPL build (LGPL-2.1+, shipped unmodified as a separate executable with its licence file). No telemetry, no network access beyond the local USB/hotspot links.

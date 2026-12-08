# Testing

## Automated (no phones, no Windows) — `tools/test-all.sh`
Kotlin protocol/relay/adaptive (20) · C# core incl. Kotlin cross-vectors (16) · QR vs ZBar+OpenCV · Kotlin relay + phone-sender simulator ↔ C# receiver over real sockets with 0/3/10 % loss · FfmpegDecoder on real H.264/HEVC. CI runs the same.

Real defects these caught during development (kept as regression tests): retransmit flag invalidating the MAC; audio packet size over the MTU budget; QR mask selection missing the finder-pattern penalty; spurious NACKs on a clean link; ffmpeg `+nobuffer` silently dropping frames on piped input; one-frame parser latency (fixed with AUDs); warm-up queue flush.

## What only your devices can answer (please run these and send me the numbers)
1. **Network path (do this first).** Phone B: join A's hotspot, USB-tether the PC. Relay app: all rows green? PC finds relay, QR scans, `Streaming` appears. If not, send relay "Network interfaces" line + phone models/Android versions.
2. **Sustained throughput/latency.** Overlay (F9): note RTT, jitter, loss, bitrate over 10 min of gameplay at the highest quality; with the phones 1 m and 5 m apart.
3. **Capabilities.** Sender → Diagnostics shows what the encoder confirmed (codecs, ladder). Try each resolution/FPS/codec in Manual and note which really deliver the claimed FPS (sender "FPS x / y").
4. **Audio.** Game audio + mic; A/V sync in OBS recording (clap test); note games that stay silent.
5. **Soak.** 60+ min with the screen rotating, hotspot toggled off/on, USB unplugged/replugged, PC receiver restarted. Report anything that doesn't recover on its own.
6. **Thermals/battery** on Phone A and B (relay should be nearly idle: expect a few % CPU at 30 Mbit/s).

Do not treat 120 FPS, native resolution, AV1 or HEVC as supported on a phone until step 3 shows it on that phone.

# Troubleshooting

**PC says "Relay not found"** — Phone B must show *USB tethering is on* (relay app). Check the Diagnostics panel (Settings) for "Gateways probed". Windows Firewall: the installer adds an inbound UDP rule for AirLink.exe; if you run the portable build, allow it when prompted. Unplug/replug USB and toggle tethering. Try another cable (some are charge-only).

**Relay app: "USB tethering is on" stays red** — interface names recognised: `rndis*`, `usb*`, `ncm*`, `eth*`. Look at "Network interfaces:" at the bottom of the relay screen and report names that are missing.

**Some phones turn off Wi-Fi or refuse USB tethering while connected to a hotspot** — this is OEM-specific and is the #1 risk of this architecture; I could not test it. If Phone B cannot be Wi-Fi client and USB-tether source at once, this design cannot work on that phone; use another Phone B, or a PC with its own Wi-Fi adapter (a relay-less direct mode is not implemented).

**Phone A "Relay not answering"** — Phone B must be joined to *Phone A's* hotspot (same subnet as the address in the QR) and the relay app must be running (green). Some hotspots enable *client isolation* — disable it if your phone exposes the option.

**QR expired** — codes last 2 minutes. Click *New code*.

**Black video / "ffmpeg not found"** — reinstall, or run `tools\fetch-ffmpeg.ps1`. Un-tick *Hardware video decoding* if your GPU driver misbehaves (AirLink also falls back automatically).

**No game audio** — Android lets apps opt out of capture (and DRM/protected content is silent). Some games block it. Not bypassed by design. Microphone: grant the permission and enable *Send microphone*.

**Stuttering / quality drops** — watch the overlay (F9): Loss % and RTT high → hotspot Wi-Fi congestion (use 5 GHz, keep phones close). "Phone is hot" message → thermal throttling; the adaptive engine lowers quality on purpose. Decode ms near the frame time → lower the resolution or use Manual mode.

Logs: `%LOCALAPPDATA%\AirLink\airlink.log` (PC); Sender → Diagnostics; Relay → bottom of the screen.

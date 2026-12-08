# OBS Studio setup

No plugin needed.
1. Start AirLink Receiver and get Phone A streaming.
2. OBS → **Sources → + → Window Capture**.
   * Window: `[AirLink.exe] AirLink Output`
   * Capture Method: **Windows 10 (1903 and up)** (if you see black, try *Windows Graphics Capture* ↔ *BitBlt*)
   * Capture Cursor: off · Client Area: on
3. In AirLink press **F10** (Clean output): every control disappears, the client area is only the phone screen. Resize the window to the phone's aspect ratio (it auto-fits on connect) and use *Source → Transform → Fit to screen* in OBS. For highest quality make the AirLink window at least as large as the phone stream (e.g. 1920×1080) so OBS never upscales.
4. Audio: **Sources → + → Application Audio Capture** → `AirLink.exe` (OBS 28+), or capture the playback device. AirLink's own Volume/Mute only affect what you hear (and what Application Audio Capture sees).
5. Lip-sync: video is displayed immediately; audio is buffered ~40 ms. If audio leads or trails, nudge *Audio delay* in AirLink Settings, or OBS → Advanced Audio Properties → Sync Offset.
6. Stats overlay (F9) is drawn in the window — hide it before capturing.

# AirLink wire protocol v1

All integers big-endian. One UDP datagram = one packet. Max datagram 1240 bytes (32 header + ≤1200 payload + 8 MAC).

```
0  u8  magic 0xA7        16 u16 fragIdx        28 u16 payloadLen
1  u8  type              18 u16 fragCount      30 u16 reserved (0)
2  u8  flags (bit0 key)  20 i64 ptsUs (sender CLOCK_MONOTONIC, µs)
3  u8  aux               32.. payload          then 8-byte MAC
4  u32 session id
8  u32 seq (per type; video/audio counters independent)
12 u32 frameId (video)
```
Types: 1 VIDEO · 2 AUDIO · 3 CONFIG · 4 HELLO · 5 HELLO_ACK · 6 FEEDBACK · 7 NACK · 8 CONTROL · 9 PING · 10 PONG · 11 BYE.

**MAC** = first 8 bytes of HMAC-SHA256(key, header‖payload). HELLO/HELLO_ACK use `tokenKey = HMAC(token,"airlink/hello/v1")`; everything after uses `sessionKey = HMAC(token,"airlink/session/v1" ‖ session ‖ senderNonce ‖ relayNonce)`.
Retransmissions are byte-identical copies (MAC stays valid); receivers de-duplicate by (frameId, fragIdx).

**Pairing**: QR = `airlink://pair?v=1&h=<relay hotspot ip>&p=<port>&s=<session hex8>&t=<token hex32>&e=<expiry epoch s>`.
Sender → relay `HELLO{senderNonce[8]}`; relay → sender `HELLO_ACK{relayNonce[8]}`; relay tells the PC `ESTABLISHED sn=… rn=…` so the PC derives the same key. A HELLO is accepted if: valid token MAC, not within 120 s expiry (first pairing) / 15 min idle (resume), nonce never seen. Re-HELLO with a fresh nonce re-keys the session (used for reconnects).

**Payloads**
* VIDEO: Annex-B (H.264/HEVC) or OBU (AV1) access unit fragments; key frames carry SPS/PPS/VPS inline.
* AUDIO: 960 bytes = 5 ms of 48 kHz stereo PCM16-LE. (10 ms would exceed the 1200-byte payload limit.)
* CONFIG (20 B): configId u16, codec u8 (1 H.264, 2 HEVC, 3 AV1), rotation u8, width u16, height u16, fps u16, bitrateKbps u32, audioRate u32, audioChannels u8, audioFlags u8. Re-sent every second and on any change.
* FEEDBACK (20 B, PC→phone every 500 ms): lossPermille u16, jitterµs u32, rxKbps u32, rttµs u32, framesDropped u16, decodeMs×10 u16.
* NACK: repeated (frameId u32, fragIdx u16). PING/PONG: 8-byte sender-echoed timestamp.
* CONTROL: `1` keyframe · `2,mode,w u16,h u16,fps u16,kbps u32,codec` set quality (mode 0 adaptive/1 manual) · `3,on` mute · `4,on` mic.

**Relay control (TCP, USB side, text lines)**: `OPEN session=… token=… ttl=… udp=…` → `OK hotspot=… port=… usbip=… fb=…`; events `ESTABLISHED`, `SENDER_LOST`, `EXPIRED`, `STATS …`; `CLOSE`.
Default ports: control 48099/tcp (USB side only), data 48100/udp (Wi-Fi side), feedback 48101/udp (USB side).

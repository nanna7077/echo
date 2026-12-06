# Echo

An end-to-end encrypted, peer-to-peer voice and shared-music companion for Android.

- **Author**: [nannan.in](https://nannan.in)
- **Repository**: [github.com/nanna7077/echo](https://github.com/nanna7077/echo)

## Features

- **Three E2EE Transports**:
  - **Bluetooth RFCOMM** with ephemeral ECDH (P-256) + AES-256-GCM encryption
  - **Wi-Fi / Hotspot LAN** with mDNS (NSD) auto-discovery and ECDH + AES-256-GCM
  - **Mobile Data / Internet** via STUN UDP hole-punching, TLS MQTT signaling with hashed room topics, and automatic **E2EE relay fallback** when carrier NAT blocks direct UDP
- **MITM Verification**: Transcript-bound ECDH key derivation + 4-emoji **Safety Fingerprint** (`KEY // ...`) displayed on both devices
- **Opus Voice Engine**: 48 kHz mono Opus VoIP codec (Concentus) with 150 Hz high-pass filter, RMS noise gate, speaker-echo suppression, live speaking indicators, and a pre-call **Opus loopback mic check**
- **Shared Music & Controls**: Live Now Playing metadata sync, remote playback controls (`Play/Pause`, `Next`, `Prev`), and Spotify Jam / track link sharing
- **Live UX**: Live RTT ping badge, auto-reconnect on drop, rich foreground notification actions (`Mute`, `Pause/Play Peer`, `Disconnect`), and Android 16 / Samsung One UI Live Notification support

## Building

Requires Android SDK (API 35) and JDK 17 or 21:

```bash
gradle assembleDebug
```

For a signed release build, set `ECHO_KEYSTORE_PATH` (optional, defaults to `~/.android/echo-release.jks`), `ECHO_STORE_PASSWORD`, `ECHO_KEY_ALIAS`, and `ECHO_KEY_PASSWORD` via environment variables or Gradle properties, then run:

```bash
gradle assembleRelease
```

# Google Play Store Publishing Checklist for Echo

## 1. Build the Signed `.aab` (Android App Bundle)

Google Play requires a signed `.aab` (not `.apk`). Your release keystore already exists at `~/.android/echo-release.jks`.

Run with JDK 21 (`~/Android/jdk-21`) and your keystore credentials:

```bash
export JAVA_HOME="$HOME/Android/jdk-21"
export ECHO_STORE_PASSWORD="your-store-password"
export ECHO_KEY_ALIAS="your-key-alias"
export ECHO_KEY_PASSWORD="your-key-password"

gradle bundleRelease
```

Output bundle:
`app/build/outputs/bundle/release/app-release.aab`

Verify it is signed:
```bash
jarsigner -verify app/build/outputs/bundle/release/app-release.aab
```

> **Note:** On Google Play Console, enable **Play App Signing** (recommended) and upload `app-release.aab` — your `echo-release.jks` will serve as your upload key.

---

## 2. Store Listing Copy

- **App name:** `Echo`
- **Short description (77/80 chars):**
  `E2EE peer-to-peer voice & shared music over Bluetooth, Wi-Fi, or Mobile Data.`
- **Full description:**
  ```text
  Echo is an end-to-end encrypted, peer-to-peer voice and shared-music companion for Android. Talk directly with a friend over Bluetooth, Wi-Fi / Hotspot LAN, or Mobile Data while sharing live track status, remote playback controls, and Spotify Jam / track links.

  KEY FEATURES
  • Three E2EE Transports:
    - Bluetooth RFCOMM with ephemeral ECDH (P-256) + AES-256-GCM
    - Wi-Fi / Hotspot LAN with mDNS (NSD) auto-discovery
    - Mobile Data / Internet with STUN UDP hole-punching, TLS MQTT signaling (hashed room topics), and automatic E2EE relay fallback
  • MITM Verification:
    - Transcript-bound ECDH key derivation + 4-emoji Safety Fingerprint (KEY // ...) displayed on both devices
  • Opus Voice Engine:
    - 48 kHz mono Opus VoIP codec with 150 Hz high-pass filter, RMS noise gate, speaker-echo suppression, speaking indicators, and pre-call loopback mic check
  • Shared Music & Remote Controls:
    - Live Now Playing metadata sync, remote Play/Pause/Next/Prev controls, and Spotify Jam / track link sharing
  • Live UX:
    - Live RTT ping badge, auto-reconnect, rich foreground notification controls, and Android 16 / One UI Live Notification support

  No accounts. No ads. No tracking.
  ```

---

## 3. Store Graphics Required

- **App icon:** `512 x 512` px PNG (32-bit, alpha allowed)
- **Feature graphic:** `1024 x 500` px PNG or JPG
- **Phone screenshots:** Minimum 2 screenshots (e.g., Main screen connected + Safety Fingerprint / About screen)

---

## 4. App Content & Policy Declarations (Play Console)

### Privacy Policy
- Host `PRIVACY_POLICY.md` at a public URL (e.g., `https://github.com/nanna7077/echo/blob/main/PRIVACY_POLICY.md` once pushed, or GitHub Pages / `nannan.in`).
- The **About** screen in Echo already links to `https://github.com/nanna7077/echo/blob/main/PRIVACY_POLICY.md`.

### Data Safety Form
- **Does your app collect or share any of the required user data types?**
  - **No** (for accounts, analytics, ads, or persistent storage).
  - *Note on Mobile Data transport:* If disclosing ephemeral network transit, STUN (`stun.l.google.com:19302`) sees your public IP/port transiently for NAT traversal, and TLS MQTT brokers (`broker.hivemq.com`, `broker.emqx.io`) relay end-to-end encrypted packets on SHA-256 hashed room topics without storing user profiles or call data.
- **Is all user data encrypted in transit?** Yes (ECDH P-256 + AES-256-GCM; TLS for MQTT).

### Foreground Service Declarations
Play Console requires declaring foreground service types and providing a short demonstration video (e.g., unlisted YouTube video or screen recording):
- **`microphone` (`FOREGROUND_SERVICE_MICROPHONE`)**: Keeps the live E2EE Opus voice call active when the user switches apps or locks the screen, with ongoing Mute / Disconnect notification actions.
- **`connectedDevice` (`FOREGROUND_SERVICE_CONNECTED_DEVICE`)**: Maintains the active peer-to-peer Bluetooth RFCOMM / LAN / Mobile Data transport connection in the background during a call.

### Notification Listener (`BIND_NOTIFICATION_LISTENER_SERVICE`)
- Used strictly on-device (opt-in) by `EchoMediaListenerService` to read local `MediaSession` Now Playing metadata and execute remote playback controls (`Play/Pause`, `Next`, `Prev`) requested by the connected peer.

### Target Audience & Content Rating
- **Target age group:** 13+ / General (not directed at children).
- **Content rating (IARC):** Complete questionnaire (no violence, ads, or user-generated public feeds).

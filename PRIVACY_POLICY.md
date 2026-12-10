# Privacy Policy for Echo

**Last updated:** December 2026

Echo is an open-source, peer-to-peer, end-to-end encrypted voice and shared-music companion for Android. We respect your privacy: Echo does **not** require an account, does **not** include analytics or advertising SDKs, and does **not** sell or share your data with third parties.

## 1. Data & Permissions Used

Echo requests only the permissions required for its peer-to-peer features:

- **Microphone (`RECORD_AUDIO`)**: Used solely for live voice transmission during an active Echo session (and the optional pre-call mic loopback test). Audio is encoded on-device with Opus and encrypted end-to-end using ephemeral ECDH (secp256r1) + AES-256-GCM before leaving your device. Audio is never recorded, logged, or stored on any server.
- **Bluetooth (`BLUETOOTH_CONNECT`, `BLUETOOTH`, `BLUETOOTH_ADMIN`)**: Used to discover paired devices and establish direct Bluetooth RFCOMM peer-to-peer connections.
- **Wi-Fi / Local Network (`ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`)**: Used for mDNS (NSD) local network discovery and direct TCP peer-to-peer connections over Wi-Fi or hotspot.
- **Internet (`INTERNET`, `ACCESS_NETWORK_STATE`)**: Used only when you choose the **Mobile Data** transport:
  - **STUN (`stun.l.google.com:19302`)**: Used to discover your public UDP IP/port for direct peer-to-peer NAT hole-punching.
  - **TLS MQTT Signaling (`broker.hivemq.com`, `broker.emqx.io`)**: Used to exchange encrypted session signaling and, when carrier NAT blocks direct UDP, encrypted E2EE relay packets. Room topics are derived from a SHA-256 hash of the room code, and all payloads are end-to-end encrypted.
- **Camera (`CAMERA`)**: Optional. Used solely on-device to scan Echo room QR codes. No images or video are saved or transmitted.
- **Notification Access (`NotificationListenerService`, optional)**: Used solely on-device to read local media playback metadata (track title, artist, playback state) so you can share "Now Playing" status and allow your connected peer to send remote playback controls (`Play/Pause`, `Next`, `Prev`).
- **Notifications & Foreground Service (`POST_NOTIFICATIONS`, `POST_PROMOTED_NOTIFICATIONS`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`)**: Used to keep your active voice session alive in the background with mute, media, and disconnect controls, and to notify you of shared music links from your peer.

## 2. Data Retention

Echo stores no user profiles, call history, or audio recordings. All session keys are ephemeral and discarded when a call ends.

## 3. Children's Privacy

Echo is not directed at children under 13, and we do not knowingly collect personal information from children.

## 4. Contact

If you have questions about this Privacy Policy, please open an issue at:
https://github.com/nanna7077/echo

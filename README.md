# VaultChat

**VaultChat** is a 100% Kotlin Android end-to-end encrypted (E2EE) peer-to-peer messaging and calling application built with **Jetpack Compose**, **MVVM + Clean Architecture**, **Room**, and **WebRTC**. Messages, photos, GIFs, videos, files, and voice/video calls travel directly **phone-to-phone** with **zero message or media storage on any server**.

---

## Key Highlights

- **Direct P2P Messaging & Media (Zero Server Storage):** Chats, photos, animated GIF/WebP, videos, voice notes, and documents transfer directly device-to-device over encrypted WebRTC DataChannels (`AES-256-GCM` on top of DTLS).
- **Zero-Knowledge Signaling:** Only tiny AES-256-GCM encrypted connection-status, presence, receipt, typing, and WebRTC SDP/ICE signaling packets transit bidirectional MQTT-over-WSS brokers (`broker.emqx.io` primary, with automatic `NetworkCallback` reconnect on Wi-Fi ↔ mobile data switches).
- **Direct P2P Voice & Video Calls:** HD (`1280×720`) peer-to-peer voice & video calls over WebRTC **DTLS-SRTP** with mandatory SDP fingerprint verification, numeric security code (SAS), `FLAG_SECURE` screen-capture blocking, `FLAG_KEEP_SCREEN_ON`, and single-device audio routing (Bluetooth/wired/USB headset priority).
- **Two Server-Free Identity Models:**
  - **Permanent Contacts (QR):** No phone number or email required. Each install generates a cryptographic identity backed by a **12-word recovery phrase** and encrypted **`.vcbackup`** export/import. Share or scan QR codes (`vaultchat://contact#...` / `vaultchat://scan`) to connect independently.
  - **Anonymous Encrypted Invite Rooms:**
    - **Private Room (2 users):** No room expiry, configurable disappearing message timer (`Off`, `12h`, `24h`, `7d`), clear chat for both, creator-only room deletion.
    - **Group Room (up to 12 users):** Configurable expiry (`12h`, `24h`, `7d`, `30d`), creator controls for member send permissions, member removal, and immediate room termination.

---

## Security Architecture

| Layer | Implementation |
| --- | --- |
| **Message & File Cipher** | `AES/GCM/NoPadding` (256-bit key, fresh 96-bit CSPRNG IV per message/chunk, 128-bit auth tag) |
| **Key Exchange & KDF** | **ECDH P-256 (`secp256r1`)** + **HKDF-SHA256** (pairwise permanent DM keys, room keys, per-transfer P2P file keys) |
| **Forward Secrecy (Demo / Local Ratchet)** | Signal-inspired **Double Ratchet** (`HKDF-SHA256` root/chain KDF, ephemeral P-256 DH step, immediate key zeroization) |
| **P2P Voice & Video** | WebRTC **DTLS-SRTP** (`UNIFIED_PLAN`, `MAXBUNDLE`, `ECDSA`), constant-time SHA-256 DTLS fingerprint verification, room-secret-bound 6-digit SAS code |
| **At-Rest Storage** | Encrypted Room SQLite values, `noBackupFilesDir` sealed room/profile/block-list/queue stores, and `EncryptedMediaStore` sealed with **AndroidKeyStore AES-256-GCM** |
| **Call & Notification Privacy** | `FLAG_SECURE` during calls, `VISIBILITY_PRIVATE` lock-screen notifications (redacted previews & caller names) |
| **Replay & Tamper Guards** | Bounded deduplication, `45s` offer freshness check on calls, silent drop for blocked users, persistent encrypted `DELETE_FOR_EVERYONE` retry queue |
| **Backups Disabled** | `android:allowBackup="false"` with explicit backup & data-extraction exclusions |

> **Networking Note (NAT Traversal)**
> STUN-assisted direct P2P connections work across same Wi-Fi, hotspots, different home/office Wi-Fi networks, and most mobile networks. If both devices sit behind very strict carrier-grade symmetric NATs or corporate firewalls that block direct UDP hole-punching, a TURN relay (which forwards only already DTLS/AES-256-GCM encrypted packets) is required.

---

## Features

### Messaging & Navigation
- Real-time delivery & read receipts (`SENDING → SENT → DELIVERED → READ`), monotonic transactional status updates, queued `READ` receipt retries, and fast instant-read path for open chats.
- Real-time **online / last seen** presence and **typing** indicators.
- WhatsApp-style **inline timestamps**, larger balanced emoji rendering in bubbles, and **dual-shade nested call bubbles** (duration or `"No answer"`).
- **Swipe-to-reply / quote** (right swipe for remote messages, left swipe for own messages), auto-focusing keyboard with quote preview inside the input pill.
- **Multi-select** mode with Reply/Info, Copy, Forward (to any contact/group), and batch **Delete for me / Delete for everyone** (with offline queue & `DELETE_ACK`).
- **Emoji picker** with persistent **Recently used** history (fixed limit) + **All emojis** + category tabs, cursor-aware insert/backspace, and Back-press / IME handoff handling.
- **Global Search** across contacts, chats, messages, and files/media — tapping a message or file jumps directly to the matched item with a temporary highlight.
- **Profile, QR Sharing, Block List & Recovery** screen with edit mode, full-screen QR scanner (with gallery import & flash), and collapsible recovery section.

### Media, Camera & Files
- Custom **CameraX** full-screen capture & **multi-select photo picker** (up to 10 photos) with smooth drag-up `Recents` sheet and stable selection order.
- Grouped **media albums** with instant placeholder partitions, per-tile delivery/retry state, sharp **Album Viewer**, and **full-resolution swipe pager** (`HorizontalPager`).
- Native **animated GIF & animated WebP** support (`ImageDecoder` / `AnimatedImageDrawable`, API 28+ with static fallback on API 26–27).
- Balanced WhatsApp-style image compression for fast chat loading; original full-resolution photos shown in the viewer.
- Multi-select **Videos & Files** from the attachment sheet with chunk-level resume, throttled progress updates, and dedicated sequential chunk worker to keep scrolling smooth.
- Built-in **zoomable in-app video player** (`1×–5×` pinch/double-tap, slim bottom seekbar, auto-hiding controls, mute toggle) supporting `mp4`, `m4v`, `webm`, `mkv`, `mov`, `3gp`, and `avi`.
- **Voice notes** with AAC recording and waveform playback.

### Voice & Video Calling
- Direct P2P **HD `1280×720`** capture (`MAINTAIN_RESOLUTION`, `600 kbps–2.5 Mbps` bitrate tuning, hardware AEC/NS/AGC, hardware H.264/VP8 codecs).
- Freely draggable **floating PiP window** with thin rectangular edge border, `"Camera off"` state indicator, and **tap-to-swap** caller ↔ receiver video without recreating EGL surfaces.
- Incoming call screen with matching **swipe-up to answer / swipe-up to decline** animations (plus tap support).
- **Ringer-mode aware** 3-tier default ringtone pipeline (`Ring`, `Vibrate`, `Silent`) and **Volume Down** to silence the current incoming call only.
- Clean disconnect messaging (`"Connection dropped"`, `"Declined"` timers) with zero stale placeholder name flashes.

---

## Project Structure

```text
app/src/main/kotlin/com/vaultchat/app/
├── core/
│   ├── call/            # CallModels, CallSecurityVerifier (DTLS fingerprint & SAS), VaultCallManager
│   ├── crypto/          # AesGcmCipher, HkdfSha256, KeyExchangeManager, DoubleRatchetEngine,
│   │                    # MasterKeyProvider, IdentitySeedManager, BlockedUsersManager, SafetyNumberGenerator
│   ├── invite/          # InviteLinkManager (private, group, & permanent contact rooms)
│   ├── media/           # EncryptedMediaStore, VoiceNoteRecorder
│   ├── notification/    # NotificationChannels, VaultChatNotifier, MessageRelayService,
│   │                    # VaultChatMessagingService, NotificationActionReceiver, BootReceiver
│   └── p2p/             # P2pFileTransferManager, VaultWebRtcInitializer
├── domain/
│   ├── model/           # User, Chat, Message, ReplyCodec, EncryptionSessionInfo
│   ├── repository/      # ChatRepository, EncryptionRepository, UserRepository
│   └── usecase/         # ObserveChats, ObserveMessages, SendMessage, DeleteChatHistory,
│                        # ToggleArchive, ToggleMute, MarkChatRead
├── data/
│   ├── local/           # VaultChatDatabase, Entities, DAOs (Room + KSP Kotlin codegen)
│   ├── remote/          # InviteRelayClient (MQTT-over-WSS), VaultChatApi, VaultChatWebSocketClient,
│   │                    # DemoLoopbackTransport, WireDtos
│   ├── mapper/          # EntityMappers
│   ├── seed/            # DemoDataSeeder
│   └── repository/      # ChatRepositoryImpl, EncryptionRepositoryImpl, UserRepositoryImpl
├── di/                  # AppContainer, VaultChatViewModelFactory
├── ui/
│   ├── call/            # CallScreen (voice/video UI, PiP, swipe controls, security dialog)
│   ├── chat/            # ChatScreen, ChatViewModel, MessageBubble, ChatInputBar, AttachmentSheet,
│   │                    # ChatCameraDialog, MediaAlbumViewerDialog, VideoPlayerDialog, AnimatedMediaImage, VoiceNotePlayer
│   ├── components/      # AvatarBadge, ReceiptTicks, TypingIndicatorBubble, SecurityVerificationSheet
│   ├── home/            # HomeScreen, HomeViewModel, HomeUiState, ChatContextMenu, InviteDialogs, QrScannerDialog
│   ├── navigation/      # VaultChatNavHost (GPU-composited slide transitions & call overlay)
│   ├── profile/         # ProfileScreen (QR identity, recovery phrase, .vcbackup, block list)
│   └── theme/           # Light & dark Material 3 tokens
├── VaultChatApplication.kt
├── CrashReportActivity.kt
└── MainActivity.kt
```

---

## Tech Stack & Requirements

- **Language:** Kotlin `2.0.21`
- **UI:** Jetpack Compose (BOM `2024.10.01`), Material 3, CameraX `1.4.1`
- **Persistence:** Room `2.6.1` (KSP)
- **Networking / P2P:** `stream-webrtc-android` `1.3.10`, OkHttp `4.12.0` (MQTT-over-WSS signaling), Retrofit `2.11.0`, Kotlinx Serialization `1.7.3`, Coroutines `1.9.0`
- **Utilities:** ZXing `3.5.3` (QR generation/scanning), Coil `2.7.0`
- **Android SDK:** `minSdk 26`, `compileSdk 35`, `targetSdk 35`, AGP `8.6.1`, JDK `17`

---

## Getting Started

1. Clone the repository:
   ```bash
   git clone https://github.com/Krushna33455/VaultChat.git
   cd VaultChat
   ```
2. Open the project in **Android Studio** and let Gradle sync.
3. Build and install on two Android devices (`minSdk 26+`):
   ```bash
   ./gradlew assembleDebug
   ```
4. On each phone, set a profile name in **Profile** and scan the other phone's QR code — or tap the **+** button to create/join an encrypted Private or Group invite room.

### Unit Tests

```bash
./gradlew testDebugUnitTest
```

---

## Notes on Open-Source & Security

- This repository does not include signing keystores, `google-services.json`, or personal backup files (all excluded via `.gitignore`).
- Release signing can be configured via Gradle properties (`RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`).
- Contributions, security audits, and bug reports are welcome via issues and pull requests.

---

## License

Licensed under the **Apache License 2.0**. See [LICENSE](LICENSE) for full details.

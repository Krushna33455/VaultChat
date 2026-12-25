# VaultChat

**VaultChat** is a 100% Kotlin Android end-to-end encrypted (E2EE) instant messaging application inspired by WhatsApp, built with **MVVM + Clean Architecture**, **Jetpack Compose**, **Room** (with `room.generateKotlin = true`), **Retrofit + OkHttp WebSockets**, and **Firebase Cloud Messaging (FCM)** with default system-level vibration alerts.

---

## Security Architecture

| Layer | Implementation |
| --- | --- |
| **Message Cipher** | `AES/GCM/NoPadding` (256-bit key, fresh 96-bit CSPRNG IV per message, 128-bit auth tag) |
| **Associated Data (AAD)** | Canonical length-prefixed binding of `chatId`, `messageId`, `senderId`, `recipientId`, `timestamp`, and ratchet header |
| **Key Exchange** | Hybrid X3DH-style **ECDH P-256 (`secp256r1`)** + **ECDSA (`SHA256withECDSA`)** signed pre-key verification + **RSA-3072-OAEP-SHA256** session salt wrapping |
| **Perfect Forward Secrecy (PFS)** | Signal-inspired **Double Ratchet** (`HKDF-SHA256` root & symmetric chain KDF + ephemeral P-256 DH ratchet rotation + immediate key zeroization + bounded skipped-key cache) |
| **At-Rest Storage** | Zero plaintext in Room SQLite or disk media; messages, previews, ratchet states, private keys, and media blobs are sealed with hardware-backed **AndroidKeyStore AES-256-GCM** |
| **Safety Verification** | Deterministic 60-digit safety number (`SafetyNumberGenerator`) comparing both users' EC P-256 and RSA-3072 identity keys |
| **Backups Disabled** | `android:allowBackup="false"` with explicit `data_extraction_rules.xml` & `backup_rules.xml` exclusions |

> **Important Note on Production Deployment vs. Demo Mode**
> `USE_DEMO_RELAY = true` is enabled in `app/build.gradle.kts` so VaultChat runs interactively out-of-the-box without requiring a deployed server. Every demo contact holds its **own real independent EC P-256 + RSA-3072 identity and Double Ratchet session** inside `DemoLoopbackTransport` so all outgoing messages, typing indicators, double-tick receipts, and simulated replies execute genuine E2EE cryptography.
> To connect to a live backend:
> 1. Set `USE_DEMO_RELAY = false`, `API_BASE_URL`, and `WS_BASE_URL` in `app/build.gradle.kts`.
> 2. Place your Firebase `google-services.json` in `app/` and apply the `com.google.gms.google-services` plugin to receive live FCM pushes in `VaultChatMessagingService`.

---

## WhatsApp-Style UI & Features

1. **Chat List (`HomeScreen.kt`)**:
   - Contact avatars with initials, online dots, timestamps, unread green pill badges, mute/pin icons, outgoing receipt ticks, live search bar, and filter chips (`All`, `Unread`, `Archived`).
   - Collapsible `Archived` banner row when archived chats exist.
2. **Long-Press Context Menu (`ChatContextMenu.kt`)**:
   - Long-press any chat row to reveal **Archive / Unarchive**, **Mute / Unmute**, and **Delete Chat**.
   - Selecting **Delete Chat** immediately deletes all local message rows, encrypted media files (zero-overwritten before unlink), and skipped ratchet keys for that conversation from Room and the UI **without deleting the chat entry itself**.
3. **Chat Window (`ChatScreen.kt`)**:
   - Green sent bubbles (`#E7FFDB` / `#005C4B`) and white/slate received bubbles (`#FFFFFF` / `#202C33`) over a subtle vector doodle wallpaper.
   - Single grey, double grey, and double blue (`#53BDEB`) read receipts.
   - Live `"is typing..."` indicators in both the top app bar and message timeline.
   - Input pill bar supporting **text**, **images** (Camera, Gallery, or Demo Encrypted Photo), and **voice notes** (real `MediaRecorder` AAC capture with waveform rendering & play/pause player).
   - Tap any message bubble to inspect its AES-256-GCM IV, DH ratchet step, and chain index.
   - Tap the header lock icon to inspect the **60-digit Safety Number** and toggle verification status.
4. **Notifications & Vibration (`core/notification/`)**:
   - `NotificationChannels.kt` registers `vaultchat_messages` (`IMPORTANCE_HIGH`) with vibration enabled by default (`[0, 250, 120, 250]` ms waveform), LED accent, and `VISIBILITY_PRIVATE` lock-screen redaction.
   - `VaultChatNotifier.kt` triggers wake-safe `VibratorManager` / `Vibrator` alerts even when the screen is off, unless the conversation is muted.
   - `VaultChatMessagingService.kt` decrypts incoming FCM envelopes on-device before notifying.
   - Includes `"Simulate incoming push + vibration"` in the Home overflow menu to preview incoming E2EE notifications immediately.

---

## Project Structure

```
app/src/main/kotlin/com/vaultchat/app/
├── core/
│   ├── crypto/          # AesGcmCipher, HkdfSha256, KeyExchangeManager, DoubleRatchetEngine, MasterKeyProvider, SafetyNumberGenerator
│   ├── media/           # EncryptedMediaStore, VoiceNoteRecorder
│   └── notification/    # NotificationChannels, VaultChatNotifier, VaultChatMessagingService, NotificationActionReceiver
├── domain/
│   ├── model/           # User, Chat, Message, EncryptionSessionInfo
│   ├── repository/      # ChatRepository, EncryptionRepository, UserRepository
│   └── usecase/         # ObserveChats, ObserveMessages, SendMessage, DeleteChatHistory, ToggleArchive, ToggleMute, MarkChatRead
├── data/
│   ├── local/           # VaultChatDatabase, Entities, DAOs (Room with Kotlin KSP generation)
│   ├── remote/          # VaultChatApi (Retrofit), VaultChatWebSocketClient (OkHttp), DemoLoopbackTransport, WireDtos
│   ├── mapper/          # EntityMappers
│   ├── seed/            # DemoDataSeeder
│   └── repository/      # ChatRepositoryImpl, EncryptionRepositoryImpl, UserRepositoryImpl
├── di/                  # AppContainer, VaultChatViewModelFactory
├── ui/
│   ├── theme/           # WhatsApp light & dark Material 3 tokens
│   ├── components/      # AvatarBadge, ReceiptTicks, TypingIndicatorBubble, SecurityVerificationSheet
│   ├── home/            # HomeScreen, HomeViewModel, HomeUiState, ChatContextMenuSheet
│   ├── chat/            # ChatScreen, ChatViewModel, ChatUiState, MessageBubble, ChatInputBar, AttachmentSheet, VoiceNotePlayer
│   └── navigation/      # VaultChatNavHost
├── VaultChatApplication.kt
└── MainActivity.kt
```

---

## Build & Run Unit Tests

```bash
gradle testDebugUnitTest assembleDebug
```

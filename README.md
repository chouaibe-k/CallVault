# CallVault — Smart Android Call Recorder

**Package ID:** `com.chouaibe.callvault`  
**Minimum OS:** Android 8.0+ (API 26) • **Target OS:** Android 15 (API 35)  
**Built for:** Chouaibe Kaudeer (`CK Play`)

## Why CallVault? (Solving the Cube ACR Loudspeaker Bug)

Many Android call recorders (including Cube ACR) cause **bidirectional silence** on normal cellular calls when you switch **Loudspeaker ON and then OFF again**. This happens because those apps:
1. Hold `AudioSource.VOICE_COMMUNICATION` during `MODE_IN_CALL`, colliding with the cellular modem's voice DSP path, and/or
2. Mutate `AudioManager.mode` or `isSpeakerphoneOn` during an active call.

**How CallVault fixes it:**
- **Zero `AudioManager` mutations** during live calls (100% passive route observation via `AudioRouteGuard`).
- **Separate Cellular vs. VoIP audio sources:** Cellular calls default to `VOICE_RECOGNITION` (with safe fallback to `MIC` / `UNPROCESSED`) instead of `VOICE_COMMUNICATION`.
- **Safe Speakerphone Toggle Guard (`SafeAudioCaptureEngine`):** Detects Loudspeaker / Earpiece / Bluetooth route transitions via `OnCommunicationDeviceChangedListener` (API 31+), `AudioDeviceCallback`, and `ACTION_SPEAKERPHONE_STATE_CHANGED`, momentarily releases `AudioRecord` cleanly (~400 ms settle window) so the Telephony Audio HAL completes the DSP handoff without muting either party, and seamlessly resumes writing into the exact same `.m4a` / `.wav` recording file.

## Features
- **Automatic Cellular + VoIP Recording:** Normal Phone Calls, WhatsApp, WhatsApp Business, Telegram, Signal, Messenger, Viber, Microsoft Teams, Zoom, Google Meet, Discord, LINE, plus instant Manual Recording.
- **Google Drive Cloud Backup (2 Modes):**
  - **Instant Personal Drive Bridge (Apps Script):** 60-second setup targeting `My Drive > Antigravity/CallVault` with zero 7-day OAuth expiry.
  - **Direct Google Drive OAuth 2.0 (PKCE + REST API v3):** Native Chrome Custom Tabs OAuth sign-in, automatic token refresh, and multipart uploads.
  - Background WorkManager queue with Wi-Fi-only toggle & exponential retry.
- **1-Tap Sharing:** Share single or multiple `.m4a`/`.wav` recordings via Android's native Share Sheet (`FileProvider`) to WhatsApp, Gmail, Telegram, Drive, etc. — or share a clickable Google Drive link for synced recordings.
- **Built-in Waveform Player:** Scrubbable waveform, ±10s skip, `0.75x–2.0x` playback speed, earpiece/speaker playback toggle, soft-limited Voice Clarity Gain Boost (`1.0x–3.0x`), starring, and call notes.

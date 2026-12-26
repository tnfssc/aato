<p align="center">
  <img src="docs/assets/aato-mark.svg" width="84" height="84" alt="Aato logo" />
</p>

<h1 align="center">Aato</h1>

<p align="center">
  <strong>An open-source, on-device autonomous agent for Android 12+.</strong><br />
  Bring your own LLM key. Navigate apps, read opt-in phone context, run Unix pipelines over local memory, and stay in control.
</p>

<p align="center">
  <a href="https://aato.sharath.page/">
    <img src="https://img.shields.io/badge/Live%20Demo-aato.sharath.page-FBBF24?style=flat-square&labelColor=15151A" alt="Live Demo" />
  </a>
  <a href="https://github.com/tnfssc/aato/releases/latest">
    <img src="https://img.shields.io/github/v/release/tnfssc/aato?style=flat-square&color=34D399&labelColor=15151A" alt="Latest Release" />
  </a>
  <a href="https://github.com/tnfssc/aato/actions/workflows/ci.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/tnfssc/aato/ci.yml?style=flat-square&label=CI&labelColor=15151A" alt="CI" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/license-MIT-F4F4F7?style=flat-square&labelColor=15151A" alt="MIT License" />
  </a>
  <img src="https://img.shields.io/badge/Android-12%2B%20(API%2031%2B)-34D399?style=flat-square&labelColor=15151A" alt="Android 12+" />
</p>

<p align="center">
  <img src="docs/assets/showcase-hero.png" width="100%" alt="Aato streaming plan, rich Markdown receipts, frosted floating drawer, and Alabaster Light settings" />
</p>

---

## Why Aato?

Most mobile AI apps trap you inside a chat box. **Aato** lives across your phone as a calm, native OS companion:

- **Live Voice Chat & Floating Answer Cards** — Always-open top Voice Bar with animated 5-bar waveform, bundled neural **Silero VAD**, downloadable on-device **Moonshine Base EN** & **NVIDIA Parakeet TDT 0.6B** (or OpenAI Realtime / Groq Whisper Turbo / Deepgram Nova-3), instant mid-action voice steering, and scrollable floating Obsidian Markdown Answer Cards over any app.
- **Real UI Navigation & Banking Shield** — Inspects on-screen apps via Accessibility, sees screenshots when vision helps, taps/scrolls/types, shows subtle post-gesture Emerald touch ripples, auto-hides overlays over banking/UPI apps, supports On-Demand Screen Control, and yields the screen immediately whenever you need to take over.
- **Stay-in-App Takeover & Floating Drawer** — When an app asks for a password, OTP, or confirmation, Aato floats a compact Takeover Island right over that app so you never lose context. Tap the floating orb from any app to open a frosted multi-chat drawer with 1-tap Voice Chat.
- **Opt-In Personal Context** — Optionally connect your Notification Ledger (bank debits, bookings, deliveries), Calendar, Contacts, and SMS — all queried locally via Aato's sandboxed `/system/bin/sh` (`toybox`) pipeline over `/memory/`.
- **Proactive Brain, Cross-Thread History & Nightly Dreaming** — Persistent Markdown memory (`/memory/values.md`, reusable app skills, notes), a full-history `history` CLI (`list`, `show`, `search`, `tools`, `recent`) across every chat thread and tool call, plus a default-enabled **Nightly Dream & Memory Consolidation** routine (2:00 AM) that reflects on the day's chats and tool traces to refine memories and upgrade skills.
- **Single-CLI Embedded MCP Server (Remote Control)** — Expose one unified `cli` tool taking a single `command` string (`phone ...`, `data ...`, `ask ...`, `/memory/` pipes, plus native PNG screenshot image blocks) over **Streamable HTTP** (`POST /mcp`) so Claude Code, Codex CLI, Cursor, OpenCode, or T3 Code on your laptop/VPS can drive your phone over **Tailscale**, **Wi-Fi (LAN)**, **USB/ADB**, or a **1-tap Public HTTPS Tunnel** — protected by Bearer auth, per-capability toggles, and the Volume-Down hardware kill switch.
- **BYOK, 7 Providers, Real SSE Streaming** — OpenCode Go, OpenCode Zen, OpenRouter, OpenAI, Anthropic, Gemini, or any custom endpoint (OpenAI Chat Completions, Anthropic Messages, OpenAI Responses, Gemini `streamGenerateContent`). Zero telemetry. API keys encrypted in Android Keystore.

<p align="center">
  <img src="docs/assets/showcase-workflows.png" width="100%" alt="Aato auto-rickshaw launcher shortcuts, embedded MCP remote control with public HTTPS tunnel, live activity log, and floating orb" />
</p>

---

## Remote Control via MCP

Enable **Settings → Remote Control (MCP)** to expose Aato's unified `cli` tool (`phone ...`, `data ...`, `ask ...`, `/memory/` pipes) to any MCP client:

```json
{
  "mcpServers": {
    "aato": {
      "url": "http://<phone-tailscale-or-lan-ip>:7337/mcp",
      "headers": {
        "Authorization": "Bearer aato_<your-token>"
      }
    }
  }
}
```

Tap **Copy MCP JSON** inside Aato for instant setup over **Tailscale**, **Wi-Fi (LAN)**, **USB (`adb forward tcp:7337 tcp:7337`)**, or a **1-tap Public HTTPS Tunnel**. Press **Volume Down** at any time to immediately stop remote execution.

---

## Install

Requires **Android 12+ (API 31+)** (including HarmonyOS 4.x).

### Option 1 — GitHub Releases (Direct APK)
Download the latest signed APK from [**Releases**](https://github.com/tnfssc/aato/releases/latest) and install it.

### Option 2 — Obtainium (Auto-Updates)
Add `https://github.com/tnfssc/aato` in [Obtainium](https://github.com/ImranR98/Obtainium) — releases follow strict SemVer with monotonic `versionCode` for seamless upgrades.

### First-Run Setup
1. Paste an API key from your preferred provider (encrypted locally via Android Keystore).
2. Enable **Aato Control** in **Settings → Accessibility**.
   *(On sideloaded builds on Android 15+, if Accessibility is grayed out, open **App Info → ⋮ → Allow restricted settings** first.)*
3. Optionally enable **Notifications**, **Calendar & Contacts**, or **SMS** inside **Settings**.
4. *(Optional)* Set Aato as your **Default Digital Assistant** or add the **Aato** Quick Settings tile to summon it anywhere.

---

## Gestures & Controls

| Action | Gesture / Shortcut |
| --- | --- |
| Open **Chats** (triage) | Swipe **right** from anywhere on the chat screen (or tap top-left menu) |
| Open **Brain / Routines / Alerts** | Swipe **left** from anywhere on the chat screen (or tap Brain icon) |
| Dismiss any bottom sheet | Swipe **down** from anywhere in the sheet (or swipe **left** on Chats) |
| Switch model / reasoning effort | Tap the title bar model pill |
| Summon over any app | Tap the floating **Aato Orb**, hold Power (Digital Assistant), or tap the Quick Settings tile |
| Hardware emergency stop | Press **Volume Down** while Aato is running |
| Quick launcher actions | Long-press the **Aato** app icon (`Ask Aato`, `New chat`, `Routines`) |

---

## Architecture

```
aato/
├── core/   # Pure JVM Kotlin — zero Android imports (<2s unit tests)
│           # AgentSession, SseStreamClient, ProviderClient (4 protocols / 7 providers),
│           # SurfaceDriver, ShellDispatcher, MemoryStore, RoutineEngine, PolicyGuard
├── app/    # Android 12+ Jetpack Compose + native TYPE_ACCESSIBILITY_OVERLAY surfaces
│           # AatoAccessibilityService, AatoNotificationListener, AatoAgentService,
│           # AatoOverlayController, ActionTelemetryOverlay, AatoVoiceController
└── scripts/# Build, SemVer/Obtainium versioning, and live Android 16 verification suite
```

### Trust & Safety Model
- **Zero telemetry, zero backend** — your keys and prompts go strictly from your phone to the provider you choose.
- **Hardware kill switch** — pressing **Volume Down** immediately aborts any active run and cancels pending gestures.
- **Pause before sensitive actions** — Aato pauses via `ask()` (`takeover` or `choice`) before passwords, 2FA/OTPs, payments, or irreversible sends.
- **Encrypted local key storage** — provider keys are encrypted with AES-256-GCM backed by Android Keystore.

---

## Build from Source

Prerequisites: **JDK 21** and **Android SDK (API 36 / Build-Tools 36)**.

```sh
./gradlew :core:test            # Fast pure-JVM core test suite
./gradlew :app:assembleDebug    # Dev APK (page.sharath.aato.dev)
./gradlew :app:assembleRelease  # Minified R8 release APK (page.sharath.aato)
```

To sign release builds locally, create a git-ignored `keystore.properties` in the repo root:

```properties
storeFile=aato-release.keystore
storePassword=your-store-password
keyAlias=aato
keyPassword=your-key-password
```

---

## Contributing & License

Contributions, bug reports, and ideas are welcome — see [CONTRIBUTING.md](CONTRIBUTING.md) and [SECURITY.md](SECURITY.md).

Released under the [MIT License](LICENSE).

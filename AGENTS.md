# AGENTS.md — Aato

## What Aato is

A standalone, open-source, on-device Android autonomous agent (`page.sharath.aato`, Android 12+ / API 31+, ARM64).
Bring your own LLM key (OpenCode or OpenRouter) and let a persistent OpenClaw-style personal agent navigate your apps,
read opt-in local data (Notification Ledger, Calendar, Contacts, SMS), run Unix shell pipelines over `/memory/`,
and ping you only when something matters (`notify`) or needs approval (`ask`).

Open source (MIT). Zero telemetry. Distributed via GitHub Releases + Obtainium.

## Architecture

- `:core` — pure JVM Kotlin, **zero Android imports**. Runs unit tests in `<2s` (`./gradlew :core:test`).
  Owns `SurfaceDriver`, `AgentSession`, `ProviderClient`, `MemoryStore`, `PolicyGuard`, and `ShellDispatcher`.
- `:app` — Android 12+ (minSdk 31, targetSdk 36) Jetpack Compose UI + lightweight native Views for
  `TYPE_ACCESSIBILITY_OVERLAY`.
  - Tier 1 (v0.1): `AatoAccessibilityService` on Display 0 + `AatoNotificationListener` + Calendar/Contacts/SMS + native `/system/bin/sh` (`toybox`) sandbox.
  - Tier 2 (v0.2): Optional Shizuku `VirtualDisplay` background execution + Android 16 `AppFunctions` + stealth on-demand Accessibility toggle.

## Values

- **Sleek, borderless monochrome Obsidian UI:** No border soup, no noisy micro-badges. Rely on surface contrast (`#09090B` → `#16161B`), clean typography, generous spacing, and floating translucent glass docks.
- **Agents are guests (trust is the product):** Hard-mask passwords & `ACCESSIBILITY_DATA_SENSITIVE` nodes before data leaves the phone; block password managers & authenticators; always yield via `ask()` before payments, transfers, logins, or irreversible sends; Volume-Down hardware kill switch + dedicated Stop button.
- **Evidence over assertion:** Run `:core:test` and verify UI + Accessibility + connectors live on the Android 16 emulator.
- **Agent memory:** Record decisions and empirical findings in `.agents/notes/`. Never commit or push unless asked.

## Build & Test

```sh
export JAVA_HOME=/opt/android-studio/jbr
export ANDROID_HOME=~/Android/Sdk
./gradlew :core:test              # fast pure-JVM core tests
./gradlew :app:assembleDebug      # dev APK
./gradlew :app:assembleRelease    # release ARM64 APK
```

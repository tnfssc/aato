# Contributing to Aato

Thanks for helping build Aato!

## Project Structure

- `:core` — Pure JVM Kotlin with **zero Android imports**. Keep all agent-loop logic, SSE streaming, provider protocol adapters, shell command dispatch, memory storage, and routine matching here so everything stays testable in under 2 seconds.
- `:app` — Android 15+ (minSdk 35, targetSdk 36) Jetpack Compose UI, Accessibility & Notification Listener services, and native `TYPE_ACCESSIBILITY_OVERLAY` surfaces.

## Local Setup

1. Install **JDK 21** and **Android SDK (Compile SDK 36)**.
2. Run the pure-JVM test suite:
   ```sh
   ./gradlew :core:test
   ```
3. Build a debug APK (`page.sharath.aato.dev` — installs cleanly alongside release builds):
   ```sh
   ./gradlew :app:assembleDebug
   ```

## Running Live Emulator Verification

With an Android 15/16 emulator running via `adb`:

```sh
# Mock-LLM + UI + Overlay + Gesture suite (no API key required for S1–S9)
python3 scripts/verify_v4.py --serial emulator-5554

# Optional: include live provider run by exporting OPENCODE_API_KEY
OPENCODE_API_KEY=your_key python3 scripts/verify_v4.py --serial emulator-5554
```

## Design & Engineering Guidelines

- **Keep `:core` Android-free.** Never import `android.*` inside `:core`.
- **Sleek, borderless Obsidian / Alabaster craft.** Rely on surface contrast, calibrated `0.75dp` rims, clean typography, and direct gesture ergonomics over extra chrome.
- **Zero compiler warnings.** Ensure `./gradlew :core:test :app:assembleDebug` compiles cleanly before opening a PR.
- **Evidence over assertion.** Include `:core:test` results and screenshots/recordings for UI or gesture changes.

## Submitting a Pull Request

1. Fork the repo and create a focused feature/fix branch.
2. Keep commits clear and scoped.
3. Never commit API keys, `keystore.properties`, `*.keystore`, or `local.properties`.
4. Open a PR describing what changed and how you verified it.

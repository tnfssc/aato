# Security Policy

## Security Model

Aato is designed as a strictly on-device, zero-telemetry Android agent:

- **Direct-to-provider traffic:** Prompts, screenshots, and tool outputs are sent only to the LLM provider endpoint you configure. Aato runs no telemetry or relay servers.
- **Android Keystore encryption:** API keys are encrypted at rest with AES-256-GCM backed by Android Keystore.
- **Opt-in permissions:** Accessibility (`Aato Control`), Notification Ledger, Calendar, Contacts, SMS, and Microphone are all explicitly opt-in and can be revoked at any time in Android Settings.
- **Hardware kill switch:** Pressing **Volume Down** during any active agent run immediately stops execution and cancels gestures.
- **Human-in-the-loop checkpoints:** Aato pauses for explicit approval or direct user takeover before logins, OTPs, payments, or irreversible actions.

## Reporting a Vulnerability

If you discover a security vulnerability (for example, accidental credential exposure, sandbox escape, or unauthorized background execution):

1. **Do not** open a public GitHub issue with exploit details.
2. Report it privately via [**GitHub Security Advisories**](https://github.com/tnfssc/aato/security/advisories/new) on this repository.
3. Include reproduction steps, affected version/Android API level, and potential impact.

We aim to acknowledge reports within 48 hours and ship fixes promptly.

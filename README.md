# OpenWispr

OpenWispr is a privacy-conscious voice dictation keyboard for Android.

> [!NOTE]
> **Desktop clients (macOS and GNOME) are deprecated.** On macOS, Linux, and Windows, use [Hex](https://github.com/anomalyco/hex) instead — it is a better local-first desktop dictation app. Active development here is focused on **OpenWispr Keyboard for Android**.

## OpenWispr Keyboard for Android

https://github.com/user-attachments/assets/c38b8846-7989-406d-94db-acb134c61b37

Dictate into any app from the keyboard's mic key or a floating mic, with on-device Parakeet/Moonshine ASR or Groq/OpenRouter. [Install it](apps/android-keyboard/README.md#install).

| Client | Source | License | Status |
| --- | --- | --- | --- |
| Android keyboard | [apps/android-keyboard](apps/android-keyboard) | FUTO Source First License 1.1-kb | Active, upstream-derived |
| macOS menu-bar app | [apps/macos](apps/macos) | MIT | Deprecated — use [Hex](https://github.com/anomalyco/hex) |
| GNOME Shell extension and Linux companion | [apps/gnome](apps/gnome) | MIT | Deprecated — use [Hex](https://github.com/anomalyco/hex) |

## Start here

- [Android Keyboard README](apps/android-keyboard/README.md)
- [Architecture](docs/architecture.md)
- [Provider and privacy behavior](docs/providers.md)
- [Development](docs/development.md)
- [Releases](docs/releases.md)
- [FUTO Keyboard upstream and licensing](docs/upstreams/futo-keyboard.md)

## First dictation and recovery

- **Android:** keep the keyboard's enable/select setup. Open **Speech provider** for guided voice setup, microphone permission, and a test that does not type into another app.

Failed recordings stay on the device for **Retry / Discard**. Successful audio is deleted; this is not a recording archive. Android shows recovered text with explicit **Insert here** or **Copy** actions, keeps one failed recording, and asks you to resolve it before recording again. Remote retry sends the retained audio to your currently selected provider.

## Repository policy

The Android keyboard remains a modified FUTO Keyboard fork and is governed by its own [FUTO Source First License](apps/android-keyboard/LICENSE.md); the root MIT license does not apply to that directory or its submodules. The deprecated macOS and GNOME code remains in this repository for reference under the root [MIT License](LICENSE).

The GNOME and Android repositories formerly hosted by this project are retained as archived, read-only migration references. New issues, releases, and contributions for OpenWispr Keyboard for Android belong here.

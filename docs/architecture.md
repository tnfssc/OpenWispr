# Architecture

OpenWispr currently focuses active development on Android, while the legacy desktop clients remain in-repo for reference:

- `apps/android-keyboard` (**Active**): a modified FUTO Keyboard distribution with OpenWispr voice input (on-device `sherpa-onnx` ASR, bundled Silero VAD, floating mic, and optional cloud providers).
- `apps/macos` (**Deprecated**): legacy Swift menu-bar application. Desktop users should use [Hex](https://github.com/anomalyco/hex).
- `apps/gnome` (**Deprecated**): legacy GNOME Shell extension plus Go companion user services. Desktop users should use [Hex](https://github.com/anomalyco/hex).

The clients were built independently rather than sharing a cross-platform library, so platform builds and releases are isolated.

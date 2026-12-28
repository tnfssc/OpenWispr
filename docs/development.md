# Development

Active development is focused on the Android keyboard (`apps/android-keyboard`). The macOS (`apps/macos`) and GNOME (`apps/gnome`) clients are deprecated in favor of [Hex](https://github.com/anomalyco/hex).

Clone with submodules when working on the Android keyboard:

    git clone --recurse-submodules https://github.com/tnfssc/OpenWispr.git

Build and test the Android keyboard:

    cd apps/android-keyboard && ./gradlew :openwispr:testDebugUnitTest assembleUnstableDebug

The swipe-typing models in `apps/android-keyboard/java/assets/futo-swipe` are Git LFS objects. Install `git-lfs` and run `git -C apps/android-keyboard/java/assets/futo-swipe lfs pull` after cloning, otherwise the APK bundles LFS pointer files and swipe typing crashes on first use.

Do not modify the Android keyboard's upstream-derived code without reading [the upstream maintenance notes](upstreams/futo-keyboard.md).

Legacy desktop check commands (deprecated clients):

    cd apps/macos && ./scripts/check.sh
    cd apps/gnome && go test ./...

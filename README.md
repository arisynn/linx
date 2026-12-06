# Linx

Linx runs Arch Linux ARM64 desktop apps on Android. It uses a rootless, Zero-PRoot VFS and keeps the Arch runtime in a separate bundle. Maintained by **Karisyono**.

## Using Linx

- In **Settings**, import the Arch Linux ARM64 rootfs and the X11 bundle produced by the runtime workflows. Open **Linux desktop** from Workspace. Install Firefox and other desktop programs from Terminal with `pkg`.
- The X11 **Apps** menu discovers Linux desktop entries. Use the panel to switch windows, show the desktop, close the focused window, or tile two Linux windows. Drag the divider to adjust the split. The layout tiles side by side in landscape and stacks in portrait. The window manager also handles `Alt+Tab`, `Alt+F4`, `Alt+D` (desktop), and `Alt+F12` (launcher).
- Move one finger to aim and tap to click. Press and hold, or double-tap and drag, to hold the left button. Tap with two fingers for a right click and with three for a middle click. Move two fingers to scroll or pinch to zoom. **Display controls** has explicit mouse buttons, a left-button lock, a keyboard toggle, and a PTY split.
- **Settings → Appearance** synchronizes Light, Dark, or System appearance with the Linx desktop when it is open. The Android File Manager remains available from the workspace tabs and the desktop dock.
- Linx starts the Android speaker bridge automatically. In **Settings → Audio & Microphone**, tap **Allow microphone** once. Linux ALSA applications can then open the default input and output directly. **Test microphone and speaker** records a short clip in memory and plays it back using the Linux default ALSA device.
- The built-in PTY, Firefox URL handoff, shared storage, and Shizuku `rish` are available from the same session.

## Build from source

Use JDK 17, Gradle 8.10.2, Android SDK 35, NDK 27.0.12077973, and CMake 3.22.1. On Debian or Ubuntu, install `gcc-aarch64-linux-gnu`, `libc6-dev-arm64-cross`, `gcc`, `python3`, `zstd`, and `xz-utils`.

```sh
python3 build-scripts/build-core-patch.py android/app/src/main/assets/linx-core-patch.tgz
cd android
gradle --no-daemon testDebugUnitTest assembleDebug assembleRelease
```

The release APK is ARM64-only and targets Android SDK 28 for execution from private app storage. The GitHub Actions workflow `.github/workflows/build-apk.yml` also accepts a persistent release keystore. Linx's X11 shell renders its wallpaper and controls with XCB. See `native/linx-surface/OPEN-SANS-LICENSE` for the included bitmap glyphs.

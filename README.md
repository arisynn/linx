# Linx

Linx runs Arch Linux ARM64 desktop apps on Android. It uses a rootless, Zero-PRoot VFS and keeps the Arch runtime in a separate bundle. Maintained by **Karisyono**.

## Using Linx

- In **Settings**, import the Arch Linux ARM64 rootfs and the X11 bundle produced by the runtime workflows, then open **Linux desktop**. The desktop has its own launcher, bottom taskbar, window switcher, and right-click menus. **Desktop settings** saves the wallpaper, theme, and taskbar alignment in the Linx session.
- **Terminal** on the desktop opens xterm as a Linux window. New X11 bundles include xterm. On an existing bundle, choose **Install X11 Terminal** from the shortcut when prompted. The Android PTY and the split PTY remain accessible from Linx.
- **Keyboard** on the Android input bar opens the IME in one tap. The bar also offers explicit right click, drag lock, and display controls. In display controls, **Trackpad** uses relative movement and **Touch** taps directly on the desktop. Hold in Touch mode to open an X11 context menu.
- Use the taskbar to minimize or restore windows. Right-click a task for window actions. Split tiles side by side in landscape and stacks in portrait. Drag the divider to resize the panes. Keyboard shortcuts include `Alt+Tab`, `Alt+F4`, `Alt+D`, and `Alt+F12`.
- **Audio & Microphone** reports when Linx is recording. After you allow microphone access, Linux capture requests start AAudio automatically. Capture closes shortly after the last read, even if a Linux program keeps the device open.
- For screen sharing, tap **Share desktop** on the input bar, then **Start sharing**. Add the copied link as a **Browser Source** in OBS on the same Wi-Fi or Ethernet network. The link shows the X11 desktop and its cursor as MJPEG video at up to 12 fps. Audio remains on the local Android route. **Stop sharing** closes the link and disconnects viewers.
- The Android File Manager, Firefox URL handoff, shared storage, and Shizuku `rish` are available from Linx.

## Build from source

Use JDK 17, Gradle 8.10.2, Android SDK 35, NDK 27.0.12077973, and CMake 3.22.1. On Debian or Ubuntu, install `gcc-aarch64-linux-gnu`, `libc6-dev-arm64-cross`, `gcc`, `python3`, `zstd`, and `xz-utils`.

```sh
python3 build-scripts/build-core-patch.py android/app/src/main/assets/linx-core-patch.tgz
cd android
gradle --no-daemon testDebugUnitTest assembleDebug assembleRelease
```

The release APK is ARM64-only and targets Android SDK 28 for execution from private app storage. The GitHub Actions workflow `.github/workflows/build-apk.yml` also accepts a persistent release keystore. Linx's X11 shell renders its wallpaper and controls with XCB. See `native/linx-surface/OPEN-SANS-LICENSE` for the included bitmap glyphs.

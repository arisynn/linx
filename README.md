# Linx

**Native ARM64 Linux Apps on Android — Direct-to-GPU, Zero PRoot, Zero Desktop Clutter.**

Linx is a slim standalone Android APK (`dev.linx.app`) designed as a Parallel-Space-style hub for native ARM64 Linux apps:
- **Zero-PRoot In-Process VFS:** Virtualizes `/usr`, `/etc`, `/lib`, `/home`, `/tmp` inside private app storage without `ptrace` overhead.
- **Direct-to-GPU (Adreno 750 KGSL):** Direct `/dev/kgsl-3d0` hardware access, strict GPU-first policy (no silent SwiftShader fallback).
- **Parallel-Space Hub & Inter-App Handoff:** No XFCE/desktop clutter — the APK itself is the launcher & Running Apps Switcher, with `linx-open` (`xdg-open`) handing URLs straight to Firefox fullscreen.
- **Precision Laptop Trackpad:** 1-finger cursor/tap/drag, 2-finger right-click/smooth scroll/pinch zoom, 3-finger middle-click, plus Direct Touch & Android IME toggle.
- **Built-in Native PTY Terminal:** Full interactive shell + Extra Keys bar right inside the APK.

## Milestones
- **M1 (Active):** Slim APK Core, Parallel-Space UI, Built-in PTY Terminal, Laptop Trackpad Controller, Native Adreno 750 KGSL/Vulkan/EGL/ELF Probe, GitHub Actions CI.
- **M2:** `liblinx_vfs.so` + `libandroid-shmem.so` + Zero-PRoot Arch Linux ARM64 RootFS + `linx-pkg` + `linx-open`.
- **M3:** Mesa Turnip KGSL + Embedded X11 Lorie + `linx-wm` single-app fullscreen & multi-app switcher.
- **M4:** Firefox Linux Desktop ARM64 + Hardware WebRender + AAudio bridge + Adaptive Thermal/FPS profiles.

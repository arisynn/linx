# Linx v2.0 — PRoot-Free Modular Linux Runtime for Android ARM64

**Linx** runs native **ARM64 glibc Linux distributions** (**Arch Linux**, **Ubuntu 24.04 LTS**, **Debian 13**) directly on unrooted Android 14–16 **without PRoot (`ptrace`) overhead** — both first-class inside **Termux + Termux:X11 + PulseAudio** and inside an ultra-minimal **All-in-One Android APK** (Terminal + Official NDK `SurfaceView`/OpenGL ES 3.0 Display + AAudio Speaker/Mic/Stereo Loopback).

## Key Highlights
- **PRoot-Free Speed (`ld-linux-aarch64.so.1` + `liblinx_vfs.so`):** Zero `ptrace` syscall trapping; includes in-VFS `fakeroot` (`LINX_FAKEROOT=1`), automatic glibc seccomp compatibility (`set_robust_list`, `rseq`, `faccessat2`, `clone3`, `close_range`, `fchmodat2`), multi-arch Debian/Ubuntu support, `mkstemp`/`renameat2` hooks for native `apt`/`dpkg`, and optional hybrid `proot` fallback for static-only ELFs.
- **Engine First, App Optional (`cli/linx`):** `proot-distro`-grade ergonomics (`linx install`, `linx login`, `linx run`, `linx import`, `linx list`, `linx remove`, `linx gpu-probe`, `linx display-demo`, `linx doctor`).
- **Universal Tiered GPU Engine (Zero SwiftShader):**
  1. **Tier 1 (Adreno):** Mesa Turnip Vulkan + Zink (`KGSL /dev/kgsl-3d0`).
  2. **Tier 2 (Mali / Immortalis / PowerVR / Xclipse):** Cross-GPU VirGL (`virgl_test_server_android` → Mesa `virpipe`).
  3. **Tier 3 (Safe Software Fallback):** Mesa `llvmpipe` (`LINX_GPU=auto|turnip|virgl|llvmpipe`).
- **Minimal "Arch-Style" Android APK (`~1.8 MB`):** Opens straight into full-screen PTY **Terminal** with native NDK **`SurfaceView` + OpenGL ES 3.0** X11 Display, **AAudio Speaker + Mic + Stereo System Audio Loopback** (live `Mic HP` / `Musik` / `Mic + Musik` switcher + Telegram Screen Share audio without opening mic), and zero forced desktop bloat — install any WM/DE/apps (`xfce4`, `openbox`, `i3`, `firefox`, `telegram-desktop`, `audacious`) directly via `pacman` or `apt`.

## Quick Start in Termux
```bash
bash cli/install-termux.sh
linx list
linx install ubuntu        # ~30 MB official ARM64 base (or arch / debian)
linx doctor ubuntu
linx login ubuntu          # PRoot-free shell with Termux:X11, PulseAudio & tiered GPU
```

## Controlling Linx From Bash (Inside APK Terminal)
```bash
linx display                  # Open native NDK SurfaceView Display
linx display-demo             # Launch X11 Display Demo & Health Check
linx audio-mode mic|music|mix # Live switch Mic HP / System Music / Mix
linx distro list              # Manage additional distros (ubuntu / debian / arch)
```

## Adding a Custom Distro Plugin
Drop a shell manifest into `cli/distros/<name>.sh` (or `$PREFIX/share/linx/distros/<name>.sh`) defining `DISTRO_ID`, `DISTRO_NAME`, `DISTRO_PKG`, `distro_resolve_download()`, and `distro_bootstrap()`. See [cli/distros/debian.sh](cli/distros/debian.sh) and [cli/distros/ubuntu.sh](cli/distros/ubuntu.sh) as templates.

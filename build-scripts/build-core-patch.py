#!/usr/bin/env python3
"""
Builds the Linx Core Delta Patch:
  - usr/lib/liblinx_vfs.so (Zero-PRoot VFS, SELinux memfd, unified real HOME/TMPDIR)
  - usr/lib/libandroid-shmem.so
  - usr/lib/alsa-lib/libasound_module_pcm_linx.so (ALSA PCM over Android AAudio)
  - usr/bin/linx-audio-check (microphone and speaker loopback)
  - etc/asound.conf (routes ALSA default -> plug -> linx 48kHz S16_LE stereo)
  - usr/bin/linx-wm (Native desktop, dynamic viewport, tiling window manager and XTest input)
  - usr/bin/{pkg,linx-pkg,linx-ctl,linx,linx-firefox,linx-x11-start,linx-setup-storage,termux-setup-storage,rish,linx-open,xdg-open,linx-diag}
"""

import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

MIRRORS = [
    "https://mirrors.dotsrc.org/archlinuxarm/aarch64",
    "https://de3.mirror.archlinuxarm.org/aarch64",
    "https://mirror.archlinuxarm.org/aarch64",
    "http://mirror.archlinuxarm.org/aarch64",
    "http://fl.us.mirror.archlinuxarm.org/aarch64",
]

SYSROOT_DEV_PKGS = ["xorgproto", "libxau", "libxdmcp", "libxcb", "xcb-util-keysyms", "alsa-lib"]


def download_rel(rel_path: str, dest: Path) -> None:
    last_err = None
    for m in MIRRORS:
        try:
            req = urllib.request.Request(f"{m}/{rel_path}", headers={"User-Agent": "LinxCoreBuilder/0.6"})
            with urllib.request.urlopen(req, timeout=40) as r, open(dest, "wb") as f:
                shutil.copyfileobj(r, f)
            return
        except Exception as e:
            last_err = e
    raise RuntimeError(f"Failed to download {rel_path}: {last_err}")


def fetch_minimal_dev_sysroot(sysroot: Path, cache: Path) -> None:
    db_file = cache / "extra.db"
    download_rel("extra/extra.db", db_file)

    pkg_files = {}
    with tarfile.open(db_file, "r:*") as tf:
        for member in tf.getmembers():
            if not member.name.endswith("/desc"):
                continue
            f = tf.extractfile(member)
            if not f:
                continue
            txt = f.read().decode("utf-8", errors="replace")
            nm = re.search(r"%NAME%\n([^\n]+)", txt)
            fn = re.search(r"%FILENAME%\n([^\n]+)", txt)
            if nm and fn and nm.group(1).strip() in SYSROOT_DEV_PKGS:
                pkg_files[nm.group(1).strip()] = fn.group(1).strip()

    for name in SYSROOT_DEV_PKGS:
        fn = pkg_files.get(name)
        if not fn:
            raise RuntimeError(f"Could not find {name} in extra.db")
        arc = cache / fn
        download_rel(f"extra/{fn}", arc)
        subprocess.run(
            [
                "tar",
                "--no-same-owner",
                "--warning=no-unknown-keyword",
                "--exclude=.PKGINFO",
                "--exclude=.MTREE",
                "--exclude=.BUILDINFO",
                "--exclude=.INSTALL",
                "-xf",
                str(arc),
                "-C",
                str(sysroot),
            ],
            check=True,
        )


def main() -> int:
    if len(sys.argv) < 2:
        print("Usage: build-core-patch.py <output_tar_gz>")
        return 1

    repo_root = Path(__file__).resolve().parent.parent
    out_tar = Path(sys.argv[1]).resolve()
    out_tar.parent.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="linx_core_") as tmp:
        work = Path(tmp)
        test_binary = work / "test_linx_vfs"
        subprocess.run(
            [
                "gcc", "-Wall", "-Wextra", "-Werror",
                "-I", str(repo_root / "native/linx-vfs"),
                str(repo_root / "native/linx-vfs/linx_path.c"),
                str(repo_root / "native/linx-vfs/tests/test_vfs.c"),
                "-o", str(test_binary),
            ],
            check=True,
        )
        subprocess.run([str(test_binary)], check=True)
        dev_sys = work / "dev-sysroot"
        cache = work / "cache"
        patch_root = work / "patch"
        (patch_root / "usr/lib/alsa-lib").mkdir(parents=True)
        (patch_root / "usr/bin").mkdir(parents=True)
        (patch_root / "etc").mkdir(parents=True)
        licenses = patch_root / "usr/share/licenses/linx"
        licenses.mkdir(parents=True)
        shutil.copyfile(repo_root / "native/linx-surface/OPEN-SANS-LICENSE", licenses / "OPEN-SANS-LICENSE")
        dev_sys.mkdir()
        cache.mkdir()

        print("[core-patch] Cross-compiling liblinx_vfs.so & libandroid-shmem.so...")
        subprocess.run(
            [
                "aarch64-linux-gnu-gcc",
                "-shared",
                "-fPIC",
                "-O2",
                "-Wall",
                "-Wextra",
                "-Wno-unused-parameter",
                # Interposed libc calls retain guards for nonconforming callers.
                "-Wno-nonnull-compare",
                "-Wl,-z,max-page-size=16384",
                "-I",
                str(repo_root / "native/linx-vfs"),
                str(repo_root / "native/linx-vfs/linx_path.c"),
                str(repo_root / "native/linx-vfs/linx_vfs.c"),
                str(repo_root / "native/linx-vfs/linx_dns.c"),
                "-ldl",
                "-o",
                str(patch_root / "usr/lib/liblinx_vfs.so"),
            ],
            check=True,
        )
        subprocess.run(
            [
                "aarch64-linux-gnu-gcc",
                "-shared",
                "-fPIC",
                "-O2",
                "-Wall",
                "-Wextra",
                "-Wno-unused-parameter",
                "-Wl,-z,max-page-size=16384",
                str(repo_root / "native/linx-vfs/linx_shmem.c"),
                "-lpthread",
                "-o",
                str(patch_root / "usr/lib/libandroid-shmem.so"),
            ],
            check=True,
        )

        print("[core-patch] Fetching minimal XCB + ALSA headers/libs & cross-compiling linx-wm + pcm_linx...")
        fetch_minimal_dev_sysroot(dev_sys, cache)
        subprocess.run(
            [
                "aarch64-linux-gnu-gcc",
                "-O2",
                "-Wall",
                "-Wextra",
                "-Wl,-z,max-page-size=16384",
                f"-I{dev_sys}/usr/include",
                f"-L{dev_sys}/usr/lib",
                f"-Wl,-rpath-link,{dev_sys}/usr/lib",
                str(repo_root / "native/linx-surface/linx_wm.c"),
                str(repo_root / "native/linx-surface/linx_desktop.c"),
                str(repo_root / "native/linx-surface/linx_cursor_x11.c"),
                "-Wl,--allow-shlib-undefined",
                "-lxcb",
                "-lxcb-xtest",
                "-lxcb-xfixes",
                "-lxcb-keysyms",
                "-o",
                str(patch_root / "usr/bin/linx-wm"),
            ],
            check=True,
        )
        subprocess.run(["aarch64-linux-gnu-strip", str(patch_root / "usr/bin/linx-wm")], check=True)
        os.chmod(patch_root / "usr/bin/linx-wm", 0o755)

        subprocess.run(
            [
                "aarch64-linux-gnu-gcc",
                "-shared",
                "-fPIC",
                "-DPIC",
                "-Wl,-z,defs",
                "-O2",
                "-Wall",
                "-Wextra",
                "-Wno-unused-parameter",
                "-Wl,-z,max-page-size=16384",
                f"-I{dev_sys}/usr/include",
                f"-L{dev_sys}/usr/lib",
                f"-Wl,-rpath-link,{dev_sys}/usr/lib",
                str(repo_root / "native/linx-audio/pcm_linx.c"),
                "-lasound",
                "-o",
                str(patch_root / "usr/lib/alsa-lib/libasound_module_pcm_linx.so"),
            ],
            check=True,
        )
        subprocess.run(
            ["aarch64-linux-gnu-strip", str(patch_root / "usr/lib/alsa-lib/libasound_module_pcm_linx.so")],
            check=True,
        )
        os.chmod(patch_root / "usr/lib/alsa-lib/libasound_module_pcm_linx.so", 0o755)

        subprocess.run(
            [
                "aarch64-linux-gnu-gcc", "-O2", "-Wall", "-Wextra", "-Werror",
                "-Wl,-z,max-page-size=16384",
                f"-I{dev_sys}/usr/include",
                f"-I{repo_root / 'native/linx-surface'}",
                f"-L{dev_sys}/usr/lib",
                f"-Wl,-rpath-link,{dev_sys}/usr/lib",
                "-Wl,--allow-shlib-undefined",
                str(repo_root / "native/linx-surface/linx_display_demo.c"),
                "-lxcb",
                "-o", str(patch_root / "usr/bin/linx-display-demo"),
            ],
            check=True,
        )
        subprocess.run(["aarch64-linux-gnu-strip", str(patch_root / "usr/bin/linx-display-demo")], check=True)

        subprocess.run(
            [
                "aarch64-linux-gnu-gcc", "-O2", "-Wall", "-Wextra", "-Werror",
                "-Wl,-z,max-page-size=16384",
                f"-I{dev_sys}/usr/include",
                f"-L{dev_sys}/usr/lib",
                f"-Wl,-rpath-link,{dev_sys}/usr/lib",
                # Target libasound resolves its own libc symbols in the Arch runtime.
                "-Wl,--allow-shlib-undefined",
                str(repo_root / "native/linx-audio/linx_audio_check.c"),
                "-lasound",
                "-o", str(patch_root / "usr/bin/linx-audio-check"),
            ],
            check=True,
        )
        subprocess.run(["aarch64-linux-gnu-strip", str(patch_root / "usr/bin/linx-audio-check")], check=True)

        (patch_root / "etc/asound.conf").write_text(
            'defaults.namehint.showall on\n\n'
            'pcm.linx_raw {\n'
            '    type linx\n'
            '    hint {\n'
            '        show off\n'
            '    }\n'
            '}\n\n'
            'pcm.linx_play {\n'
            '    type plug\n'
            '    slave {\n'
            '        pcm "linx_raw"\n'
            '        format S16_LE\n'
            '        channels 2\n'
            '        rate 48000\n'
            '    }\n'
            '    hint {\n'
            '        show on\n'
            '        description "Linx Android Speaker (AAudio)"\n'
            '    }\n'
            '}\n\n'
            'pcm.linx_cap {\n'
            '    type plug\n'
            '    slave {\n'
            '        pcm "linx_raw"\n'
            '        format S16_LE\n'
            '        channels 1\n'
            '        rate 48000\n'
            '    }\n'
            '    hint {\n'
            '        show on\n'
            '        description "Linx Android Microphone (AAudio)"\n'
            '    }\n'
            '}\n\n'
            'pcm.linx_loopback_raw {\n'
            '    type linx\n'
            '    mode "loopback"\n'
            '    hint {\n'
            '        show off\n'
            '    }\n'
            '}\n\n'
            'pcm.linx_monitor {\n'
            '    type plug\n'
            '    slave {\n'
            '        pcm "linx_loopback_raw"\n'
            '        format S16_LE\n'
            '        channels 2\n'
            '        rate 48000\n'
            '    }\n'
            '    hint {\n'
            '        show on\n'
            '        description "Monitor of Linx Audio (System Loopback)"\n'
            '    }\n'
            '}\n\n'
            'pcm.!default {\n'
            '    type asym\n'
            '    playback.pcm "linx_play"\n'
            '    capture.pcm "linx_cap"\n'
            '    hint {\n'
            '        show on\n'
            '        description "Linx Android Audio (Speaker & Microphone)"\n'
            '    }\n'
            '}\n',
            encoding="utf-8",
        )

        # Configure OpenAL Soft (used by Telegram Desktop for voice notes, calls, speaker & system-audio loopback)
        (patch_root / "etc/openal").mkdir(parents=True, exist_ok=True)
        (patch_root / "etc/openal/alsoft.conf").write_text(
            '[general]\n'
            'drivers = alsa\n'
            'channels = stereo\n'
            'frequency = 48000\n'
            'allow-moves = true\n\n'
            '[alsa]\n'
            'device = default\n'
            'capture = default\n'
            'custom-captures = Monitor of Linx Audio=linx_monitor\n'
            'mmap = false\n',
            encoding="utf-8",
        )

        for script in (repo_root / "rootfs/bin").iterdir():
            if script.is_file():
                dst = patch_root / "usr/bin" / script.name
                shutil.copy2(script, dst)
                os.chmod(dst, 0o755)

        for browser_link in ("xdg-open", "x-www-browser", "sensible-browser"):
            lnk = patch_root / "usr/bin" / browser_link
            if lnk.exists() or lnk.is_symlink():
                lnk.unlink()
            lnk.symlink_to("linx-open")

        # Bundle unified portable multi-distro CLI inside core patch too
        cli_src = repo_root / "cli/linx"
        if cli_src.is_file():
            dst_cli = patch_root / "usr/bin/linx-distro"
            shutil.copy2(cli_src, dst_cli)
            os.chmod(dst_cli, 0o755)
            distros_dst = patch_root / "usr/share/linx/distros"
            distros_dst.mkdir(parents=True, exist_ok=True)
            for plugin in (repo_root / "cli/distros").glob("*.sh"):
                shutil.copy2(plugin, distros_dst / plugin.name)

        apps_dir = patch_root / "usr/share/applications"
        apps_dir.mkdir(parents=True, exist_ok=True)
        (apps_dir / "linx-music.desktop").write_text(
            "[Desktop Entry]\n"
            "Type=Application\n"
            "Name=Linx Music\n"
            "Comment=Play music from Android local storage\n"
            "Exec=/usr/bin/linx-music\n"
            "Icon=audio-x-generic\n"
            "Categories=AudioVideo;Audio;Player;\n"
            "Terminal=false\n",
            encoding="utf-8",
        )

        subprocess.run(
            [
                "tar", "--format=ustar", "--sort=name", "--mtime=@0",
                "--owner=0", "--group=0", "--numeric-owner",
                "-czf", str(out_tar), "-C", str(patch_root), ".",
            ],
            check=True,
        )

    sz_kb = out_tar.stat().st_size / 1024.0
    print(f"[core-patch] Built {out_tar} ({sz_kb:.1f} KB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())

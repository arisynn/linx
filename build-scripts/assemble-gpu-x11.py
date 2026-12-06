#!/usr/bin/env python3
"""
Downloads Arch Linux ARM64 X11 + GPU packages into a clean staging overlay
for compiling linx-wm & Mesa Turnip KGSL, and packs linx-gpu-x11-adreno.tar.gz.
"""

import os
import re
import shutil
import subprocess
import sys
import tarfile
import urllib.request
from pathlib import Path

MIRRORS = [
    "https://mirror.archlinuxarm.org/aarch64",
    "https://mirrors.dotsrc.org/archlinuxarm/aarch64",
    "https://de3.mirror.archlinuxarm.org/aarch64",
]

GPU_X11_PACKAGES = [
    # X11 server + xkb + minimal tools
    "xorg-server-xvfb",
    "xorg-xkbcomp",
    "xkeyboard-config",
    "xorg-xauth",
    "xterm",
    "ttf-dejavu",
    "libxcb",
    "xcb-util-keysyms",
    "libx11",
    "libxext",
    "libxfixes",
    "libxdamage",
    "libxrandr",
    "libxrender",
    "libxshmfence",
    "libxxf86vm",
    "libxkbfile",
    "libxfont2",
    "libxtst",
    "xorgproto",
    # Vulkan + Mesa Zink + GL/EGL + Test apps
    "vulkan-icd-loader",
    "vulkan-headers",
    "vulkan-tools",
    "libglvnd",
    "libdrm",
    "mesa",
    "mesa-utils",
    "wayland",
    "wayland-protocols",
    "expat",
    "libelf",
    "zstd",
    "zlib",
]

# Base packages already in linx-rootfs-base (skip re-packing glibc/systemd)
SKIP_PACKAGES = {
    "glibc",
    "gcc-libs",
    "filesystem",
    "bash",
    "systemd",
    "systemd-sysvcompat",
    "linux-aarch64",
    "linux-api-headers",
    "llvm-libs",
    "llvm",
    "clang",
    "spirv-llvm-translator",
    "libclc",
    "mesa-vulkan-drivers",
    "vulkan-radeon",
    "vulkan-swrast",
    "vulkan-nouveau",
    "vulkan-panfrost",
    "vulkan-broadcom",
    "dbus-broker",
    "dbus-broker-units",
    "shadow",
    "pam",
    "pambase",
    "util-linux",
}


def download_with_fallback(rel_path: str, dest: Path) -> None:
    last_err = None
    for mirror in MIRRORS:
        url = f"{mirror}/{rel_path}"
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "LinxGpuBuilder/0.3"})
            with urllib.request.urlopen(req, timeout=45) as resp, open(dest, "wb") as out:
                shutil.copyfileobj(resp, out)
            return
        except Exception as exc:
            last_err = exc
    raise RuntimeError(f"Failed to download {rel_path}: {last_err}")


def parse_desc(text: str) -> dict:
    fields = {}
    current = None
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("%") and line.endswith("%"):
            current = line.strip("%")
            fields.setdefault(current, [])
        elif current and line:
            fields[current].append(line)
    return fields


def load_repo_db(repo: str, work_dir: Path) -> tuple[dict, dict]:
    db_file = work_dir / f"{repo}.db"
    if not db_file.exists():
        print(f"[gpu-x11] Fetching {repo}.db ...")
        download_with_fallback(f"{repo}/{repo}.db", db_file)

    packages = {}
    provides = {}
    dir_data: dict[str, dict] = {}
    with tarfile.open(db_file, "r:*") as tf:
        for member in tf.getmembers():
            if not (member.name.endswith("/desc") or member.name.endswith("/depends")):
                continue
            f = tf.extractfile(member)
            if not f:
                continue
            pkg_dir = member.name.rsplit("/", 1)[0]
            parsed = parse_desc(f.read().decode("utf-8", errors="replace"))
            slot = dir_data.setdefault(pkg_dir, {})
            for k, v in parsed.items():
                slot.setdefault(k, []).extend(v)

    for data in dir_data.values():
        name = data.get("NAME", [""])[0]
        filename = data.get("FILENAME", [""])[0]
        if not name or not filename:
            continue
        packages[name] = {
            "name": name,
            "repo": repo,
            "filename": filename,
            "depends": data.get("DEPENDS", []),
        }
        provides[name] = name
        for prov in data.get("PROVIDES", []):
            base = re.split(r"[><=]", prov)[0]
            provides.setdefault(base, name)
    return packages, provides


def main() -> int:
    if len(sys.argv) < 3:
        print("Usage: assemble-gpu-x11.py <staging_dir> <pkg_cache_dir>")
        return 1

    staging = Path(sys.argv[1]).resolve()
    cache = Path(sys.argv[2]).resolve()
    staging.mkdir(parents=True, exist_ok=True)
    cache.mkdir(parents=True, exist_ok=True)

    all_pkgs = {}
    all_provides = {}
    for repo in ("core", "extra"):
        p, pr = load_repo_db(repo, cache)
        all_pkgs.update(p)
        for k, v in pr.items():
            all_provides.setdefault(k, v)

    resolved = []
    visited = set()

    def resolve(spec: str):
        base = re.split(r"[><=]", spec)[0].strip()
        if not base or base in SKIP_PACKAGES:
            return
        name = all_provides.get(base, base)
        if name in visited or name in SKIP_PACKAGES:
            return
        if name not in all_pkgs:
            return
        visited.add(name)
        for dep in all_pkgs[name]["depends"]:
            resolve(dep)
        resolved.append(name)

    for pkg in GPU_X11_PACKAGES:
        resolve(pkg)

    print(f"[gpu-x11] Resolved {len(resolved)} packages: {', '.join(resolved)}")

    for d in ("usr/bin", "usr/lib", "usr/include", "usr/share/vulkan/icd.d"):
        (staging / d).mkdir(parents=True, exist_ok=True)

    for name in resolved:
        info = all_pkgs[name]
        archive = cache / info["filename"]
        if not archive.exists():
            print(f"[gpu-x11] Downloading {info['repo']}/{info['filename']} ...")
            download_with_fallback(f"{info['repo']}/{info['filename']}", archive)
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
                str(archive),
                "-C",
                str(staging),
            ],
            check=True,
        )

    # Remove software Vulkan ICDs (lvp / SwiftShader) to enforce strict GPU-First policy!
    icd_dir = staging / "usr/share/vulkan/icd.d"
    if icd_dir.is_dir():
        for f in icd_dir.iterdir():
            if "lvp" in f.name.lower() or "swiftshader" in f.name.lower():
                print(f"[gpu-x11] Removing software ICD: {f.name}")
                f.unlink()

    print(f"[gpu-x11] Sysroot staging ready at {staging}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

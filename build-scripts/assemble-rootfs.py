#!/usr/bin/env python3
"""
Assembles a minimal, zero-PRoot Arch Linux ARM64 glibc RootFS bundle
(linx-rootfs-base.tar.gz) with liblinx_vfs.so, libandroid-shmem.so,
linx-pkg, and linx-open pre-installed.
"""

import os
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

MIRRORS = [
    "http://mirror.archlinuxarm.org/aarch64",
    "http://fl.us.mirror.archlinuxarm.org/aarch64",
    "http://de.mirror.archlinuxarm.org/aarch64",
]

BASE_PACKAGES = [
    "filesystem",
    "glibc",
    "gcc-libs",
    "bash",
    "readline",
    "ncurses",
    "coreutils",
    "findutils",
    "grep",
    "sed",
    "gawk",
    "tar",
    "gzip",
    "xz",
    "zstd",
    "bzip2",
    "zlib",
    "openssl",
    "ca-certificates",
    "ca-certificates-mozilla",
    "curl",
    "file",
    "which",
    "less",
    "nano",
]

SKIP_PACKAGES = {
    "systemd",
    "systemd-libs",
    "systemd-sysvcompat",
    "linux-aarch64",
    "linux-api-headers",
    "iana-etc",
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
            req = urllib.request.Request(url, headers={"User-Agent": "LinxBuilder/0.2"})
            with urllib.request.urlopen(req, timeout=45) as resp, open(dest, "wb") as out:
                shutil.copyfileobj(resp, out)
            return
        except Exception as exc:
            last_err = exc
    raise RuntimeError(f"Failed to download {rel_path} from all mirrors: {last_err}")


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
    print(f"[assemble] Fetching {repo}.db ...")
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
        deps = data.get("DEPENDS", [])
        entry = {
            "name": name,
            "repo": repo,
            "filename": filename,
            "depends": deps,
        }
        packages[name] = entry
        provides[name] = name
        for prov in data.get("PROVIDES", []):
            base = re.split(r"[><=]", prov)[0]
            provides.setdefault(base, name)
    return packages, provides


def patch_glibc_android_seccomp(rootfs: Path) -> None:
    """
    Patches AArch64 glibc syscalls blocked by Android seccomp-bpf (SIGSYS / signal 31)
    to return -ENOSYS (-38), allowing 100% native zero-PRoot execution on Android 14-16.
    """
    def mov_x8(imm: int) -> bytes:
        return struct.pack("<I", 0xD2800008 | (imm << 5))

    def mov_w8(imm: int) -> bytes:
        return struct.pack("<I", 0x52800008 | (imm << 5))

    svc_0 = struct.pack("<I", 0xD4000001)
    ret_enosys = struct.pack("<I", 0x928004A0)  # movn x0, #37 => x0 = -38 (-ENOSYS)
    ret_zero = struct.pack("<I", 0xD2800000)    # movz x0, #0  => x0 = 0 (success no-op)

    # Syscalls that must return -ENOSYS so glibc falls back to older syscalls
    blocked_enosys = [
        (99, "set_robust_list"),
        (100, "get_robust_list"),
        (180, "mq_open"),
        (181, "mq_unlink"),
        (184, "mq_notify"),
        (185, "mq_getsetattr"),
        (186, "msgget"),
        (187, "msgctl"),
        (190, "semget"),
        (191, "semctl"),
        (192, "semop"),
        (234, "mbind"),
        (288, "pkey_mprotect"),
        (289, "pkey_alloc"),
        (290, "pkey_free"),
        (293, "rseq"),
        (428, "open_tree"),
        (429, "move_mount"),
        (430, "fsopen"),
        (431, "fsconfig"),
        (432, "fsmount"),
        (433, "fspick"),
        (435, "clone3"),
        (436, "close_range"),
        (437, "openat2"),
        (439, "faccessat2"),
        (441, "epoll_pwait2"),
        (442, "mount_setattr"),
        (448, "process_mrelease"),
        (449, "futex_waitv"),
        (450, "set_mempolicy_home_node"),
        (451, "cachestat"),
        (452, "fchmodat2"),
        (453, "map_shadow_stack"),
        (454, "futex_wake"),
        (455, "futex_wait"),
        (456, "futex_requeue"),
        (457, "statmount"),
        (458, "listmount"),
        (462, "mseal"),
    ]
    # UID/GID dropping calls (e.g. Xvfb Popen calling setgid(getgid()) / setuid(getuid()))
    # must return 0 (no-op success) inside Android's single-UID sandbox instead of failing!
    blocked_noop_zero = [
        (143, "setregid"),
        (144, "setgid"),
        (145, "setreuid"),
        (146, "setuid"),
        (147, "setresuid"),
        (149, "setresgid"),
        (151, "setfsuid"),
        (152, "setfsgid"),
        (159, "setgroups"),
    ]
    targets = {}
    for num, name in blocked_enosys:
        targets[mov_x8(num)] = (name, ret_enosys)
        targets[mov_w8(num)] = (name, ret_enosys)
    for num, name in blocked_noop_zero:
        targets[mov_x8(num)] = (name, ret_zero)
        targets[mov_w8(num)] = (name, ret_zero)

    for rel in ("usr/lib/libc.so.6", "usr/lib/ld-linux-aarch64.so.1"):
        p = rootfs / rel
        if not p.exists():
            continue
        data = bytearray(p.read_bytes())
        patched = 0
        i = 0
        while True:
            idx = data.find(svc_0, i)
            if idx < 0:
                break
            if idx % 4 == 0:
                for back in range(4, 68, 4):
                    pos = idx - back
                    if pos < 0:
                        break
                    ins = bytes(data[pos : pos + 4])
                    if ins in targets:
                        name, repl = targets[ins]
                        data[idx : idx + 4] = repl
                        patched += 1
                        mode = "0" if repl == ret_zero else "-ENOSYS"
                        print(f"[assemble] Patched {name} -> {mode} in {rel} +0x{idx:x}")
                        break
            i = idx + 4
        if patched:
            p.write_bytes(data)


def main() -> int:
    if len(sys.argv) < 4:
        print("Usage: assemble-rootfs.py <vfs_lib_dir> <rootfs_overlay_dir> <output_tar_gz>")
        return 1

    vfs_lib_dir = Path(sys.argv[1]).resolve()
    overlay_dir = Path(sys.argv[2]).resolve()
    output_tar_gz = Path(sys.argv[3]).resolve()
    output_tar_gz.parent.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="linx_rootfs_") as tmp:
        work = Path(tmp)
        pkgs_cache = work / "pkgs"
        rootfs = work / "rootfs"
        pkgs_cache.mkdir()
        rootfs.mkdir()

        all_pkgs = {}
        all_provides = {}
        for repo in ("core", "extra"):
            p, pr = load_repo_db(repo, work)
            all_pkgs.update(p)
            for k, v in pr.items():
                all_provides.setdefault(k, v)

        # Resolve dependency graph
        resolved_order = []
        visited = set()

        def resolve(spec: str):
            base = re.split(r"[><=]", spec)[0].strip()
            if not base or base in SKIP_PACKAGES:
                return
            pkg_name = all_provides.get(base, base)
            if pkg_name in visited or pkg_name in SKIP_PACKAGES:
                return
            if pkg_name not in all_pkgs:
                print(f"[assemble] Skipping unresolved/virtual dep: {spec}")
                return
            visited.add(pkg_name)
            for dep in all_pkgs[pkg_name]["depends"]:
                resolve(dep)
            resolved_order.append(pkg_name)

        for pkg in BASE_PACKAGES:
            resolve(pkg)

        print(f"[assemble] Resolved {len(resolved_order)} packages: {', '.join(resolved_order)}")

        # Create Arch merged-usr symlinks before extraction
        for d in ("usr/bin", "usr/lib", "usr/share", "etc", "home/linx", "tmp", "var/cache/linx-pkg", "var/lib/linx-pkg", "run", "opt"):
            (rootfs / d).mkdir(parents=True, exist_ok=True)

        for link, target in [("bin", "usr/bin"), ("sbin", "usr/bin"), ("lib", "usr/lib"), ("lib64", "usr/lib")]:
            lp = rootfs / link
            if not lp.exists() and not lp.is_symlink():
                lp.symlink_to(target)

        # Download & extract each Arch ARM64 package
        for name in resolved_order:
            info = all_pkgs[name]
            archive = pkgs_cache / info["filename"]
            print(f"[assemble] Downloading {info['repo']}/{info['filename']} ...")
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
                    str(rootfs),
                ],
                check=True,
            )

        # Install Linx native zero-PRoot shared libraries
        for so_name in ("liblinx_vfs.so", "libandroid-shmem.so"):
            src = vfs_lib_dir / so_name
            if not src.exists():
                raise FileNotFoundError(f"Missing compiled native library: {src}")
            dst = rootfs / "usr/lib" / so_name
            shutil.copy2(src, dst)
            os.chmod(dst, 0o755)

        # Install pkg (Termux-style), linx-pkg alias, linx-open (+ xdg-open), linx-x11-start, linx-firefox
        for script_name in ("pkg", "linx-open", "linx-x11-start", "linx-firefox"):
            src = overlay_dir / "bin" / script_name
            if not src.exists():
                continue
            dst = rootfs / "usr/bin" / script_name
            shutil.copy2(src, dst)
            os.chmod(dst, 0o755)

        linx_pkg = rootfs / "usr/bin/linx-pkg"
        if linx_pkg.exists() or linx_pkg.is_symlink():
            linx_pkg.unlink()
        linx_pkg.symlink_to("pkg")

        xdg_open = rootfs / "usr/bin/xdg-open"
        if xdg_open.exists() or xdg_open.is_symlink():
            xdg_open.unlink()
        xdg_open.symlink_to("linx-open")

        # Write minimal essential /etc files
        (rootfs / "etc/os-release").write_text(
            'NAME="Linx"\n'
            'PRETTY_NAME="Linx Linux ARM64"\n'
            'ID=linx\n'
            'ID_LIKE=arch\n'
            'VERSION_ID="0.4.0"\n',
            encoding="utf-8",
        )
        (rootfs / "etc/resolv.conf").write_text(
            "nameserver 1.1.1.1\nnameserver 8.8.8.8\n",
            encoding="utf-8",
        )
        (rootfs / "etc/hosts").write_text(
            "127.0.0.1 localhost\n::1 localhost\n",
            encoding="utf-8",
        )
        (rootfs / "etc/passwd").write_text(
            "root:x:0:0:root:/root:/bin/bash\n"
            "linx:x:1000:1000:Linx User:/home/linx:/bin/bash\n",
            encoding="utf-8",
        )
        (rootfs / "etc/group").write_text(
            "root:x:0:\nlinx:x:1000:\n",
            encoding="utf-8",
        )
        (rootfs / "etc/nsswitch.conf").write_text(
            "passwd: files\ngroup: files\nhosts: files dns\n",
            encoding="utf-8",
        )
        (rootfs / "etc/bash.bashrc").write_text(
            'export PS1="\\[\\e[1;36m\\]linx\\[\\e[0m\\]:\\[\\e[1;32m\\]\\w\\[\\e[0m\\]\\$ "\n'
            'alias ls="ls --color=auto"\n'
            'alias ll="ls -la --color=auto"\n',
            encoding="utf-8",
        )
        (rootfs / "home/linx/.bashrc").write_text(
            'source /etc/bash.bashrc\n',
            encoding="utf-8",
        )
        (rootfs / "var/lib/linx-pkg/installed.txt").write_text(
            "\n".join(sorted(set(resolved_order))) + "\n",
            encoding="utf-8",
        )

        # Patch glibc syscalls blocked by Android seccomp (zero-PRoot Android 14-16 support!)
        patch_glibc_android_seccomp(rootfs)

        # Ensure TLS root CA bundle exists out-of-the-box for curl & linx-pkg
        host_ca = Path("/etc/ssl/certs/ca-certificates.crt")
        if host_ca.exists():
            ca_dst = rootfs / "etc/ssl/certs/ca-certificates.crt"
            ca_dst.parent.mkdir(parents=True, exist_ok=True)
            if ca_dst.is_symlink() or ca_dst.exists():
                ca_dst.unlink()
            shutil.copy2(host_ca, ca_dst)

        # Strip bulky docs/manpages/locales to keep base RootFS fast & slim
        for trim_rel in ("usr/share/doc", "usr/share/man", "usr/share/info", "usr/share/gtk-doc", "usr/include"):
            tp = rootfs / trim_rel
            if tp.is_dir():
                shutil.rmtree(tp, ignore_errors=True)

        # Pack cleanly with --hard-dereference (Android SELinux forbids link() hardlinks)
        print(f"[assemble] Packing {output_tar_gz} ...")
        subprocess.run(
            ["tar", "--hard-dereference", "--format=pax", "-czf", str(output_tar_gz), "-C", str(rootfs), "."],
            check=True,
        )

    size_mb = output_tar_gz.stat().st_size / (1024 * 1024)
    print(f"[assemble] Done! {output_tar_gz.name} = {size_mb:.2f} MB")
    return 0


if __name__ == "__main__":
    sys.exit(main())

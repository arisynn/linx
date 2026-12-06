#!/usr/bin/env bash
# Install portable Linx CLI & PRoot-free runtime libraries into Termux ($PREFIX)
set -euo pipefail

SCRIPT_DIR="$(cd -P "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
PREFIX_DIR="${PREFIX:-/data/data/com.termux/files/usr}"

mkdir -p "$PREFIX_DIR/bin" "$PREFIX_DIR/share/linx/distros" "$PREFIX_DIR/lib/linx"

install -m 755 "$SCRIPT_DIR/linx" "$PREFIX_DIR/bin/linx"
if command -v termux-fix-shebang >/dev/null 2>&1; then
    termux-fix-shebang "$PREFIX_DIR/bin/linx"
elif [ -x "$PREFIX_DIR/bin/bash" ]; then
    sed -i "1s|^#!.*|#!$PREFIX_DIR/bin/bash|" "$PREFIX_DIR/bin/linx"
fi
cp -f "$SCRIPT_DIR/distros/"*.sh "$PREFIX_DIR/share/linx/distros/"

# Install glibc ARM64 runtime libraries (liblinx_vfs.so, libandroid-shmem.so) from best local source
CORE_PATCH=""
for cand in \
    "/sdcard/Download/linx-core-patch.tar.gz" \
    "$REPO_ROOT/android/app/src/main/assets/linx-core-patch.tgz" \
    "$REPO_ROOT/dist/linx-core-patch.tar.gz"; do
    if [ -f "$cand" ]; then
        CORE_PATCH="$cand"
        break
    fi
done

if [ -n "$CORE_PATCH" ]; then
    TMP_EXT="$(mktemp -d)"
    tar -xzf "$CORE_PATCH" -C "$TMP_EXT" 2>/dev/null || true
    VFS_SO="$(find "$TMP_EXT" -name 'liblinx_vfs.so' -type f | head -n 1 || true)"
    SHM_SO="$(find "$TMP_EXT" -name 'libandroid-shmem.so' -type f | head -n 1 || true)"
    [ -n "$VFS_SO" ] && install -m 755 "$VFS_SO" "$PREFIX_DIR/lib/linx/liblinx_vfs.so"
    [ -n "$SHM_SO" ] && install -m 755 "$SHM_SO" "$PREFIX_DIR/lib/linx/libandroid-shmem.so"
    rm -rf "$TMP_EXT"
    echo "[linx] Installed runtime VFS libraries from $CORE_PATCH -> $PREFIX_DIR/lib/linx/"
elif [ -f "$HOME/linx-rootfs/usr/lib/liblinx_vfs.so" ]; then
    install -m 755 "$HOME/linx-rootfs/usr/lib/liblinx_vfs.so" "$PREFIX_DIR/lib/linx/liblinx_vfs.so"
    [ -f "$HOME/linx-rootfs/usr/lib/libandroid-shmem.so" ] && install -m 755 "$HOME/linx-rootfs/usr/lib/libandroid-shmem.so" "$PREFIX_DIR/lib/linx/libandroid-shmem.so"
    echo "[linx] Installed runtime VFS libraries from ~/linx-rootfs -> $PREFIX_DIR/lib/linx/"
else
    echo "[linx] WARN: liblinx_vfs.so not found locally yet. Place liblinx_vfs.so in $PREFIX_DIR/lib/linx/."
fi

# Auto-adopt ~/linx-rootfs as 'arch' if present and not yet registered
if [ -d "$HOME/linx-rootfs/usr" ] && [ ! -e "${XDG_DATA_HOME:-$HOME/.local/share}/linx/distros/arch" ]; then
    "$PREFIX_DIR/bin/linx" import arch "$HOME/linx-rootfs"
fi

echo "[linx] Termux installation complete! Try: linx list && linx doctor arch"

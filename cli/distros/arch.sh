# Linx Distro Plugin — Arch Linux ARM64

DISTRO_ID="arch"
DISTRO_NAME="Arch Linux ARM64"
DISTRO_PKG="pacman"
DISTRO_LXC_KEY="archlinux;current;arm64;default"
DISTRO_EST_SIZE_MB="178"

distro_resolve_download() {
    linx_resolve_lxc_image "$DISTRO_LXC_KEY"
}

distro_bootstrap() {
    local rootfs="$1"
    mkdir -p "$rootfs/etc" "$rootfs/tmp" "$rootfs/run" "$rootfs/var/tmp" "$rootfs/root" "$rootfs/home/linx"
    chmod 1777 "$rootfs/tmp" "$rootfs/var/tmp" 2>/dev/null || true

    linx_write_common_etc "$rootfs" "arch"

    # Configure pacman for non-root PRoot-free operation
    if [ -f "$rootfs/etc/pacman.conf" ]; then
        sed -i 's/^CheckSpace/#CheckSpace/' "$rootfs/etc/pacman.conf" 2>/dev/null || true
        if ! grep -q '^DisableSandbox' "$rootfs/etc/pacman.conf" 2>/dev/null; then
            sed -i '/^\[options\]/a DisableSandbox' "$rootfs/etc/pacman.conf" 2>/dev/null || true
        fi
    fi

    # Ensure reliable Arch Linux ARM mirrorlist
    if [ -d "$rootfs/etc/pacman.d" ]; then
        cat > "$rootfs/etc/pacman.d/mirrorlist" <<'EOF'
Server = https://mirrors.dotsrc.org/archlinuxarm/$arch/$repo
Server = https://de3.mirror.archlinuxarm.org/$arch/$repo
Server = http://mirror.archlinuxarm.org/$arch/$repo
EOF
    fi

    # Ensure linx user exists in /etc/passwd and /etc/group
    if [ -f "$rootfs/etc/passwd" ] && ! grep -q '^linx:' "$rootfs/etc/passwd"; then
        echo "linx:x:1000:1000:Linx User:/home/linx:/bin/bash" >> "$rootfs/etc/passwd"
    fi
    if [ -f "$rootfs/etc/group" ] && ! grep -q '^linx:' "$rootfs/etc/group"; then
        echo "linx:x:1000:" >> "$rootfs/etc/group"
    fi
}

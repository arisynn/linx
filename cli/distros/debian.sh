# Linx Distro Plugin — Debian 13 (Trixie) ARM64

DISTRO_ID="debian"
DISTRO_NAME="Debian 13 (Trixie) ARM64"
DISTRO_PKG="apt"
DISTRO_LXC_KEY="debian;trixie;arm64;default"
DISTRO_EST_SIZE_MB="90"

distro_resolve_download() {
    linx_resolve_lxc_image "$DISTRO_LXC_KEY"
}

distro_bootstrap() {
    local rootfs="$1"
    mkdir -p "$rootfs/etc/apt/apt.conf.d" "$rootfs/etc/dpkg/dpkg.cfg.d" \
             "$rootfs/usr/sbin" "$rootfs/tmp" "$rootfs/run" "$rootfs/var/tmp" \
             "$rootfs/var/lib/apt/lists/partial" "$rootfs/var/cache/apt/archives/partial" \
             "$rootfs/root" "$rootfs/home/linx"
    chmod 1777 "$rootfs/tmp" "$rootfs/var/tmp" 2>/dev/null || true

    linx_write_common_etc "$rootfs" "debian"
    linx_bootstrap_debian_family "$rootfs"
}

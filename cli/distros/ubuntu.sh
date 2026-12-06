# Linx Distro Plugin — Ubuntu 24.04 LTS (Noble) ARM64

DISTRO_ID="ubuntu"
DISTRO_NAME="Ubuntu 24.04 LTS (Noble) ARM64"
DISTRO_PKG="apt"
DISTRO_LXC_KEY="ubuntu;noble;arm64;default"
DISTRO_EST_SIZE_MB="30"

distro_resolve_download() {
    local base_url="https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release"
    local filename
    filename=$(curl -fsSL "$base_url/" 2>/dev/null | grep -oE 'ubuntu-base-24\.04\.[0-9]+-base-arm64\.tar\.gz' | sort -u | tail -n 1 || true)
    if [ -n "$filename" ]; then
        local sha=""
        sha=$(curl -fsSL "$base_url/SHA256SUMS" 2>/dev/null | awk -v f="$filename" '$2 == "*"f || $2 == f {print $1; exit}' || true)
        printf '%s\t%s\t%s\n' "$base_url/$filename" "$sha" "$filename"
        return 0
    fi
    linx_resolve_lxc_image "$DISTRO_LXC_KEY"
}

distro_bootstrap() {
    local rootfs="$1"
    mkdir -p "$rootfs/etc/apt/apt.conf.d" "$rootfs/etc/dpkg/dpkg.cfg.d" \
             "$rootfs/usr/sbin" "$rootfs/tmp" "$rootfs/run" "$rootfs/var/tmp" \
             "$rootfs/var/lib/apt/lists/partial" "$rootfs/var/cache/apt/archives/partial" \
             "$rootfs/root" "$rootfs/home/linx"
    chmod 1777 "$rootfs/tmp" "$rootfs/var/tmp" 2>/dev/null || true

    linx_write_common_etc "$rootfs" "ubuntu"
    linx_bootstrap_debian_family "$rootfs"
}

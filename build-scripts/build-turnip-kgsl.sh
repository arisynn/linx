#!/usr/bin/env bash
# Cross-compiles Mesa Turnip Vulkan KGSL (libvulkan_freedreno.so) for AArch64 glibc
# targeting Qualcomm Adreno 750 (/dev/kgsl-3d0) with ZERO LLVM dependency!
set -euo pipefail

SYSROOT="$(realpath "$1")"
OUT_PREFIX="$(realpath "$2")"
MESA_TAG="${MESA_TAG:-mesa-26.3.1}"

WORKDIR="$(mktemp -d /tmp/linx_mesa_XXXXXX)"
trap 'rm -rf "$WORKDIR"' EXIT

echo "[turnip-kgsl] Cloning Mesa ${MESA_TAG} (shallow)..."
git clone --depth 1 --branch "${MESA_TAG}" https://gitlab.freedesktop.org/mesa/mesa.git "${WORKDIR}/mesa"

# Rewrite pkg-config prefix paths inside Arch ARM64 sysroot so meson finds arm64 headers/libs cleanly
find "${SYSROOT}/usr/lib/pkgconfig" "${SYSROOT}/usr/share/pkgconfig" -name '*.pc' 2>/dev/null | while read -r pc; do
    sed -i \
      -e "s|^prefix=/usr|prefix=${SYSROOT}/usr|g" \
      -e "s|^libdir=/usr/lib|libdir=${SYSROOT}/usr/lib|g" \
      -e "s|^includedir=/usr/include|includedir=${SYSROOT}/usr/include|g" \
      "$pc"
done

CROSS_FILE="${WORKDIR}/aarch64-cross.ini"
cat > "${CROSS_FILE}" <<EOF
[binaries]
c = 'aarch64-linux-gnu-gcc'
cpp = 'aarch64-linux-gnu-g++'
ar = 'aarch64-linux-gnu-ar'
strip = 'aarch64-linux-gnu-strip'
pkg-config = 'pkg-config'

[built-in options]
c_args = ['-I${SYSROOT}/usr/include', '-O2']
cpp_args = ['-I${SYSROOT}/usr/include', '-O2']
c_link_args = ['-L${SYSROOT}/usr/lib', '-Wl,-rpath-link,${SYSROOT}/usr/lib', '-Wl,-z,max-page-size=16384']
cpp_link_args = ['-L${SYSROOT}/usr/lib', '-Wl,-rpath-link,${SYSROOT}/usr/lib', '-Wl,-z,max-page-size=16384']

[properties]
pkg_config_libdir = '${SYSROOT}/usr/lib/pkgconfig:${SYSROOT}/usr/share/pkgconfig'
sys_root = '${SYSROOT}'
needs_exe_wrapper = true

[host_machine]
system = 'linux'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
EOF

echo "[turnip-kgsl] Configuring Mesa Turnip KGSL..."
PKG_CONFIG_SYSROOT_DIR="" \
PKG_CONFIG_LIBDIR="${SYSROOT}/usr/lib/pkgconfig:${SYSROOT}/usr/share/pkgconfig" \
meson setup "${WORKDIR}/build" "${WORKDIR}/mesa" \
  --cross-file "${CROSS_FILE}" \
  --prefix=/usr \
  --buildtype=release \
  -Dplatforms=x11 \
  -Dgallium-drivers= \
  -Dvulkan-drivers=freedreno \
  -Dfreedreno-kmds=kgsl \
  -Dglx=disabled \
  -Degl=disabled \
  -Dgles1=disabled \
  -Dgles2=disabled \
  -Dopengl=false \
  -Dllvm=disabled \
  -Dzstd=enabled \
  -Dbuild-tests=false

echo "[turnip-kgsl] Compiling libvulkan_freedreno.so..."
ninja -C "${WORKDIR}/build" -j"$(nproc)"

DESTDIR="${OUT_PREFIX}" ninja -C "${WORKDIR}/build" install

# Ensure freedreno_icd.aarch64.json points to standard /usr/lib/libvulkan_freedreno.so
mkdir -p "${OUT_PREFIX}/usr/share/vulkan/icd.d"
cat > "${OUT_PREFIX}/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json" <<'EOF'
{
    "ICD": {
        "api_version": "1.3.296",
        "library_path": "/usr/lib/libvulkan_freedreno.so"
    },
    "file_format_version": "1.0.0"
}
EOF

echo "[turnip-kgsl] Built artifacts:"
ls -lh "${OUT_PREFIX}/usr/lib/libvulkan_freedreno.so" "${OUT_PREFIX}/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json"
file "${OUT_PREFIX}/usr/lib/libvulkan_freedreno.so"

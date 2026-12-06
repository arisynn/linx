#!/usr/bin/env bash
# Reproducible real-device smoke test suite for Linx v2.0 (PRoot-free Arch / Ubuntu / Debian)
set -euo pipefail

PASS=0
FAIL=0

check() {
    local label="$1"
    shift
    if "$@" >/dev/null 2>&1; then
        printf '  [PASS] %s\n' "$label"
        PASS=$((PASS + 1))
    else
        printf '  [FAIL] %s\n' "$label" >&2
        FAIL=$((FAIL + 1))
    fi
}

echo "=== Linx v2.0 Multi-Distro Real-Device Smoke Suite ==="
command -v linx >/dev/null 2>&1 || { echo "linx CLI not installed in PATH"; exit 1; }

check "linx list" linx list

LIST_OUT="$(linx list)"
for d in arch ubuntu debian; do
    if ! printf '%s\n' "$LIST_OUT" | grep -qE "^${d}[[:space:]].*[[:space:]]installed[[:space:]]"; then
        echo "--- Skipping $d (not installed) ---"
        continue
    fi
    echo "--- Testing distro: $d ---"
    check "$d: PRoot-free boot + fakeroot uid=0" linx run "$d" bash -c '[ "$(id -u)" = "0" ] && [ "$(id -g)" = "0" ]'
    check "$d: /etc virtual owner 0:0"          linx run "$d" bash -c '[ "$(stat -c %u:%g /etc)" = "0:0" ]'
    check "$d: /proc/self/exe accurate"         linx run "$d" bash -c 'readlink /proc/self/exe | grep -q readlink'
    check "$d: POSIX /dev/shm writable"         linx run "$d" bash -c 'touch /dev/shm/.linx_smoke && rm -f /dev/shm/.linx_smoke'
    check "$d: DNS getaddrinfo resolution"      linx run "$d" bash -c 'getent ahosts example.com >/dev/null'
    check "$d: non-root --user linx mode"       linx login "$d" --user linx -- bash -c '[ "$(id -u)" != "0" ]'
    check "$d: GPU tier override llvmpipe"      linx login "$d" --gpu llvmpipe -- bash -c '[ "$LINX_GPU_TIER" = "llvmpipe" ] && [ "$GALLIUM_DRIVER" = "llvmpipe" ]'
    check "$d: linx gpu-probe"                  linx gpu-probe "$d"
done

echo "=== Summary: $PASS passed, $FAIL failed ==="
[ "$FAIL" -eq 0 ]

#ifndef LINX_PATH_H
#define LINX_PATH_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Returns the configured LINX_ROOTFS directory (without trailing slash),
 * or NULL if LINX_ROOTFS is unset/empty.
 */
const char* linx_get_rootfs(void);

/**
 * Translates a Linux FHS path (e.g. "/usr/bin/bash", "/etc/resolv.conf") into
 * "$LINX_ROOTFS/usr/bin/bash". Passthrough paths ("/dev/kgsl-3d0", "/proc/...",
 * "/sys/...", "/data/...", relative paths, or paths already inside LINX_ROOTFS)
 * are returned untouched (returns original `path` pointer).
 *
 * When translated, writes into `buf` (of size `buf_size`) and returns `buf`.
 */
const char* linx_translate_path(const char* path, char* buf, size_t buf_size);

/**
 * Inverse translation for getcwd(): converts "$LINX_ROOTFS/home/user" back to
 * "/home/user" (or "$LINX_ROOTFS" -> "/"). Leaves non-rootfs paths untouched.
 */
void linx_untranslate_path(char* path_buf, size_t buf_size);

#ifdef __cplusplus
}
#endif

#endif  // LINX_PATH_H

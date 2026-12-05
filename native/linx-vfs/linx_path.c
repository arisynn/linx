#define _GNU_SOURCE
#include "linx_path.h"

#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int has_prefix_segment(const char* path, const char* prefix) {
    size_t plen = strlen(prefix);
    if (strncmp(path, prefix, plen) != 0) return 0;
    return path[plen] == '\0' || path[plen] == '/';
}

const char* linx_get_rootfs(void) {
    static char cached[PATH_MAX];
    static int initialized = 0;
    if (!initialized) {
        const char* env = getenv("LINX_ROOTFS");
        if (env && env[0] == '/') {
            size_t len = strlen(env);
            while (len > 1 && env[len - 1] == '/') len--;
            if (len < sizeof(cached)) {
                memcpy(cached, env, len);
                cached[len] = '\0';
            }
        } else {
            cached[0] = '\0';
        }
        initialized = 1;
    }
    return cached[0] ? cached : NULL;
}

const char* linx_translate_path(const char* path, char* buf, size_t buf_size) {
    if (!path || path[0] != '/') return path;

    const char* rootfs = linx_get_rootfs();
    if (!rootfs || rootfs[0] == '\0') return path;

    // Never double-translate a path that is already inside LINX_ROOTFS
    if (has_prefix_segment(path, rootfs)) {
        return path;
    }

    // Android has no /dev/shm; map /dev/shm* into $LINX_ROOTFS/tmp* for POSIX shm_open() & Firefox IPC
    if (has_prefix_segment(path, "/dev/shm")) {
        const char* suffix = path + 8;  // "" or "/..."
        int w = snprintf(buf, buf_size, "%s/tmp%s", rootfs, suffix);
        if (w > 0 && (size_t)w < buf_size) {
            return buf;
        }
        return path;
    }

    // Kernel, hardware GPU, Android system, and app-data paths always pass through directly!
    static const char* const PASSTHROUGH[] = {
        "/dev",
        "/proc",
        "/sys",
        "/vendor",
        "/system",
        "/apex",
        "/odm",
        "/product",
        "/data",
        "/storage",
        "/sdcard",
        "/mnt",
        NULL
    };
    for (int i = 0; PASSTHROUGH[i] != NULL; ++i) {
        if (has_prefix_segment(path, PASSTHROUGH[i])) {
            return path;
        }
    }

    // Translate root "/" and standard Linux FHS directories into $LINX_ROOTFS
    static const char* const VIRTUALIZED[] = {
        "/usr",
        "/etc",
        "/lib",
        "/lib64",
        "/bin",
        "/sbin",
        "/var",
        "/tmp",
        "/home",
        "/opt",
        "/run",
        "/root",
        NULL
    };

    int should_translate = (path[1] == '\0');  // exact "/"
    if (!should_translate) {
        for (int i = 0; VIRTUALIZED[i] != NULL; ++i) {
            if (has_prefix_segment(path, VIRTUALIZED[i])) {
                should_translate = 1;
                break;
            }
        }
    }
    if (!should_translate) {
        return path;
    }

    int written;
    if (path[1] == '\0') {
        written = snprintf(buf, buf_size, "%s", rootfs);
    } else {
        written = snprintf(buf, buf_size, "%s%s", rootfs, path);
    }
    if (written < 0 || (size_t)written >= buf_size) {
        return path;
    }
    return buf;
}

void linx_untranslate_path(char* path_buf, size_t buf_size) {
    if (!path_buf || buf_size == 0) return;
    const char* rootfs = linx_get_rootfs();
    if (!rootfs) return;

    size_t rlen = strlen(rootfs);
    if (strncmp(path_buf, rootfs, rlen) != 0) return;

    if (path_buf[rlen] == '\0') {
        if (buf_size >= 2) {
            path_buf[0] = '/';
            path_buf[1] = '\0';
        }
    } else if (path_buf[rlen] == '/') {
        size_t tail_len = strlen(path_buf + rlen);
        memmove(path_buf, path_buf + rlen, tail_len + 1);
    }
}

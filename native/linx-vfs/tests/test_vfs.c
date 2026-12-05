#include "linx_path.h"

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int main(void) {
    setenv("LINX_ROOTFS", "/data/data/dev.linx.app/files/rootfs/", 1);

    // Trailing slash stripped
    assert(strcmp(linx_get_rootfs(), "/data/data/dev.linx.app/files/rootfs") == 0);

    char buf[512];

    // Standard FHS translation
    assert(strcmp(linx_translate_path("/usr/bin/firefox", buf, sizeof(buf)),
                  "/data/data/dev.linx.app/files/rootfs/usr/bin/firefox") == 0);
    assert(strcmp(linx_translate_path("/etc/resolv.conf", buf, sizeof(buf)),
                  "/data/data/dev.linx.app/files/rootfs/etc/resolv.conf") == 0);
    assert(strcmp(linx_translate_path("/lib/ld-linux-aarch64.so.1", buf, sizeof(buf)),
                  "/data/data/dev.linx.app/files/rootfs/lib/ld-linux-aarch64.so.1") == 0);
    assert(strcmp(linx_translate_path("/tmp/.X11-unix/X0", buf, sizeof(buf)),
                  "/data/data/dev.linx.app/files/rootfs/tmp/.X11-unix/X0") == 0);
    assert(strcmp(linx_translate_path("/dev/shm", buf, sizeof(buf)),
                  "/data/data/dev.linx.app/files/rootfs/tmp") == 0);
    assert(strcmp(linx_translate_path("/dev/shm/org.mozilla.ipc.1", buf, sizeof(buf)),
                  "/data/data/dev.linx.app/files/rootfs/tmp/org.mozilla.ipc.1") == 0);
    assert(strcmp(linx_translate_path("/", buf, sizeof(buf)),
                  "/data/data/dev.linx.app/files/rootfs") == 0);

    // Hardware GPU & kernel passthrough MUST NOT be translated
    assert(strcmp(linx_translate_path("/dev/kgsl-3d0", buf, sizeof(buf)), "/dev/kgsl-3d0") == 0);
    assert(strcmp(linx_translate_path("/dev/ashmem", buf, sizeof(buf)), "/dev/ashmem") == 0);
    assert(strcmp(linx_translate_path("/proc/self/maps", buf, sizeof(buf)), "/proc/self/maps") == 0);
    assert(strcmp(linx_translate_path("/vendor/lib64/hw/vulkan.adreno.so", buf, sizeof(buf)),
                  "/vendor/lib64/hw/vulkan.adreno.so") == 0);
    assert(strcmp(linx_translate_path("/sdcard/Download/test.txt", buf, sizeof(buf)),
                  "/sdcard/Download/test.txt") == 0);

    // No double translation
    const char* already = "/data/data/dev.linx.app/files/rootfs/usr/bin/bash";
    assert(strcmp(linx_translate_path(already, buf, sizeof(buf)), already) == 0);

    // Relative paths untouched
    assert(strcmp(linx_translate_path("relative/file.txt", buf, sizeof(buf)), "relative/file.txt") == 0);

    // Untranslate for getcwd
    char cwd1[256] = "/data/data/dev.linx.app/files/rootfs/home/linx";
    linx_untranslate_path(cwd1, sizeof(cwd1));
    assert(strcmp(cwd1, "/home/linx") == 0);

    char cwd2[256] = "/data/data/dev.linx.app/files/rootfs";
    linx_untranslate_path(cwd2, sizeof(cwd2));
    assert(strcmp(cwd2, "/") == 0);

    printf("ALL linx-vfs path tests PASSED!\n");
    return 0;
}

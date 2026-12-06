#ifndef LINX_CURSOR_H
#define LINX_CURSOR_H

#include <stdint.h>

#define LINX_CURSOR_LIMIT 128

/* Shared between linx-wm and the Android frame presenter. Pixels are premultiplied ARGB from XFixes. */
typedef struct {
    uint32_t sequence;
    int32_t x, y;
    uint32_t width, height, xhot, yhot;
    uint32_t argb[LINX_CURSOR_LIMIT * LINX_CURSOR_LIMIT];
} linx_cursor_frame;

#endif

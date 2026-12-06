#define _GNU_SOURCE
#include "linx_cursor_x11.h"
#include "linx_cursor.h"

#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <xcb/xfixes.h>

static xcb_connection_t *connection;
static xcb_window_t root;
static int cursor_event_type = -1;
static linx_cursor_frame *mapped_cursor;
static char cursor_path[PATH_MAX];

static void begin_write(void) {
    __atomic_add_fetch(&mapped_cursor->sequence, 1u, __ATOMIC_ACQ_REL);
}

static void end_write(void) {
    __atomic_add_fetch(&mapped_cursor->sequence, 1u, __ATOMIC_RELEASE);
}

static void read_cursor_image(void) {
    xcb_xfixes_get_cursor_image_cookie_t cookie = xcb_xfixes_get_cursor_image(connection);
    xcb_xfixes_get_cursor_image_reply_t *reply = xcb_xfixes_get_cursor_image_reply(connection, cookie, NULL);
    if (!reply) return;
    uint32_t width = reply->width, height = reply->height;
    if (width > LINX_CURSOR_LIMIT || height > LINX_CURSOR_LIMIT ||
        xcb_xfixes_get_cursor_image_cursor_image_length(reply) < (int)(width * height)) {
        width = height = 0;
    }

    begin_write();
    mapped_cursor->x = reply->x;
    mapped_cursor->y = reply->y;
    mapped_cursor->width = width;
    mapped_cursor->height = height;
    mapped_cursor->xhot = reply->xhot;
    mapped_cursor->yhot = reply->yhot;
    memcpy(mapped_cursor->argb, xcb_xfixes_get_cursor_image_cursor_image(reply),
           (size_t)width * height * sizeof(uint32_t));
    end_write();
    free(reply);
}

void linx_cursor_init(xcb_connection_t *conn, xcb_screen_t *screen, const char *home) {
    const xcb_query_extension_reply_t *extension = xcb_get_extension_data(conn, &xcb_xfixes_id);
    if (!extension || !extension->present) return;
    xcb_xfixes_query_version_reply_t *version = xcb_xfixes_query_version_reply(
        conn, xcb_xfixes_query_version(conn, 4, 0), NULL);
    bool supported = version && version->major_version >= 2;
    free(version);
    if (!supported) return;

    if (snprintf(cursor_path, sizeof(cursor_path), "%s/tmp/linx_cursor.bin", home) >= (int)sizeof(cursor_path))
        return;
    unlink(cursor_path);
    int fd = open(cursor_path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd < 0) return;
    if (ftruncate(fd, sizeof(linx_cursor_frame)) == 0) {
        void *mapping = mmap(NULL, sizeof(linx_cursor_frame), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (mapping != MAP_FAILED) mapped_cursor = mapping;
    }
    close(fd);
    if (!mapped_cursor) { unlink(cursor_path); return; }

    connection = conn;
    root = screen->root;
    cursor_event_type = extension->first_event + XCB_XFIXES_CURSOR_NOTIFY;
    xcb_xfixes_select_cursor_input(conn, root, XCB_XFIXES_CURSOR_NOTIFY_MASK_DISPLAY_CURSOR);

    /* Use the X11 left_ptr glyph with a Linx mint fill and a dark outline. */
    xcb_font_t font = xcb_generate_id(conn);
    xcb_void_cookie_t opened = xcb_open_font_checked(conn, font, 6, "cursor");
    xcb_generic_error_t *error = xcb_request_check(conn, opened);
    if (!error) {
        xcb_cursor_t cursor = xcb_generate_id(conn);
        xcb_create_glyph_cursor(conn, cursor, font, font, 68, 69,
                                0x1010, 0x2424, 0x3434, 0xc6c6, 0xffff, 0xe2e2);
        xcb_change_window_attributes(conn, root, XCB_CW_CURSOR, &cursor);
        xcb_free_cursor(conn, cursor);
        xcb_close_font(conn, font);
    }
    free(error);
    read_cursor_image();
}

void linx_cursor_move(int32_t x, int32_t y) {
    if (!mapped_cursor || (mapped_cursor->x == x && mapped_cursor->y == y)) return;
    begin_write();
    mapped_cursor->x = x;
    mapped_cursor->y = y;
    end_write();
}

bool linx_cursor_event(const xcb_generic_event_t *event) {
    if (!mapped_cursor || (event->response_type & 0x7f) != cursor_event_type) return false;
    read_cursor_image();
    return true;
}

void linx_cursor_sync_position(void) {
    if (!mapped_cursor) return;
    xcb_query_pointer_reply_t *reply = xcb_query_pointer_reply(connection, xcb_query_pointer(connection, root), NULL);
    if (reply) linx_cursor_move(reply->root_x, reply->root_y);
    free(reply);
}

void linx_cursor_close(void) {
    if (!mapped_cursor) return;
    munmap(mapped_cursor, sizeof(*mapped_cursor));
    mapped_cursor = NULL;
    unlink(cursor_path);
}

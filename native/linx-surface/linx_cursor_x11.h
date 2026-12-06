#ifndef LINX_CURSOR_X11_H
#define LINX_CURSOR_X11_H

#include <stdbool.h>
#include <xcb/xcb.h>

void linx_cursor_init(xcb_connection_t *conn, xcb_screen_t *screen, const char *home);
void linx_cursor_move(int32_t x, int32_t y);
bool linx_cursor_event(const xcb_generic_event_t *event);
void linx_cursor_sync_position(void);
void linx_cursor_close(void);

#endif

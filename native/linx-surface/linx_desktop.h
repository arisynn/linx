#ifndef LINX_DESKTOP_H
#define LINX_DESKTOP_H

#include <stdbool.h>
#include <xcb/xcb.h>

#define MAX_WINDOWS 64
#define LINX_PANEL_HEIGHT 62
#define LINX_SPLIT_GAP 12

typedef struct {
    xcb_window_t win;
    char title[160];
    bool fullscreen;
    bool minimized;
} managed_win_t;

typedef enum {
    DESKTOP_NONE, DESKTOP_HOME, DESKTOP_FOCUS, DESKTOP_CLOSE,
    DESKTOP_SPLIT, DESKTOP_SWAP, DESKTOP_RESIZE_SPLIT, DESKTOP_MINIMIZE, DESKTOP_SPLIT_TARGET
} desktop_action_t;

typedef struct {
    desktop_action_t action;
    xcb_window_t window;
    int root_x, root_y;
} desktop_input_t;

void desktop_init(xcb_connection_t *conn, xcb_screen_t *screen, const char *linx_home);
void desktop_update(int width, int height, const managed_win_t *windows, int count,
                    xcb_window_t active, bool home, bool split, bool fullscreen);
void desktop_divider(int x, int y, int width, int height);
void desktop_set_theme(bool light);
void desktop_menu(void);
void desktop_settings(void);
bool desktop_close_menu(void);
bool desktop_owns(xcb_window_t window);
void desktop_dismiss_outside(int x, int y);
xcb_window_t desktop_browser_window(void);
bool desktop_event(xcb_generic_event_t *event, desktop_input_t *input);
void desktop_paint(void);

#endif

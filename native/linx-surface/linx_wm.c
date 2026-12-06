#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <xcb/xcb.h>
#include <xcb/xcb_keysyms.h>
#include <xcb/xproto.h>
#include <xcb/xtest.h>

#include "linx_desktop.h"
#include "linx_cursor_x11.h"

enum {
    LINX_IN_MOVE         = 1,  // a=x, b=y
    LINX_IN_BTN_DOWN     = 2,  // a=button (1=L,2=M,3=R,4=Up,5=Dn,6=Left,7=Right)
    LINX_IN_BTN_UP       = 3,  // a=button
    LINX_IN_CLICK        = 4,  // a=button
    LINX_IN_KEYSYM       = 5,  // a=X11 keysym, b=modifiers (bit0=Shift, bit1=Ctrl, bit2=Alt)
    LINX_IN_FOCUS_WINDOW = 6,  // a=window_id (0 = focus latest active window)
    LINX_IN_CLOSE_WINDOW = 7,  // a=window_id
    LINX_IN_SET_VIEWPORT = 8,  // a=vp_w, b=vp_h (live Portrait <-> Landscape resize!)
    LINX_IN_SET_LAYOUT   = 9,  // a=mode (0=Single, 1=Split, 2=SplitWithWinB), b=swap(1) or winB_id
    LINX_IN_THEME       = 10,
    LINX_IN_DESKTOP     = 11,
    LINX_IN_MENU        = 12,
    LINX_IN_RELEASE     = 13,
    LINX_IN_BROWSER     = 14,
    LINX_IN_DESKTOP_SETTINGS = 15,
    LINX_IN_SYNC_CLIPBOARD   = 16
};

struct linx_input_packet {
    uint32_t type;
    int32_t a;
    int32_t b;
    uint32_t flags;
};

static volatile sig_atomic_t g_running = 1;
static managed_win_t g_windows[MAX_WINDOWS];
static int g_window_count = 0;
static xcb_window_t g_active_win = XCB_NONE;
static xcb_window_t g_wm_check_win = XCB_NONE;

static uint32_t g_vp_w = 1600;
static uint32_t g_vp_h = 720;
static bool g_show_home = true;
static int g_split_percent = 50;
static int g_layout_mode = 0;  // 0 = Single Maximized, 1 = Split Screen (2-pane tiling)
static xcb_window_t g_split_a = XCB_NONE;
static xcb_window_t g_split_b = XCB_NONE;
static int32_t g_last_ptr_x = 0;
static int32_t g_last_ptr_y = 0;
static int g_input_only = 0;

static xcb_connection_t* g_conn = NULL;
static xcb_screen_t* g_screen = NULL;
static xcb_key_symbols_t* g_keysyms = NULL;

static xcb_atom_t g_atom_wm_protocols = XCB_NONE;
static xcb_atom_t g_atom_wm_delete = XCB_NONE;
static xcb_atom_t g_atom_wm_transient = XCB_ATOM_WM_TRANSIENT_FOR;
static xcb_atom_t g_atom_utf8_string = XCB_NONE;
static xcb_atom_t g_atom_clipboard = XCB_NONE;
static xcb_atom_t g_atom_targets = XCB_NONE;
static xcb_atom_t g_atom_text = XCB_NONE;
static char g_clip_file[512];
static char* g_clip_data = NULL;
static size_t g_clip_len = 0;
static xcb_atom_t g_atom_net_wm_name = XCB_NONE;
static xcb_atom_t g_atom_net_supported = XCB_NONE;
static xcb_atom_t g_atom_net_supporting_wm = XCB_NONE;
static xcb_atom_t g_atom_net_active_window = XCB_NONE;
static xcb_atom_t g_atom_net_client_list = XCB_NONE;
static xcb_atom_t g_atom_net_client_list_stacking = XCB_NONE;
static xcb_atom_t g_atom_net_number_of_desktops = XCB_NONE;
static xcb_atom_t g_atom_net_current_desktop = XCB_NONE;
static xcb_atom_t g_atom_net_wm_desktop = XCB_NONE;
static xcb_atom_t g_atom_net_workarea = XCB_NONE;
static xcb_atom_t g_atom_net_showing_desktop = XCB_NONE;
static xcb_atom_t g_atom_net_close_window = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state_max_h = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state_max_v = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state_fullscreen = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state_hidden = XCB_NONE;
static xcb_atom_t g_atom_wm_state = XCB_NONE;
static xcb_atom_t g_atom_wm_change_state = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_normal = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_dialog = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_menu = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_dropdown = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_popup = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_tooltip = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_combo = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_utility = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_splash = XCB_NONE;
static xcb_atom_t g_atom_net_wm_wtype_notif = XCB_NONE;

static char g_windows_file[512];

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static xcb_atom_t intern_atom(const char* name) {
    xcb_intern_atom_cookie_t c = xcb_intern_atom(g_conn, 0, (uint16_t)strlen(name), name);
    xcb_intern_atom_reply_t* r = xcb_intern_atom_reply(g_conn, c, NULL);
    xcb_atom_t atom = r ? r->atom : XCB_NONE;
    free(r);
    return atom;
}

static void sanitize_title(char* out, size_t len) {
    for (size_t i = 0; i < len; ++i) {
        if (out[i] == '\n' || out[i] == '\r' || out[i] == '|') out[i] = ' ';
    }
}

static int read_text_prop(xcb_window_t win, xcb_atom_t prop, xcb_atom_t type, char* out, size_t out_sz) {
    if (prop == XCB_NONE) return 0;
    xcb_get_property_cookie_t c = xcb_get_property(g_conn, 0, win, prop, type, 0, 64);
    xcb_get_property_reply_t* r = xcb_get_property_reply(g_conn, c, NULL);
    int ok = 0;
    if (r) {
        int len = xcb_get_property_value_length(r);
        if (len > 0) {
            const char* val = (const char*)xcb_get_property_value(r);
            size_t copy_len = (size_t)len < (out_sz - 1) ? (size_t)len : (out_sz - 1);
            memcpy(out, val, copy_len);
            out[copy_len] = '\0';
            sanitize_title(out, copy_len);
            ok = 1;
        }
        free(r);
    }
    return ok;
}

static void fetch_window_title(xcb_window_t win, char* out, size_t out_sz) {
    if (read_text_prop(win, g_atom_net_wm_name, g_atom_utf8_string, out, out_sz)) return;
    if (read_text_prop(win, g_atom_net_wm_name, XCB_ATOM_ANY, out, out_sz)) return;
    if (read_text_prop(win, XCB_ATOM_WM_NAME, XCB_ATOM_STRING, out, out_sz)) return;
    if (read_text_prop(win, XCB_ATOM_WM_NAME, XCB_ATOM_ANY, out, out_sz)) return;
    snprintf(out, out_sz, "Window 0x%x", win);
}

static xcb_window_t transient_parent(xcb_window_t win) {
    xcb_get_property_cookie_t cookie = xcb_get_property(
        g_conn, 0, win, g_atom_wm_transient, XCB_ATOM_WINDOW, 0, 1);
    xcb_get_property_reply_t *reply = xcb_get_property_reply(g_conn, cookie, NULL);
    xcb_window_t parent = XCB_NONE;
    if (reply && reply->format == 32 && xcb_get_property_value_length(reply) >= 4)
        parent = *(xcb_window_t *)xcb_get_property_value(reply);
    free(reply);
    return parent;
}

static bool is_floating_or_popup_window(xcb_window_t win) {
    if (transient_parent(win) != XCB_NONE) return true;

    if (g_atom_net_wm_wtype != XCB_NONE) {
        xcb_get_property_cookie_t wc = xcb_get_property(
            g_conn, 0, win, g_atom_net_wm_wtype, XCB_ATOM_ATOM, 0, 8);
        xcb_get_property_reply_t* wr = xcb_get_property_reply(g_conn, wc, NULL);
        if (wr) {
            int count = xcb_get_property_value_length(wr) / (int)sizeof(xcb_atom_t);
            xcb_atom_t* atoms = (xcb_atom_t*)xcb_get_property_value(wr);
            for (int i = 0; i < count; ++i) {
                xcb_atom_t a = atoms[i];
                if (a == g_atom_net_wm_wtype_normal) {
                    free(wr);
                    return 0;
                }
                if (a == g_atom_net_wm_wtype_dialog ||
                    a == g_atom_net_wm_wtype_menu ||
                    a == g_atom_net_wm_wtype_dropdown ||
                    a == g_atom_net_wm_wtype_popup ||
                    a == g_atom_net_wm_wtype_tooltip ||
                    a == g_atom_net_wm_wtype_combo ||
                    a == g_atom_net_wm_wtype_utility ||
                    a == g_atom_net_wm_wtype_splash ||
                    a == g_atom_net_wm_wtype_notif) {
                    free(wr);
                    return 1;
                }
            }
            free(wr);
        }
    }
    return 0;
}

static managed_win_t *find_window(xcb_window_t win) {
    for (int i = 0; i < g_window_count; ++i)
        if (g_windows[i].win == win) return &g_windows[i];
    return NULL;
}

static bool is_registered_window(xcb_window_t win) {
    return find_window(win) != NULL;
}

static bool window_visible(xcb_window_t win) {
    managed_win_t *entry = find_window(win);
    return entry && !entry->minimized;
}

static xcb_window_t latest_window(void) {
    for (int i = g_window_count - 1; i >= 0; --i)
        if (!g_windows[i].minimized) return g_windows[i].win;
    return XCB_NONE;
}

static int visible_windows(void) {
    int count = 0;
    for (int i = 0; i < g_window_count; ++i) if (!g_windows[i].minimized) ++count;
    return count;
}

static bool active_fullscreen(void) {
    managed_win_t *active = find_window(g_active_win);
    return !g_show_home && g_layout_mode == 0 && active && active->fullscreen;
}

static void update_workarea_prop(void) {
    uint32_t panel = active_fullscreen() ? 0 : LINX_PANEL_HEIGHT;
    uint32_t area[4] = {0, 0, g_vp_w, g_vp_h - panel};
    xcb_change_property(g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
                        g_atom_net_workarea, XCB_ATOM_CARDINAL, 32, 4, area);
    uint32_t showing = g_show_home;
    xcb_change_property(g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
                        g_atom_net_showing_desktop, XCB_ATOM_CARDINAL, 32, 1, &showing);
}

static void update_desktop(void) {
    desktop_update(g_vp_w, g_vp_h, g_windows, g_window_count, g_active_win,
                   g_show_home, g_layout_mode == 1, active_fullscreen());
}

static void sync_ewmh_client_list(void) {
    xcb_window_t list[MAX_WINDOWS];
    for (int i = 0; i < g_window_count; ++i) {
        list[i] = g_windows[i].win;
    }
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_client_list, XCB_ATOM_WINDOW, 32,
        (uint32_t)g_window_count, list);
    if (g_atom_net_client_list_stacking != XCB_NONE) {
        xcb_change_property(
            g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
            g_atom_net_client_list_stacking, XCB_ATOM_WINDOW, 32,
            (uint32_t)g_window_count, list);
    }
    uint32_t desk0 = 0;
    for (int i = 0; i < g_window_count; ++i) {
        if (g_atom_net_wm_desktop != XCB_NONE) {
            xcb_change_property(
                g_conn, XCB_PROP_MODE_REPLACE, g_windows[i].win,
                g_atom_net_wm_desktop, XCB_ATOM_CARDINAL, 32, 1, &desk0);
        }
    }
    xcb_window_t focused = g_show_home ? XCB_NONE : g_active_win;
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_active_window, XCB_ATOM_WINDOW, 32, 1, &focused);
}

static void write_windows_manifest(void) {
    sync_ewmh_client_list();
    update_desktop();
    if (!g_windows_file[0]) return;
    char tmp_path[520];
    snprintf(tmp_path, sizeof(tmp_path), "%s.tmp", g_windows_file);
    FILE* f = fopen(tmp_path, "w");
    if (!f) return;
    for (int i = 0; i < g_window_count; ++i) {
        int active = !g_show_home && g_windows[i].win == g_active_win;
        fprintf(f, "%u|%d|%s\n", (unsigned)g_windows[i].win, active, g_windows[i].title);
    }
    fclose(f);
    rename(tmp_path, g_windows_file);
}

static void register_window(xcb_window_t win) {
    uint32_t mask[1] = { XCB_EVENT_MASK_PROPERTY_CHANGE };
    xcb_change_window_attributes(g_conn, win, XCB_CW_EVENT_MASK, mask);

    for (int i = 0; i < g_window_count; ++i) {
        if (g_windows[i].win == win) {
            fetch_window_title(win, g_windows[i].title, sizeof(g_windows[i].title));
            write_windows_manifest();
            return;
        }
    }
    if (g_window_count < MAX_WINDOWS) {
        g_windows[g_window_count] = (managed_win_t){.win = win};
        xcb_grab_button(g_conn, 0, win, XCB_EVENT_MASK_BUTTON_PRESS,
                        XCB_GRAB_MODE_SYNC, XCB_GRAB_MODE_ASYNC,
                        XCB_NONE, XCB_NONE, 1, XCB_MOD_MASK_ANY);
        fetch_window_title(win, g_windows[g_window_count].title, sizeof(g_windows[g_window_count].title));
        g_window_count++;
        write_windows_manifest();
    }
}

static void apply_window_rect(xcb_window_t win, uint32_t x, uint32_t y,
                              uint32_t w, uint32_t h, bool maximized, bool fullscreen) {
    xcb_get_property_cookie_t cookie = xcb_get_property(g_conn, 0, win, g_atom_net_wm_state,
                                                         XCB_ATOM_ATOM, 0, 32);
    xcb_get_property_reply_t *reply = xcb_get_property_reply(g_conn, cookie, NULL);
    xcb_atom_t states[34];
    int count = 0;
    if (reply && reply->format == 32) {
        const xcb_atom_t *previous = xcb_get_property_value(reply);
        int n = xcb_get_property_value_length(reply) / (int)sizeof(*previous);
        for (int i = 0; i < n; ++i) {
            xcb_atom_t a = previous[i];
            if (a != g_atom_net_wm_state_max_h && a != g_atom_net_wm_state_max_v &&
                a != g_atom_net_wm_state_fullscreen && a != g_atom_net_wm_state_hidden) states[count++] = a;
        }
    }
    free(reply);
    if (maximized) {
        states[count++] = g_atom_net_wm_state_max_h;
        states[count++] = g_atom_net_wm_state_max_v;
    }
    if (fullscreen) states[count++] = g_atom_net_wm_state_fullscreen;
    xcb_change_property(g_conn, XCB_PROP_MODE_REPLACE, win, g_atom_net_wm_state,
                        XCB_ATOM_ATOM, 32, count, states);

    uint32_t vals[] = {x, y, w, h, 0};
    xcb_configure_window(g_conn, win, XCB_CONFIG_WINDOW_X | XCB_CONFIG_WINDOW_Y |
                         XCB_CONFIG_WINDOW_WIDTH | XCB_CONFIG_WINDOW_HEIGHT |
                         XCB_CONFIG_WINDOW_BORDER_WIDTH, vals);
}

static void raise_window(xcb_window_t win, bool focus) {
    uint32_t stack = XCB_STACK_MODE_ABOVE;
    xcb_configure_window(g_conn, win, XCB_CONFIG_WINDOW_STACK_MODE, &stack);
    if (focus) xcb_set_input_focus(g_conn, XCB_INPUT_FOCUS_POINTER_ROOT, win, XCB_CURRENT_TIME);
}

static void ensure_split_pair(void) {
    if (g_split_a != XCB_NONE && !window_visible(g_split_a)) g_split_a = XCB_NONE;
    if (g_split_b != XCB_NONE && !window_visible(g_split_b)) g_split_b = XCB_NONE;
    if (g_split_a == g_split_b) g_split_b = XCB_NONE;

    if (g_split_a == XCB_NONE) g_split_a = window_visible(g_active_win) ? g_active_win : latest_window();
    if (g_split_b == XCB_NONE && g_window_count > 1) {
        for (int i = g_window_count - 1; i >= 0; --i) {
            if (!g_windows[i].minimized && g_windows[i].win != g_split_a) {
                g_split_b = g_windows[i].win;
                break;
            }
        }
    }
}

static int split_position(void) {
    int length = g_vp_h > g_vp_w ? g_vp_h - LINX_PANEL_HEIGHT : g_vp_w;
    return (length - LINX_SPLIT_GAP) * g_split_percent / 100;
}

static void apply_layout(void) {
    if (!window_visible(g_active_win)) g_active_win = latest_window();
    if (g_active_win == XCB_NONE) g_show_home = true;
    update_workarea_prop();
    if (g_show_home) {
        xcb_set_input_focus(g_conn, XCB_INPUT_FOCUS_POINTER_ROOT, g_screen->root, XCB_CURRENT_TIME);
        write_windows_manifest();
        return;
    }

    if (g_layout_mode == 1 && visible_windows() >= 2) {
        ensure_split_pair();
        const int half = split_position(), after = half + LINX_SPLIT_GAP;
        int divider_x, divider_y, divider_w, divider_h;
        if (g_vp_h > g_vp_w) {
            apply_window_rect(g_split_a, 0, 0, g_vp_w, half, false, false);
            apply_window_rect(g_split_b, 0, after,
                              g_vp_w, g_vp_h - LINX_PANEL_HEIGHT - after, false, false);
            divider_x = 0; divider_y = half;
            divider_w = g_vp_w; divider_h = LINX_SPLIT_GAP;
        } else {
            apply_window_rect(g_split_a, 0, 0, half,
                              g_vp_h - LINX_PANEL_HEIGHT, false, false);
            apply_window_rect(g_split_b, after, 0, g_vp_w - after,
                              g_vp_h - LINX_PANEL_HEIGHT, false, false);
            divider_x = half; divider_y = 0;
            divider_w = LINX_SPLIT_GAP; divider_h = g_vp_h - LINX_PANEL_HEIGHT;
        }
        if (g_active_win != g_split_b) g_active_win = g_split_a;
        raise_window(g_active_win == g_split_a ? g_split_b : g_split_a, false);
        raise_window(g_active_win, true);
        write_windows_manifest();
        desktop_divider(divider_x, divider_y, divider_w, divider_h);
        return;
    }

    if (g_active_win != XCB_NONE && is_registered_window(g_active_win)) {
        bool full = active_fullscreen();
        int taskbar = full ? 0 : LINX_PANEL_HEIGHT;
        apply_window_rect(g_active_win, 0, 0, g_vp_w, g_vp_h - taskbar, !full, full);
        raise_window(g_active_win, true);
    }
    write_windows_manifest();
}

static void set_icccm_state(xcb_window_t win, uint32_t state) {
    uint32_t values[] = {state, XCB_NONE};
    xcb_change_property(g_conn, XCB_PROP_MODE_REPLACE, win, g_atom_wm_state,
                        g_atom_wm_state, 32, 2, values);
}

static void restore_window(managed_win_t *entry) {
    if (!entry->minimized) return;
    entry->minimized = false;
    set_icccm_state(entry->win, 1);
    xcb_map_window(g_conn, entry->win);
}

static void minimize_window(xcb_window_t win) {
    managed_win_t *entry = find_window(win);
    if (!entry || entry->minimized) return;
    entry->minimized = true;
    set_icccm_state(win, 3);
    xcb_change_property(g_conn, XCB_PROP_MODE_APPEND, win, g_atom_net_wm_state,
                        XCB_ATOM_ATOM, 32, 1, &g_atom_net_wm_state_hidden);
    xcb_unmap_window(g_conn, win);
    apply_layout();
}

static void focus_and_maximize(xcb_window_t win, int maximize) {
    managed_win_t *entry = find_window(win);
    if (!maximize || !entry) {
        raise_window(win, true);
        return;
    }
    restore_window(entry);
    if (g_layout_mode == 1 && visible_windows() >= 2) {
        ensure_split_pair();
        if (win != g_split_a && win != g_split_b) {
            if (g_active_win == g_split_a) g_split_a = win;
            else g_split_b = win;
        }
    }
    g_show_home = false;
    g_active_win = win;
    apply_layout();
}

static void show_desktop(bool show) {
    g_show_home = show || latest_window() == XCB_NONE;
    if (!window_visible(g_active_win)) g_active_win = latest_window();
    apply_layout();
}

static void set_layout(int mode, int param) {
    if (mode < 0 || mode > 2) return;
    g_layout_mode = mode == 0 ? 0 : 1;
    if (mode == 1 && param == 1) {
        ensure_split_pair();
        xcb_window_t previous_a = g_split_a;
        g_split_a = g_split_b;
        g_split_b = previous_a;
    }
    if (mode == 2) {
        managed_win_t *entry = find_window((xcb_window_t)param);
        if (entry) {
            restore_window(entry);
            ensure_split_pair();
            if (g_split_a != entry->win) g_split_b = entry->win;
            g_active_win = entry->win;
        }
    }
    if (g_layout_mode) show_desktop(false);
    else apply_layout();
}

static void release_all_mouse_buttons(void) {
    for (uint8_t btn = 1; btn <= 3; ++btn) {
        xcb_test_fake_input(g_conn, XCB_BUTTON_RELEASE, btn, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
    }
}

static void set_live_viewport(int32_t req_w, int32_t req_h) {
    if (req_w < 320 || req_h < 320) return;
    uint32_t nw = (uint32_t)req_w;
    uint32_t nh = (uint32_t)req_h;
    if (nw > g_screen->width_in_pixels) nw = g_screen->width_in_pixels;
    if (nh > g_screen->height_in_pixels) nh = g_screen->height_in_pixels;

    if (nw == g_vp_w && nh == g_vp_h) return;
    release_all_mouse_buttons();
    g_vp_w = nw;
    g_vp_h = nh;
    apply_layout();
}

static void unregister_window(xcb_window_t win) {
    for (int i = 0; i < g_window_count; ++i) {
        if (g_windows[i].win == win) {
            for (int j = i; j < g_window_count - 1; ++j) {
                g_windows[j] = g_windows[j + 1];
            }
            g_window_count--;
            if (g_split_a == win) g_split_a = XCB_NONE;
            if (g_split_b == win) g_split_b = XCB_NONE;
            if (g_active_win == win) {
                g_active_win = latest_window();
            }
            if (!g_window_count) g_show_home = true;
            apply_layout();
            return;
        }
    }
}

static void send_close_window(xcb_window_t win) {
    if (!is_registered_window(win)) return;
    xcb_get_property_cookie_t cookie = xcb_get_property(g_conn, 0, win, g_atom_wm_protocols,
                                                         XCB_ATOM_ATOM, 0, 64);
    xcb_get_property_reply_t *reply = xcb_get_property_reply(g_conn, cookie, NULL);
    bool supported = false;
    if (reply && reply->format == 32) {
        int count = xcb_get_property_value_length(reply) / (int)sizeof(xcb_atom_t);
        const xcb_atom_t *atoms = xcb_get_property_value(reply);
        for (int i = 0; i < count; ++i) if (atoms[i] == g_atom_wm_delete) supported = true;
    }
    free(reply);
    if (supported) {
        xcb_client_message_event_t ev;
        memset(&ev, 0, sizeof(ev));
        ev.response_type = XCB_CLIENT_MESSAGE;
        ev.format = 32;
        ev.window = win;
        ev.type = g_atom_wm_protocols;
        ev.data.data32[0] = g_atom_wm_delete;
        ev.data.data32[1] = XCB_CURRENT_TIME;
        xcb_send_event(g_conn, 0, win, XCB_EVENT_MASK_NO_EVENT, (const char*)&ev);
    } else {
        xcb_destroy_window(g_conn, win);
    }
    xcb_flush(g_conn);
}

static void inject_keysym(uint32_t keysym, uint32_t mods) {
    if (!g_keysyms || keysym == 0) return;

    int need_shift = (mods & 1u) != 0;
    int need_ctrl  = (mods & 2u) != 0;
    int need_alt   = (mods & 4u) != 0;

    if (need_ctrl && !need_shift && keysym >= 'A' && keysym <= 'Z') {
        keysym = keysym - 'A' + 'a';
    } else {
        if (keysym >= 'A' && keysym <= 'Z') need_shift = 1;
        if (keysym < 0x80 && strchr("!@#$%^&*()_+{}|:\"<>?~", (int)keysym) != NULL) need_shift = 1;
    }

    xcb_keycode_t* codes = xcb_key_symbols_get_keycode(g_keysyms, (xcb_keysym_t)keysym);
    if (!codes || codes[0] == XCB_NO_SYMBOL) {
        free(codes);
        return;
    }
    xcb_keycode_t kc = codes[0];
    free(codes);

    xcb_keycode_t shift_kc = 50;
    xcb_keycode_t ctrl_kc  = 37;
    xcb_keycode_t alt_kc   = 64;

    xcb_keycode_t* tmp;
    if ((tmp = xcb_key_symbols_get_keycode(g_keysyms, 0xffe1)) != NULL) { if (tmp[0]) shift_kc = tmp[0]; free(tmp); }
    if ((tmp = xcb_key_symbols_get_keycode(g_keysyms, 0xffe3)) != NULL) { if (tmp[0]) ctrl_kc = tmp[0]; free(tmp); }
    if ((tmp = xcb_key_symbols_get_keycode(g_keysyms, 0xffe9)) != NULL) { if (tmp[0]) alt_kc = tmp[0]; free(tmp); }

    if (need_ctrl)  xcb_test_fake_input(g_conn, XCB_KEY_PRESS, ctrl_kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
    if (need_alt)   xcb_test_fake_input(g_conn, XCB_KEY_PRESS, alt_kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
    if (need_shift) xcb_test_fake_input(g_conn, XCB_KEY_PRESS, shift_kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);

    xcb_test_fake_input(g_conn, XCB_KEY_PRESS, kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
    xcb_test_fake_input(g_conn, XCB_KEY_RELEASE, kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);

    if (need_shift) xcb_test_fake_input(g_conn, XCB_KEY_RELEASE, shift_kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
    if (need_alt)   xcb_test_fake_input(g_conn, XCB_KEY_RELEASE, alt_kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
    if (need_ctrl)  xcb_test_fake_input(g_conn, XCB_KEY_RELEASE, ctrl_kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);

    xcb_flush(g_conn);
}

static void handle_input_packet(const struct linx_input_packet* pkt) {
    switch (pkt->type) {
        case LINX_IN_MOVE: {
            int32_t x = pkt->a;
            int32_t y = pkt->b;
            if (x < 0) x = 0;
            if (y < 0) y = 0;
            if ((uint32_t)x >= g_vp_w) x = (int32_t)(g_vp_w - 1);
            if ((uint32_t)y >= g_vp_h) y = (int32_t)(g_vp_h - 1);
            g_last_ptr_x = x;
            g_last_ptr_y = y;
            linx_cursor_move(x, y);
            xcb_test_fake_input(
                g_conn, XCB_MOTION_NOTIFY, 0, XCB_CURRENT_TIME,
                g_screen->root, (int16_t)x, (int16_t)y, 0);
            xcb_flush(g_conn);
            break;
        }
        case LINX_IN_BTN_DOWN:
            if (!g_input_only) desktop_dismiss_outside(g_last_ptr_x, g_last_ptr_y);
            xcb_test_fake_input(g_conn, XCB_BUTTON_PRESS, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_BTN_UP:
            xcb_test_fake_input(g_conn, XCB_BUTTON_RELEASE, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_CLICK: {
            if (!g_input_only) desktop_dismiss_outside(g_last_ptr_x, g_last_ptr_y);
            // Inside Linx Terminal (xterm), wrap Right-Click (Btn3) with Shift so xterm ALWAYS pastes
            // from X11 CLIPBOARD even when TUI apps like agy/vim enable X11 mouse reporting!
            int term_rclick = 0;
            if (!g_input_only && pkt->a == 3 && !g_show_home && g_active_win != XCB_NONE &&
                (uint32_t)g_last_ptr_y + LINX_PANEL_HEIGHT < g_vp_h) {
                managed_win_t* aw = find_window(g_active_win);
                if (aw && (strstr(aw->title, "Linx Terminal") != NULL || strstr(aw->title, "xterm") != NULL)) {
                    term_rclick = 1;
                }
            }
            xcb_keycode_t shift_kc = 50;
            if (term_rclick && g_keysyms) {
                xcb_keycode_t* tmp = xcb_key_symbols_get_keycode(g_keysyms, 0xffe1);
                if (tmp) { if (tmp[0]) shift_kc = tmp[0]; free(tmp); }
                xcb_test_fake_input(g_conn, XCB_KEY_PRESS, shift_kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            }
            xcb_test_fake_input(g_conn, XCB_BUTTON_PRESS, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_test_fake_input(g_conn, XCB_BUTTON_RELEASE, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            if (term_rclick) {
                xcb_test_fake_input(g_conn, XCB_KEY_RELEASE, shift_kc, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            }
            xcb_flush(g_conn);
            break;
        }
        case LINX_IN_KEYSYM:
            if (!g_input_only && (uint32_t)pkt->a == 0xff1bu && desktop_close_menu()) break;
            inject_keysym((uint32_t)pkt->a, (uint32_t)pkt->b);
            break;
        case LINX_IN_FOCUS_WINDOW:
            if (g_input_only) break;
            release_all_mouse_buttons();
            if (pkt->a > 0 && is_registered_window((xcb_window_t)pkt->a))
                focus_and_maximize((xcb_window_t)pkt->a, 1);
            break;
        case LINX_IN_CLOSE_WINDOW:
            if (g_input_only) break;
            if (pkt->a > 0) {
                send_close_window((xcb_window_t)pkt->a);
            }
            break;
        case LINX_IN_SET_VIEWPORT:
            if (g_input_only) {
                if (pkt->a >= 320 && pkt->b >= 320) {
                    g_vp_w = (uint32_t)pkt->a;
                    g_vp_h = (uint32_t)pkt->b;
                }
            } else {
                set_live_viewport(pkt->a, pkt->b);
            }
            break;
        case LINX_IN_SET_LAYOUT:
            if (g_input_only) break;
            release_all_mouse_buttons();
            set_layout(pkt->a, pkt->b);
            break;
        case LINX_IN_THEME:
            if (!g_input_only) desktop_set_theme(pkt->a != 0);
            break;
        case LINX_IN_DESKTOP:
            if (!g_input_only) show_desktop(!g_show_home);
            break;
        case LINX_IN_MENU:
            if (!g_input_only) desktop_menu();
            break;
        case LINX_IN_RELEASE:
            release_all_mouse_buttons();
            break;
        case LINX_IN_DESKTOP_SETTINGS:
            if (!g_input_only) desktop_settings();
            break;
        case LINX_IN_BROWSER: {
            if (g_input_only) break;
            xcb_window_t browser = desktop_browser_window();
            if (browser != XCB_NONE) focus_and_maximize(browser, 1);
            break;
        }
        case LINX_IN_SYNC_CLIPBOARD: {
            FILE* fp = fopen(g_clip_file, "rb");
            if (!fp) break;
            if (fseek(fp, 0, SEEK_END) == 0) {
                long sz = ftell(fp);
                if (sz > 0 && sz <= 65536 && fseek(fp, 0, SEEK_SET) == 0) {
                    char* buf = (char*)malloc((size_t)sz + 1);
                    if (buf) {
                        size_t rd = fread(buf, 1, (size_t)sz, fp);
                        buf[rd] = '\0';
                        free(g_clip_data);
                        g_clip_data = buf;
                        g_clip_len = rd;
                        if (g_wm_check_win != XCB_NONE) {
                            if (g_atom_clipboard != XCB_NONE) {
                                xcb_set_selection_owner(g_conn, g_wm_check_win, g_atom_clipboard, XCB_CURRENT_TIME);
                            }
                            xcb_set_selection_owner(g_conn, g_wm_check_win, XCB_ATOM_PRIMARY, XCB_CURRENT_TIME);
                            xcb_flush(g_conn);
                        }
                    }
                }
            }
            fclose(fp);
            break;
        }
    }
}

static void handle_desktop_input(desktop_input_t input) {
    switch (input.action) {
        case DESKTOP_HOME: show_desktop(!g_show_home); break;
        case DESKTOP_FOCUS: focus_and_maximize(input.window, 1); break;
        case DESKTOP_CLOSE: send_close_window(input.window); break;
        case DESKTOP_MINIMIZE: minimize_window(input.window); break;
        case DESKTOP_SPLIT_TARGET:
            set_layout(2, (int)input.window);
            if (visible_windows() < 2) desktop_menu();
            break;
        case DESKTOP_SWAP: set_layout(1, 1); break;
        case DESKTOP_SPLIT:
            set_layout(g_layout_mode == 0 ? 1 : 0, 0);
            if (g_layout_mode == 1 && visible_windows() < 2) desktop_menu();
            break;
        case DESKTOP_RESIZE_SPLIT: {
            if (g_layout_mode != 1 || visible_windows() < 2) break;
            bool vertical = g_vp_h > g_vp_w;
            int size = (vertical ? g_vp_h - LINX_PANEL_HEIGHT : g_vp_w) - LINX_SPLIT_GAP;
            int position = vertical ? input.root_y : input.root_x;
            int percent = (position - LINX_SPLIT_GAP / 2) * 100 / size;
            percent = percent < 25 ? 25 : percent > 75 ? 75 : percent;
            if (percent != g_split_percent) {
                g_split_percent = percent;
                apply_layout();
            }
            break;
        }
        case DESKTOP_NONE: break;
    }
}

static void grab_shortcuts(void) {
    if (!g_keysyms) return;
    xcb_ungrab_key(g_conn, XCB_GRAB_ANY, g_screen->root, XCB_MOD_MASK_ANY);
    const xcb_keysym_t keys[] = {0xff09, 0xffc1, 'd', 0xffc9};  // Tab, F4, D, F12
    const uint16_t locks[] = {0, XCB_MOD_MASK_LOCK, XCB_MOD_MASK_2, XCB_MOD_MASK_LOCK | XCB_MOD_MASK_2};
    for (size_t i = 0; i < sizeof(keys)/sizeof(keys[0]); ++i) {
        xcb_keycode_t *codes = xcb_key_symbols_get_keycode(g_keysyms, keys[i]);
        if (!codes) continue;
        for (size_t j = 0; j < sizeof(locks)/sizeof(locks[0]); ++j)
            if (codes[0]) xcb_grab_key(g_conn, 0, g_screen->root, XCB_MOD_MASK_1 | locks[j],
                                     codes[0], XCB_GRAB_MODE_ASYNC, XCB_GRAB_MODE_ASYNC);
        free(codes);
    }
}

static void shortcut(xcb_key_press_event_t *event) {
    if (!g_keysyms || !(event->state & XCB_MOD_MASK_1)) return;
    xcb_keysym_t key = xcb_key_symbols_get_keysym(g_keysyms, event->detail, 0);
    if (key == 0xff09 && g_window_count) {
        int current = -1;
        for (int i = 0; i < g_window_count; ++i)
            if (g_windows[i].win == g_active_win && !g_show_home) current = i;
        focus_and_maximize(g_windows[(current + 1) % g_window_count].win, 1);
    } else if (key == 0xffc1 && !g_show_home) {
        send_close_window(g_active_win);
    } else if (key == 'd') {
        show_desktop(!g_show_home);
    } else if (key == 0xffc9) {
        desktop_menu();
    }
}

static uint16_t constrain_transient(xcb_window_t window, uint32_t values[4], uint16_t requested) {
    xcb_get_geometry_cookie_t cookie = xcb_get_geometry(g_conn, window);
    xcb_get_geometry_reply_t *geometry = xcb_get_geometry_reply(g_conn, cookie, NULL);
    if (!geometry) return 0;
    // Some toolkits center dialogs against the whole Xvfb screen, which can extend beyond the Android viewport.
    int work_h = active_fullscreen() ? g_vp_h : g_vp_h - LINX_PANEL_HEIGHT;
    int x = requested & XCB_CONFIG_WINDOW_X ? (int32_t)values[0] : geometry->x;
    int y = requested & XCB_CONFIG_WINDOW_Y ? (int32_t)values[1] : geometry->y;
    int w = requested & XCB_CONFIG_WINDOW_WIDTH ? (int)values[2] : geometry->width;
    int h = requested & XCB_CONFIG_WINDOW_HEIGHT ? (int)values[3] : geometry->height;
    int available_w = g_vp_w;
    int available_h = work_h;
    w = w > available_w ? available_w : w;
    h = h > available_h ? available_h : h;
    if (x < 0 || x + w > available_w) x = (available_w - w) / 2;
    if (y < 0 || y + h > available_h) y = (available_h - h) / 2;
    values[0] = x; values[1] = y; values[2] = w; values[3] = h;
    free(geometry);
    return XCB_CONFIG_WINDOW_X | XCB_CONFIG_WINDOW_Y | XCB_CONFIG_WINDOW_WIDTH | XCB_CONFIG_WINDOW_HEIGHT;
}

static void handle_xcb_event(xcb_generic_event_t* ev) {
    if (linx_cursor_event(ev)) return;
    if (!g_input_only) {
        desktop_input_t input = {0};
        if (desktop_event(ev, &input)) {
            handle_desktop_input(input);
            return;
        }
    }
    uint8_t type = ev->response_type & ~0x80;
    if (g_input_only && type != XCB_SELECTION_REQUEST && type != XCB_MAPPING_NOTIFY) return;
    switch (type) {
        case XCB_KEY_PRESS:
            shortcut((xcb_key_press_event_t *)ev);
            break;
        case XCB_BUTTON_PRESS: {
            xcb_button_press_event_t *e = (xcb_button_press_event_t *)ev;
            if (is_registered_window(e->event)) {
                desktop_close_menu();
                if (!g_show_home && e->event != g_active_win) focus_and_maximize(e->event, 1);
                xcb_allow_events(g_conn, XCB_ALLOW_REPLAY_POINTER, e->time);
            }
            break;
        }
        case XCB_MAP_REQUEST: {
            xcb_map_request_event_t* e = (xcb_map_request_event_t*)ev;
            int floating = is_floating_or_popup_window(e->window);
            if (!floating) {
                register_window(e->window);
                set_icccm_state(e->window, 1);
                xcb_map_window(g_conn, e->window);
                focus_and_maximize(e->window, 1);
            } else {
                xcb_window_t parent = transient_parent(e->window);
                if (g_show_home && is_registered_window(parent)) focus_and_maximize(parent, 1);
                uint32_t values[4];
                uint16_t mask = constrain_transient(e->window, values, 0);
                if (mask) xcb_configure_window(g_conn, e->window, mask, values);
                xcb_map_window(g_conn, e->window);
                focus_and_maximize(e->window, 0);
            }
            break;
        }
        case XCB_CONFIGURE_REQUEST: {
            xcb_configure_request_event_t* e = (xcb_configure_request_event_t*)ev;
            if (is_registered_window(e->window)) {
                xcb_get_geometry_cookie_t cookie = xcb_get_geometry(g_conn, e->window);
                xcb_get_geometry_reply_t *geometry = xcb_get_geometry_reply(g_conn, cookie, NULL);
                if (geometry) {
                    xcb_configure_notify_event_t result = {
                        .response_type = XCB_CONFIGURE_NOTIFY, .event = e->window, .window = e->window,
                        .x = geometry->x, .y = geometry->y, .width = geometry->width, .height = geometry->height
                    };
                    xcb_send_event(g_conn, 0, e->window, XCB_EVENT_MASK_STRUCTURE_NOTIFY, (char *)&result);
                    free(geometry);
                }
            } else {
                uint32_t vals[7] = {(uint32_t)e->x, (uint32_t)e->y, e->width, e->height};
                uint16_t mask = constrain_transient(e->window, vals, e->value_mask);
                int i = mask ? 4 : 0;
                if (e->value_mask & XCB_CONFIG_WINDOW_BORDER_WIDTH) { mask |= XCB_CONFIG_WINDOW_BORDER_WIDTH; vals[i++] = e->border_width; }
                if (e->value_mask & XCB_CONFIG_WINDOW_SIBLING) { mask |= XCB_CONFIG_WINDOW_SIBLING; vals[i++] = e->sibling; }
                if (e->value_mask & XCB_CONFIG_WINDOW_STACK_MODE) { mask |= XCB_CONFIG_WINDOW_STACK_MODE; vals[i++] = e->stack_mode; }
                if (mask) xcb_configure_window(g_conn, e->window, mask, vals);
                xcb_flush(g_conn);
            }
            break;
        }
        case XCB_CLIENT_MESSAGE: {
            xcb_client_message_event_t* e = (xcb_client_message_event_t*)ev;
            if (e->type == g_atom_net_active_window && is_registered_window(e->window)) {
                focus_and_maximize(e->window, 1);
            } else if (e->type == g_atom_net_showing_desktop) {
                show_desktop(e->data.data32[0] != 0);
            } else if (e->type == g_atom_wm_change_state && e->data.data32[0] == 3) {
                minimize_window(e->window);
            } else if (e->type == g_atom_net_close_window) {
                send_close_window(e->window);
            } else if (e->type == g_atom_net_wm_state &&
                       (e->data.data32[1] == g_atom_net_wm_state_fullscreen ||
                        e->data.data32[2] == g_atom_net_wm_state_fullscreen)) {
                managed_win_t *window = find_window(e->window);
                if (window) {
                    uint32_t action = e->data.data32[0];
                    if (action == 2) window->fullscreen = !window->fullscreen;
                    else if (action < 2) window->fullscreen = action == 1;
                    apply_layout();
                }
            }
            break;
        }
        case XCB_PROPERTY_NOTIFY: {
            xcb_property_notify_event_t* e = (xcb_property_notify_event_t*)ev;
            managed_win_t *window = find_window(e->window);
            if (window && (e->atom == XCB_ATOM_WM_NAME || e->atom == g_atom_net_wm_name)) {
                fetch_window_title(window->win, window->title, sizeof(window->title));
                write_windows_manifest();
            }
            break;
        }
        case XCB_MAPPING_NOTIFY: {
            if (g_keysyms) xcb_key_symbols_free(g_keysyms);
            g_keysyms = xcb_key_symbols_alloc(g_conn);
            grab_shortcuts();
            break;
        }
        case XCB_SELECTION_REQUEST: {
            xcb_selection_request_event_t* req = (xcb_selection_request_event_t*)ev;
            xcb_selection_notify_event_t notify;
            memset(&notify, 0, sizeof(notify));
            notify.response_type = XCB_SELECTION_NOTIFY;
            notify.time = req->time;
            notify.requestor = req->requestor;
            notify.selection = req->selection;
            notify.target = req->target;
            notify.property = XCB_NONE;

            xcb_atom_t prop = (req->property != XCB_NONE) ? req->property : req->target;
            if (g_clip_data && g_clip_len > 0 &&
                (req->selection == g_atom_clipboard || req->selection == XCB_ATOM_PRIMARY)) {
                if (req->target == g_atom_targets) {
                    xcb_atom_t supported[4] = {
                        g_atom_targets, g_atom_utf8_string, XCB_ATOM_STRING, g_atom_text
                    };
                    xcb_change_property(
                        g_conn, XCB_PROP_MODE_REPLACE, req->requestor, prop,
                        XCB_ATOM_ATOM, 32, 4, supported);
                    notify.property = prop;
                } else if (req->target == g_atom_utf8_string ||
                           req->target == XCB_ATOM_STRING ||
                           req->target == g_atom_text) {
                    xcb_atom_t out_type = (req->target == XCB_ATOM_STRING)
                                              ? XCB_ATOM_STRING
                                              : g_atom_utf8_string;
                    xcb_change_property(
                        g_conn, XCB_PROP_MODE_REPLACE, req->requestor, prop,
                        out_type, 8, (uint32_t)g_clip_len, g_clip_data);
                    notify.property = prop;
                }
            }
            xcb_send_event(g_conn, 0, req->requestor, XCB_EVENT_MASK_NO_EVENT, (const char*)&notify);
            xcb_flush(g_conn);
            break;
        }
        case XCB_DESTROY_NOTIFY: {
            xcb_destroy_notify_event_t* e = (xcb_destroy_notify_event_t*)ev;
            unregister_window(e->window);
            break;
        }
        case XCB_UNMAP_NOTIFY: {
            xcb_unmap_notify_event_t* e = (xcb_unmap_notify_event_t*)ev;
            managed_win_t *entry = find_window(e->window);
            if (!entry || !entry->minimized || (ev->response_type & 0x80)) unregister_window(e->window);
            break;
        }
        default:
            break;
    }
}

static void init_ewmh(void) {
    g_atom_wm_protocols            = intern_atom("WM_PROTOCOLS");
    g_atom_wm_state                 = intern_atom("WM_STATE");
    g_atom_wm_change_state          = intern_atom("WM_CHANGE_STATE");
    g_atom_net_wm_state_hidden      = intern_atom("_NET_WM_STATE_HIDDEN");
    g_atom_wm_delete               = intern_atom("WM_DELETE_WINDOW");
    g_atom_utf8_string             = intern_atom("UTF8_STRING");
    g_atom_clipboard               = intern_atom("CLIPBOARD");
    g_atom_targets                 = intern_atom("TARGETS");
    g_atom_text                    = intern_atom("TEXT");
    g_atom_net_wm_name             = intern_atom("_NET_WM_NAME");
    g_atom_net_supported           = intern_atom("_NET_SUPPORTED");
    g_atom_net_supporting_wm       = intern_atom("_NET_SUPPORTING_WM_CHECK");
    g_atom_net_active_window       = intern_atom("_NET_ACTIVE_WINDOW");
    g_atom_net_client_list         = intern_atom("_NET_CLIENT_LIST");
    g_atom_net_client_list_stacking = intern_atom("_NET_CLIENT_LIST_STACKING");
    g_atom_net_number_of_desktops  = intern_atom("_NET_NUMBER_OF_DESKTOPS");
    g_atom_net_current_desktop     = intern_atom("_NET_CURRENT_DESKTOP");
    g_atom_net_wm_desktop          = intern_atom("_NET_WM_DESKTOP");
    g_atom_net_workarea            = intern_atom("_NET_WORKAREA");
    g_atom_net_showing_desktop     = intern_atom("_NET_SHOWING_DESKTOP");
    g_atom_net_close_window        = intern_atom("_NET_CLOSE_WINDOW");
    g_atom_net_wm_state            = intern_atom("_NET_WM_STATE");
    g_atom_net_wm_state_max_h      = intern_atom("_NET_WM_STATE_MAXIMIZED_HORZ");
    g_atom_net_wm_state_max_v      = intern_atom("_NET_WM_STATE_MAXIMIZED_VERT");
    g_atom_net_wm_state_fullscreen = intern_atom("_NET_WM_STATE_FULLSCREEN");
    g_atom_net_wm_wtype            = intern_atom("_NET_WM_WINDOW_TYPE");
    g_atom_net_wm_wtype_normal     = intern_atom("_NET_WM_WINDOW_TYPE_NORMAL");
    g_atom_net_wm_wtype_dialog     = intern_atom("_NET_WM_WINDOW_TYPE_DIALOG");
    g_atom_net_wm_wtype_menu       = intern_atom("_NET_WM_WINDOW_TYPE_MENU");
    g_atom_net_wm_wtype_dropdown   = intern_atom("_NET_WM_WINDOW_TYPE_DROPDOWN_MENU");
    g_atom_net_wm_wtype_popup      = intern_atom("_NET_WM_WINDOW_TYPE_POPUP_MENU");
    g_atom_net_wm_wtype_tooltip    = intern_atom("_NET_WM_WINDOW_TYPE_TOOLTIP");
    g_atom_net_wm_wtype_combo      = intern_atom("_NET_WM_WINDOW_TYPE_COMBO");
    g_atom_net_wm_wtype_utility    = intern_atom("_NET_WM_WINDOW_TYPE_UTILITY");
    g_atom_net_wm_wtype_splash     = intern_atom("_NET_WM_WINDOW_TYPE_SPLASH");
    g_atom_net_wm_wtype_notif      = intern_atom("_NET_WM_WINDOW_TYPE_NOTIFICATION");

    g_wm_check_win = xcb_generate_id(g_conn);
    xcb_create_window(
        g_conn, XCB_COPY_FROM_PARENT, g_wm_check_win, g_screen->root,
        -100, -100, 1, 1, 0, XCB_WINDOW_CLASS_INPUT_ONLY,
        XCB_COPY_FROM_PARENT, 0, NULL);

    const char* wm_name = "linx-wm";
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_wm_check_win,
        g_atom_net_wm_name, g_atom_utf8_string, 8, (uint32_t)strlen(wm_name), wm_name);
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_wm_check_win,
        g_atom_net_supporting_wm, XCB_ATOM_WINDOW, 32, 1, &g_wm_check_win);
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_supporting_wm, XCB_ATOM_WINDOW, 32, 1, &g_wm_check_win);

    xcb_atom_t supported[] = {
        g_atom_net_supported,
        g_atom_net_supporting_wm,
        g_atom_net_active_window,
        g_atom_net_client_list,
        g_atom_net_client_list_stacking,
        g_atom_net_number_of_desktops,
        g_atom_net_current_desktop,
        g_atom_net_wm_desktop,
        g_atom_net_workarea,
        g_atom_net_showing_desktop,
        g_atom_net_close_window,
        g_atom_net_wm_name,
        g_atom_net_wm_state,
        g_atom_net_wm_state_max_h,
        g_atom_net_wm_state_max_v,
        g_atom_net_wm_state_fullscreen,
        g_atom_net_wm_state_hidden,
        g_atom_net_wm_wtype,
        g_atom_net_wm_wtype_normal,
        g_atom_net_wm_wtype_dialog
    };
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_supported, XCB_ATOM_ATOM, 32,
        (uint32_t)(sizeof(supported) / sizeof(supported[0])), supported);
    uint32_t num_desks = 1;
    uint32_t cur_desk = 0;
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_number_of_desktops, XCB_ATOM_CARDINAL, 32, 1, &num_desks);
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_current_desktop, XCB_ATOM_CARDINAL, 32, 1, &cur_desk);
    update_workarea_prop();
}

static void adopt_existing_windows(void) {
    xcb_query_tree_cookie_t tc = xcb_query_tree(g_conn, g_screen->root);
    xcb_query_tree_reply_t* tr = xcb_query_tree_reply(g_conn, tc, NULL);
    if (!tr) return;

    int len = xcb_query_tree_children_length(tr);
    xcb_window_t* children = xcb_query_tree_children(tr);
    for (int i = 0; i < len; ++i) {
        xcb_window_t w = children[i];
        if (w == g_wm_check_win || desktop_owns(w)) continue;
        xcb_get_window_attributes_cookie_t ac = xcb_get_window_attributes(g_conn, w);
        xcb_get_window_attributes_reply_t* ar = xcb_get_window_attributes_reply(g_conn, ac, NULL);
        if (ar) {
            if (!ar->override_redirect && ar->map_state == XCB_MAP_STATE_VIEWABLE) {
                if (!is_floating_or_popup_window(w)) {
                    register_window(w);
                    focus_and_maximize(w, 1);
                }
            }
            free(ar);
        }
    }
    free(tr);
}

int main(int argc, char** argv) {
    // linx-x11-start holds this inherited file description across startup.
    if (argc == 3 && strcmp(argv[1], "--lock-fd") == 0) {
        char *end;
        long fd = strtol(argv[2], &end, 10);
        if (end == argv[2] || *end || fd < 0 || fd > INT32_MAX) return 2;
        int rc;
        do { rc = flock((int)fd, LOCK_EX); } while (rc < 0 && errno == EINTR);
        if (rc < 0) perror("linx-wm --lock-fd");
        return rc == 0 ? 0 : 1;
    }
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);
    signal(SIGCHLD, SIG_IGN);

    const char* linx_home = getenv("LINX_HOME");
    if (!linx_home || !linx_home[0]) linx_home = "/tmp";

    char sock_path[512];
    if (snprintf(sock_path, sizeof(sock_path), "%s/tmp/linx_input.sock", linx_home) >=
        (int)sizeof(((struct sockaddr_un *)0)->sun_path)) {
        fprintf(stderr, "[linx-wm] Input socket path too long\n");
        return 1;
    }
    snprintf(g_windows_file, sizeof(g_windows_file), "%s/tmp/linx_windows.txt", linx_home);
    snprintf(g_clip_file, sizeof(g_clip_file), "%s/tmp/linx_clipboard.txt", linx_home);

    g_conn = xcb_connect(NULL, NULL);
    if (xcb_connection_has_error(g_conn)) {
        fprintf(stderr, "[linx-wm] Failed to connect to X11 DISPLAY\n");
        return 1;
    }

    int arg_off = 1;
    if (argc >= 2 && strcmp(argv[1], "--input-only") == 0) {
        g_input_only = 1;
        arg_off = 2;
    }
    g_screen = xcb_setup_roots_iterator(xcb_get_setup(g_conn)).data;
    g_vp_w = g_screen->width_in_pixels;
    g_vp_h = g_screen->height_in_pixels;
    if (argc >= arg_off + 2) {
        int aw = atoi(argv[arg_off]);
        int ah = atoi(argv[arg_off + 1]);
        if (aw >= 320 && (uint32_t)aw <= g_screen->width_in_pixels) g_vp_w = (uint32_t)aw;
        if (ah >= 320 && (uint32_t)ah <= g_screen->height_in_pixels) g_vp_h = (uint32_t)ah;
    }

    g_keysyms = xcb_key_symbols_alloc(g_conn);

    if (g_input_only) {
        g_atom_utf8_string = intern_atom("UTF8_STRING");
        g_atom_clipboard   = intern_atom("CLIPBOARD");
        g_atom_targets     = intern_atom("TARGETS");
        g_atom_text        = intern_atom("TEXT");
        g_wm_check_win     = xcb_generate_id(g_conn);
        xcb_create_window(
            g_conn, XCB_COPY_FROM_PARENT, g_wm_check_win, g_screen->root,
            -100, -100, 1, 1, 0, XCB_WINDOW_CLASS_INPUT_ONLY,
            XCB_COPY_FROM_PARENT, 0, NULL);
        linx_cursor_init(g_conn, g_screen, linx_home);
        xcb_flush(g_conn);
    } else {
        uint32_t root_vals[2] = {
            0x0D131Fu,
            XCB_EVENT_MASK_SUBSTRUCTURE_REDIRECT | XCB_EVENT_MASK_SUBSTRUCTURE_NOTIFY
        };
        xcb_void_cookie_t root_cookie = xcb_change_window_attributes_checked(
            g_conn, g_screen->root, XCB_CW_BACK_PIXEL | XCB_CW_EVENT_MASK, root_vals);
        xcb_generic_error_t *error = xcb_request_check(g_conn, root_cookie);
        if (error) {
            fprintf(stderr, "[linx-wm] Cannot manage X11 root (X error %u)\n", error->error_code);
            free(error);
            xcb_disconnect(g_conn);
            return 1;
        }
        desktop_init(g_conn, g_screen, linx_home);
        linx_cursor_init(g_conn, g_screen, linx_home);
        grab_shortcuts();
        init_ewmh();
        xcb_clear_area(g_conn, 0, g_screen->root, 0, 0, g_screen->width_in_pixels, g_screen->height_in_pixels);
        adopt_existing_windows();
        xcb_flush(g_conn);
    }

    unlink(sock_path);
    int in_fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (in_fd >= 0) {
        struct sockaddr_un addr;
        memset(&addr, 0, sizeof(addr));
        addr.sun_family = AF_UNIX;
        memcpy(addr.sun_path, sock_path, strlen(sock_path) + 1);
        if (bind(in_fd, (struct sockaddr*)&addr, sizeof(addr)) != 0) {
            fprintf(stderr, "[linx-wm] bind(%s) failed: %s\n", sock_path, strerror(errno));
            close(in_fd);
            in_fd = -1;
        }
    }

    if (!g_input_only) {
        write_windows_manifest();
        desktop_paint();
    }
    fprintf(stderr, "[linx-wm] Ready mode=%s canvas=%ux%u vp=%ux%u | windows=%d | sock=%s\n",
            g_input_only ? "input-only" : "wm",
            g_screen->width_in_pixels, g_screen->height_in_pixels, g_vp_w, g_vp_h, g_window_count, sock_path);

    int xcb_fd = xcb_get_file_descriptor(g_conn);
    while (g_running && !xcb_connection_has_error(g_conn)) {
        struct pollfd fds[2];
        fds[0].fd = xcb_fd;
        fds[0].events = POLLIN;
        fds[1].fd = in_fd;
        fds[1].events = in_fd >= 0 ? POLLIN : 0;

        int ret = poll(fds, in_fd >= 0 ? 2 : 1, 250);
        if (ret < 0) {
            if (errno == EINTR) continue;
            break;
        }

        xcb_generic_event_t* ev;
        while ((ev = xcb_poll_for_event(g_conn)) != NULL) {
            handle_xcb_event(ev);
            free(ev);
        }

        if (in_fd >= 0 && (fds[1].revents & POLLIN)) {
            struct linx_input_packet pkt;
            while (recv(in_fd, &pkt, sizeof(pkt), 0) == (ssize_t)sizeof(pkt)) {
                handle_input_packet(&pkt);
            }
        }
        if (ret == 0) linx_cursor_sync_position();
        if (!g_input_only) desktop_paint();
    }

    linx_cursor_close();
    free(g_clip_data);
    g_clip_data = NULL;
    if (in_fd >= 0) close(in_fd);
    unlink(sock_path);
    if (g_wm_check_win != XCB_NONE) xcb_destroy_window(g_conn, g_wm_check_win);
    if (g_keysyms) xcb_key_symbols_free(g_keysyms);
    xcb_disconnect(g_conn);
    return 0;
}

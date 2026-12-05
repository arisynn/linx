#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <xcb/xcb.h>
#include <xcb/xcb_keysyms.h>
#include <xcb/xproto.h>
#include <xcb/xtest.h>

/**
 * linx-wm — EWMH-aware Dynamic-Viewport X11 Window Manager & real-time XTest Input Daemon.
 *
 * Dynamic Auto-Display Architecture (Portrait <-> Landscape in < 1ms, zero app restarts!):
 * - Xvfb runs on a square virtual backing canvas (e.g. 1600x1600).
 * - LinxSurfaceActivity sends LINX_IN_SET_VIEWPORT(w, h) whenever the phone rotates
 *   (Landscape 1600x720 <-> Portrait 720x1600) or resizes.
 * - linx-wm immediately resizes all normal top-level windows to (0, 0, g_vp_w, g_vp_h),
 *   updates _NET_WORKAREA so GTK3 popups/menus stay inside the viewport, and clamps pointer
 *   coordinates to the active viewport.
 */

#define MAX_WINDOWS 64

enum {
    LINX_IN_MOVE         = 1,  // a=x, b=y
    LINX_IN_BTN_DOWN     = 2,  // a=button (1=L,2=M,3=R,4=Up,5=Dn,6=Left,7=Right)
    LINX_IN_BTN_UP       = 3,  // a=button
    LINX_IN_CLICK        = 4,  // a=button
    LINX_IN_KEYSYM       = 5,  // a=X11 keysym, b=modifiers (bit0=Shift, bit1=Ctrl, bit2=Alt)
    LINX_IN_FOCUS_WINDOW = 6,  // a=window_id (0 = focus latest active window)
    LINX_IN_CLOSE_WINDOW = 7,  // a=window_id
    LINX_IN_SET_VIEWPORT = 8,  // a=vp_w, b=vp_h (live Portrait <-> Landscape resize!)
    LINX_IN_SET_LAYOUT   = 9   // a=mode (0=Single, 1=Split, 2=SplitWithWinB), b=swap(1) or winB_id
};

struct linx_input_packet {
    uint32_t type;
    int32_t a;
    int32_t b;
    uint32_t flags;
};

typedef struct {
    xcb_window_t win;
    char title[160];
} managed_win_t;

static volatile sig_atomic_t g_running = 1;
static managed_win_t g_windows[MAX_WINDOWS];
static int g_window_count = 0;
static xcb_window_t g_active_win = XCB_NONE;
static xcb_window_t g_wm_check_win = XCB_NONE;

static uint32_t g_vp_w = 1600;
static uint32_t g_vp_h = 720;
static int g_layout_mode = 0;  // 0 = Single Maximized, 1 = Split Screen (2-pane tiling)
static xcb_window_t g_split_a = XCB_NONE;
static xcb_window_t g_split_b = XCB_NONE;
static int32_t g_last_ptr_x = 0;
static int32_t g_last_ptr_y = 0;

static xcb_connection_t* g_conn = NULL;
static xcb_screen_t* g_screen = NULL;
static xcb_key_symbols_t* g_keysyms = NULL;

static xcb_atom_t g_atom_wm_protocols = XCB_NONE;
static xcb_atom_t g_atom_wm_delete = XCB_NONE;
static xcb_atom_t g_atom_wm_transient = XCB_ATOM_WM_TRANSIENT_FOR;
static xcb_atom_t g_atom_utf8_string = XCB_NONE;
static xcb_atom_t g_atom_net_wm_name = XCB_NONE;
static xcb_atom_t g_atom_net_supported = XCB_NONE;
static xcb_atom_t g_atom_net_supporting_wm = XCB_NONE;
static xcb_atom_t g_atom_net_active_window = XCB_NONE;
static xcb_atom_t g_atom_net_client_list = XCB_NONE;
static xcb_atom_t g_atom_net_workarea = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state_max_h = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state_max_v = XCB_NONE;
static xcb_atom_t g_atom_net_wm_state_fullscreen = XCB_NONE;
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

static int is_floating_or_popup_window(xcb_window_t win) {
    xcb_get_property_cookie_t tc = xcb_get_property(
        g_conn, 0, win, g_atom_wm_transient, XCB_ATOM_WINDOW, 0, 1);
    xcb_get_property_reply_t* tr = xcb_get_property_reply(g_conn, tc, NULL);
    if (tr) {
        if (xcb_get_property_value_length(tr) >= 4) {
            xcb_window_t parent = *(xcb_window_t*)xcb_get_property_value(tr);
            if (parent != XCB_NONE) {
                free(tr);
                return 1;
            }
        }
        free(tr);
    }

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

static int is_registered_window(xcb_window_t win) {
    for (int i = 0; i < g_window_count; ++i) {
        if (g_windows[i].win == win) return 1;
    }
    return 0;
}

static void update_workarea_prop(void) {
    if (g_atom_net_workarea == XCB_NONE) return;
    uint32_t area[4] = { 0, 0, g_vp_w, g_vp_h };
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_workarea, XCB_ATOM_CARDINAL, 32, 4, area);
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
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_active_window, XCB_ATOM_WINDOW, 32,
        1, &g_active_win);
}

static void write_windows_manifest(void) {
    sync_ewmh_client_list();
    if (!g_windows_file[0]) return;
    char tmp_path[520];
    snprintf(tmp_path, sizeof(tmp_path), "%s.tmp", g_windows_file);
    FILE* f = fopen(tmp_path, "w");
    if (!f) return;
    for (int i = 0; i < g_window_count; ++i) {
        int active = (g_windows[i].win == g_active_win) ? 1 : 0;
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
        g_windows[g_window_count].win = win;
        fetch_window_title(win, g_windows[g_window_count].title, sizeof(g_windows[g_window_count].title));
        g_window_count++;
        write_windows_manifest();
    }
}

static void apply_window_rect(xcb_window_t win, uint32_t x, uint32_t y, uint32_t w, uint32_t h, int maximized) {
    if (maximized) {
        xcb_atom_t states[2] = { g_atom_net_wm_state_max_h, g_atom_net_wm_state_max_v };
        xcb_change_property(
            g_conn, XCB_PROP_MODE_REPLACE, win,
            g_atom_net_wm_state, XCB_ATOM_ATOM, 32, 2, states);
    } else {
        xcb_delete_property(g_conn, win, g_atom_net_wm_state);
    }

    uint32_t vals[5] = { x, y, w, h, 0 };
    xcb_configure_window(
        g_conn, win,
        XCB_CONFIG_WINDOW_X | XCB_CONFIG_WINDOW_Y |
        XCB_CONFIG_WINDOW_WIDTH | XCB_CONFIG_WINDOW_HEIGHT |
        XCB_CONFIG_WINDOW_BORDER_WIDTH,
        vals);
}

static void apply_window_viewport(xcb_window_t win) {
    apply_window_rect(win, 0, 0, g_vp_w, g_vp_h, 1);
}

static void ensure_split_pair(void) {
    if (g_split_a != XCB_NONE && !is_registered_window(g_split_a)) g_split_a = XCB_NONE;
    if (g_split_b != XCB_NONE && !is_registered_window(g_split_b)) g_split_b = XCB_NONE;
    if (g_split_a == g_split_b) g_split_b = XCB_NONE;

    if (g_split_a == XCB_NONE && g_window_count > 0) {
        g_split_a = (g_active_win != XCB_NONE && is_registered_window(g_active_win))
                        ? g_active_win
                        : g_windows[g_window_count - 1].win;
    }
    if (g_split_b == XCB_NONE && g_window_count > 1) {
        for (int i = g_window_count - 1; i >= 0; --i) {
            if (g_windows[i].win != g_split_a) {
                g_split_b = g_windows[i].win;
                break;
            }
        }
    }
}

static void apply_layout(void) {
    if (g_layout_mode == 1 && g_window_count >= 2) {
        ensure_split_pair();
        if (g_split_a != XCB_NONE && g_split_b != XCB_NONE) {
            const uint32_t gap = 4;
            if (g_vp_h > g_vp_w) {
                // Portrait: Top / Bottom 50-50 split
                uint32_t half_h = (g_vp_h > gap + 160) ? ((g_vp_h - gap) / 2) : (g_vp_h / 2);
                uint32_t bot_y = half_h + gap;
                uint32_t bot_h = (g_vp_h > bot_y) ? (g_vp_h - bot_y) : half_h;
                apply_window_rect(g_split_a, 0, 0, g_vp_w, half_h, 0);
                apply_window_rect(g_split_b, 0, bot_y, g_vp_w, bot_h, 0);
            } else {
                // Landscape: Left / Right 50-50 split
                uint32_t half_w = (g_vp_w > gap + 160) ? ((g_vp_w - gap) / 2) : (g_vp_w / 2);
                uint32_t right_x = half_w + gap;
                uint32_t right_w = (g_vp_w > right_x) ? (g_vp_w - right_x) : half_w;
                apply_window_rect(g_split_a, 0, 0, half_w, g_vp_h, 0);
                apply_window_rect(g_split_b, right_x, 0, right_w, g_vp_h, 0);
            }
            uint32_t stack[1] = { XCB_STACK_MODE_ABOVE };
            xcb_configure_window(g_conn, g_split_b, XCB_CONFIG_WINDOW_STACK_MODE, stack);
            xcb_configure_window(g_conn, g_split_a, XCB_CONFIG_WINDOW_STACK_MODE, stack);
            if (g_active_win == g_split_b) {
                xcb_configure_window(g_conn, g_split_b, XCB_CONFIG_WINDOW_STACK_MODE, stack);
                xcb_set_input_focus(g_conn, XCB_INPUT_FOCUS_POINTER_ROOT, g_split_b, XCB_CURRENT_TIME);
            } else {
                g_active_win = g_split_a;
                xcb_set_input_focus(g_conn, XCB_INPUT_FOCUS_POINTER_ROOT, g_split_a, XCB_CURRENT_TIME);
            }
            write_windows_manifest();
            xcb_flush(g_conn);
            return;
        }
    }

    // Single maximized mode (or < 2 windows open)
    for (int i = 0; i < g_window_count; ++i) {
        apply_window_viewport(g_windows[i].win);
    }
    if (g_active_win != XCB_NONE && is_registered_window(g_active_win)) {
        uint32_t stack[1] = { XCB_STACK_MODE_ABOVE };
        xcb_configure_window(g_conn, g_active_win, XCB_CONFIG_WINDOW_STACK_MODE, stack);
        xcb_set_input_focus(g_conn, XCB_INPUT_FOCUS_POINTER_ROOT, g_active_win, XCB_CURRENT_TIME);
    }
    write_windows_manifest();
    xcb_flush(g_conn);
}

static void focus_split_pane_at_pointer(void) {
    if (g_layout_mode != 1 || g_window_count < 2) return;
    ensure_split_pair();
    if (g_split_a == XCB_NONE || g_split_b == XCB_NONE) return;
    xcb_window_t target = (g_vp_h > g_vp_w)
                              ? ((uint32_t)g_last_ptr_y < g_vp_h / 2 ? g_split_a : g_split_b)
                              : ((uint32_t)g_last_ptr_x < g_vp_w / 2 ? g_split_a : g_split_b);
    if (target != XCB_NONE && target != g_active_win) {
        g_active_win = target;
        xcb_set_input_focus(g_conn, XCB_INPUT_FOCUS_POINTER_ROOT, target, XCB_CURRENT_TIME);
        write_windows_manifest();
        xcb_flush(g_conn);
    }
}

static void focus_and_maximize(xcb_window_t win, int maximize) {
    if (g_layout_mode == 1 && g_window_count >= 2 && maximize && is_registered_window(win)) {
        ensure_split_pair();
        if (win != g_split_a && win != g_split_b) {
            g_split_b = win;
        }
        g_active_win = win;
        apply_layout();
        return;
    }
    if (maximize) {
        apply_window_viewport(win);
    }
    uint32_t stack[1] = { XCB_STACK_MODE_ABOVE };
    xcb_configure_window(g_conn, win, XCB_CONFIG_WINDOW_STACK_MODE, stack);
    xcb_set_input_focus(g_conn, XCB_INPUT_FOCUS_POINTER_ROOT, win, XCB_CURRENT_TIME);
    if (maximize || is_registered_window(win)) {
        g_active_win = win;
        write_windows_manifest();
    }
    xcb_flush(g_conn);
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

    release_all_mouse_buttons();
    g_vp_w = nw;
    g_vp_h = nh;
    update_workarea_prop();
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
                g_active_win = g_window_count > 0 ? g_windows[g_window_count - 1].win : XCB_NONE;
            }
            apply_layout();
            return;
        }
    }
}

static void send_close_window(xcb_window_t win) {
    if (g_atom_wm_protocols != XCB_NONE && g_atom_wm_delete != XCB_NONE) {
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
            xcb_test_fake_input(
                g_conn, XCB_MOTION_NOTIFY, 0, XCB_CURRENT_TIME,
                g_screen->root, (int16_t)x, (int16_t)y, 0);
            xcb_flush(g_conn);
            break;
        }
        case LINX_IN_BTN_DOWN:
            focus_split_pane_at_pointer();
            xcb_test_fake_input(g_conn, XCB_BUTTON_PRESS, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_BTN_UP:
            xcb_test_fake_input(g_conn, XCB_BUTTON_RELEASE, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_CLICK:
            focus_split_pane_at_pointer();
            xcb_test_fake_input(g_conn, XCB_BUTTON_PRESS, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_test_fake_input(g_conn, XCB_BUTTON_RELEASE, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_KEYSYM:
            inject_keysym((uint32_t)pkt->a, (uint32_t)pkt->b);
            break;
        case LINX_IN_FOCUS_WINDOW:
            release_all_mouse_buttons();
            if (pkt->a > 0) {
                focus_and_maximize((xcb_window_t)pkt->a, 1);
            } else if (g_active_win != XCB_NONE) {
                focus_and_maximize(g_active_win, 1);
            } else {
                xcb_flush(g_conn);
            }
            break;
        case LINX_IN_CLOSE_WINDOW:
            if (pkt->a > 0) {
                send_close_window((xcb_window_t)pkt->a);
            }
            break;
        case LINX_IN_SET_VIEWPORT:
            set_live_viewport(pkt->a, pkt->b);
            break;
        case LINX_IN_SET_LAYOUT:
            release_all_mouse_buttons();
            if (pkt->a == 0) {
                g_layout_mode = 0;
            } else if (pkt->a == 1) {
                g_layout_mode = 1;
                ensure_split_pair();
                if (pkt->b == 1 && g_split_a != XCB_NONE && g_split_b != XCB_NONE) {
                    xcb_window_t t = g_split_a;
                    g_split_a = g_split_b;
                    g_split_b = t;
                }
            } else if (pkt->a == 2 && pkt->b > 0) {
                g_layout_mode = 1;
                ensure_split_pair();
                g_split_b = (xcb_window_t)pkt->b;
                g_active_win = g_split_b;
            }
            apply_layout();
            break;
    }
}

static void handle_xcb_event(xcb_generic_event_t* ev) {
    uint8_t type = ev->response_type & ~0x80;
    switch (type) {
        case XCB_MAP_REQUEST: {
            xcb_map_request_event_t* e = (xcb_map_request_event_t*)ev;
            int floating = is_floating_or_popup_window(e->window);
            if (!floating) {
                register_window(e->window);
                xcb_map_window(g_conn, e->window);
                focus_and_maximize(e->window, 1);
            } else {
                xcb_map_window(g_conn, e->window);
                focus_and_maximize(e->window, 0);
            }
            break;
        }
        case XCB_CONFIGURE_REQUEST: {
            xcb_configure_request_event_t* e = (xcb_configure_request_event_t*)ev;
            if (is_registered_window(e->window) && !is_floating_or_popup_window(e->window)) {
                apply_layout();
            } else {
                uint32_t vals[7];
                uint16_t mask = 0;
                int i = 0;
                if (e->value_mask & XCB_CONFIG_WINDOW_X) { mask |= XCB_CONFIG_WINDOW_X; vals[i++] = (uint32_t)e->x; }
                if (e->value_mask & XCB_CONFIG_WINDOW_Y) { mask |= XCB_CONFIG_WINDOW_Y; vals[i++] = (uint32_t)e->y; }
                if (e->value_mask & XCB_CONFIG_WINDOW_WIDTH) { mask |= XCB_CONFIG_WINDOW_WIDTH; vals[i++] = e->width; }
                if (e->value_mask & XCB_CONFIG_WINDOW_HEIGHT) { mask |= XCB_CONFIG_WINDOW_HEIGHT; vals[i++] = e->height; }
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
            }
            break;
        }
        case XCB_PROPERTY_NOTIFY: {
            xcb_property_notify_event_t* e = (xcb_property_notify_event_t*)ev;
            if ((e->atom == XCB_ATOM_WM_NAME || e->atom == g_atom_net_wm_name) && is_registered_window(e->window)) {
                register_window(e->window);
            }
            break;
        }
        case XCB_MAPPING_NOTIFY: {
            if (g_keysyms) xcb_key_symbols_free(g_keysyms);
            g_keysyms = xcb_key_symbols_alloc(g_conn);
            break;
        }
        case XCB_DESTROY_NOTIFY: {
            xcb_destroy_notify_event_t* e = (xcb_destroy_notify_event_t*)ev;
            unregister_window(e->window);
            break;
        }
        case XCB_UNMAP_NOTIFY: {
            xcb_unmap_notify_event_t* e = (xcb_unmap_notify_event_t*)ev;
            unregister_window(e->window);
            break;
        }
        default:
            break;
    }
}

static void init_ewmh(void) {
    g_atom_wm_protocols            = intern_atom("WM_PROTOCOLS");
    g_atom_wm_delete               = intern_atom("WM_DELETE_WINDOW");
    g_atom_utf8_string             = intern_atom("UTF8_STRING");
    g_atom_net_wm_name             = intern_atom("_NET_WM_NAME");
    g_atom_net_supported           = intern_atom("_NET_SUPPORTED");
    g_atom_net_supporting_wm       = intern_atom("_NET_SUPPORTING_WM_CHECK");
    g_atom_net_active_window       = intern_atom("_NET_ACTIVE_WINDOW");
    g_atom_net_client_list         = intern_atom("_NET_CLIENT_LIST");
    g_atom_net_workarea            = intern_atom("_NET_WORKAREA");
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
        g_atom_net_workarea,
        g_atom_net_wm_name,
        g_atom_net_wm_state,
        g_atom_net_wm_state_max_h,
        g_atom_net_wm_state_max_v,
        g_atom_net_wm_state_fullscreen,
        g_atom_net_wm_wtype,
        g_atom_net_wm_wtype_normal,
        g_atom_net_wm_wtype_dialog
    };
    xcb_change_property(
        g_conn, XCB_PROP_MODE_REPLACE, g_screen->root,
        g_atom_net_supported, XCB_ATOM_ATOM, 32,
        (uint32_t)(sizeof(supported) / sizeof(supported[0])), supported);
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
        if (w == g_wm_check_win) continue;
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
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    const char* linx_home = getenv("LINX_HOME");
    if (!linx_home || !linx_home[0]) linx_home = "/tmp";

    char sock_path[512];
    snprintf(sock_path, sizeof(sock_path), "%s/tmp/linx_input.sock", linx_home);
    snprintf(g_windows_file, sizeof(g_windows_file), "%s/tmp/linx_windows.txt", linx_home);

    g_conn = xcb_connect(NULL, NULL);
    if (xcb_connection_has_error(g_conn)) {
        fprintf(stderr, "[linx-wm] Failed to connect to X11 DISPLAY\n");
        return 1;
    }

    g_screen = xcb_setup_roots_iterator(xcb_get_setup(g_conn)).data;
    g_vp_w = g_screen->width_in_pixels;
    g_vp_h = g_screen->height_in_pixels;
    if (argc >= 3) {
        int aw = atoi(argv[1]);
        int ah = atoi(argv[2]);
        if (aw >= 320 && (uint32_t)aw <= g_screen->width_in_pixels) g_vp_w = (uint32_t)aw;
        if (ah >= 320 && (uint32_t)ah <= g_screen->height_in_pixels) g_vp_h = (uint32_t)ah;
    }

    g_keysyms = xcb_key_symbols_alloc(g_conn);
    init_ewmh();

    uint32_t root_vals[2] = {
        0x0D131Fu,
        XCB_EVENT_MASK_SUBSTRUCTURE_REDIRECT | XCB_EVENT_MASK_SUBSTRUCTURE_NOTIFY
    };
    xcb_change_window_attributes(
        g_conn, g_screen->root,
        XCB_CW_BACK_PIXEL | XCB_CW_EVENT_MASK,
        root_vals);
    xcb_clear_area(g_conn, 0, g_screen->root, 0, 0, g_screen->width_in_pixels, g_screen->height_in_pixels);
    adopt_existing_windows();
    xcb_flush(g_conn);

    unlink(sock_path);
    int in_fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK, 0);
    if (in_fd >= 0) {
        struct sockaddr_un addr;
        memset(&addr, 0, sizeof(addr));
        addr.sun_family = AF_UNIX;
        strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);
        if (bind(in_fd, (struct sockaddr*)&addr, sizeof(addr)) != 0) {
            fprintf(stderr, "[linx-wm] bind(%s) failed: %s\n", sock_path, strerror(errno));
            close(in_fd);
            in_fd = -1;
        }
    }

    write_windows_manifest();
    fprintf(stderr, "[linx-wm] Ready canvas=%ux%u vp=%ux%u | windows=%d | sock=%s\n",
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
    }

    if (in_fd >= 0) close(in_fd);
    unlink(sock_path);
    if (g_wm_check_win != XCB_NONE) xcb_destroy_window(g_conn, g_wm_check_win);
    if (g_keysyms) xcb_key_symbols_free(g_keysyms);
    xcb_disconnect(g_conn);
    return 0;
}

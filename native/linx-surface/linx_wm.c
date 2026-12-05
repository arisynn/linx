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
 * linx-wm — Minimal zero-chrome single-application X11 Window Manager &
 * real-time XTest Input Daemon for Linx (Parallel-Space experience).
 *
 * - Auto-maximizes top-level app windows fullscreen (zero desktop/taskbar).
 * - Keeps dialogs/popups/menus floating cleanly.
 * - Tracks open windows & writes $LINX_HOME/tmp/linx_windows.txt for APK Switcher.
 * - Receives 16-byte binary input datagrams on $LINX_HOME/tmp/linx_input.sock
 *   from LinxTrackpadController & Android IME (< 0.1 ms latency).
 */

#define MAX_WINDOWS 64

enum {
    LINX_IN_MOVE         = 1,  // a=x, b=y
    LINX_IN_BTN_DOWN     = 2,  // a=button (1=L,2=M,3=R,4=Up,5=Dn,6=Left,7=Right)
    LINX_IN_BTN_UP       = 3,  // a=button
    LINX_IN_CLICK        = 4,  // a=button
    LINX_IN_KEYSYM       = 5,  // a=X11 keysym, b=modifiers (bit0=Shift, bit1=Ctrl, bit2=Alt)
    LINX_IN_FOCUS_WINDOW = 6,  // a=window_id
    LINX_IN_CLOSE_WINDOW = 7   // a=window_id
};

struct linx_input_packet {
    uint32_t type;
    int32_t a;
    int32_t b;
    uint32_t flags;
};

typedef struct {
    xcb_window_t win;
    char title[128];
} managed_win_t;

static volatile sig_atomic_t g_running = 1;
static managed_win_t g_windows[MAX_WINDOWS];
static int g_window_count = 0;
static xcb_window_t g_active_win = XCB_NONE;

static xcb_connection_t* g_conn = NULL;
static xcb_screen_t* g_screen = NULL;
static xcb_key_symbols_t* g_keysyms = NULL;
static xcb_atom_t g_atom_wm_protocols = XCB_NONE;
static xcb_atom_t g_atom_wm_delete = XCB_NONE;
static xcb_atom_t g_atom_wm_transient = XCB_ATOM_WM_TRANSIENT_FOR;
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

static void fetch_window_title(xcb_window_t win, char* out, size_t out_sz) {
    snprintf(out, out_sz, "Linux App (0x%x)", win);
    xcb_get_property_cookie_t c = xcb_get_property(
        g_conn, 0, win, XCB_ATOM_WM_NAME, XCB_ATOM_STRING, 0, 32);
    xcb_get_property_reply_t* r = xcb_get_property_reply(g_conn, c, NULL);
    if (r) {
        int len = xcb_get_property_value_length(r);
        if (len > 0) {
            const char* val = (const char*)xcb_get_property_value(r);
            size_t copy_len = (size_t)len < (out_sz - 1) ? (size_t)len : (out_sz - 1);
            memcpy(out, val, copy_len);
            out[copy_len] = '\0';
            for (size_t i = 0; i < copy_len; ++i) {
                if (out[i] == '\n' || out[i] == '\r' || out[i] == '|') out[i] = ' ';
            }
        }
        free(r);
    }
}

static int is_transient_dialog(xcb_window_t win) {
    xcb_get_property_cookie_t c = xcb_get_property(
        g_conn, 0, win, g_atom_wm_transient, XCB_ATOM_WINDOW, 0, 1);
    xcb_get_property_reply_t* r = xcb_get_property_reply(g_conn, c, NULL);
    int is_dialog = 0;
    if (r) {
        if (xcb_get_property_value_length(r) >= 4) {
            xcb_window_t parent = *(xcb_window_t*)xcb_get_property_value(r);
            if (parent != XCB_NONE) is_dialog = 1;
        }
        free(r);
    }
    return is_dialog;
}

static void write_windows_manifest(void) {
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

static void unregister_window(xcb_window_t win) {
    for (int i = 0; i < g_window_count; ++i) {
        if (g_windows[i].win == win) {
            for (int j = i; j < g_window_count - 1; ++j) {
                g_windows[j] = g_windows[j + 1];
            }
            g_window_count--;
            if (g_active_win == win) {
                g_active_win = g_window_count > 0 ? g_windows[g_window_count - 1].win : XCB_NONE;
            }
            write_windows_manifest();
            return;
        }
    }
}

static void focus_and_maximize(xcb_window_t win, int maximize) {
    if (maximize) {
        uint32_t vals[5] = {
            0, 0,
            g_screen->width_in_pixels,
            g_screen->height_in_pixels,
            0
        };
        xcb_configure_window(
            g_conn, win,
            XCB_CONFIG_WINDOW_X | XCB_CONFIG_WINDOW_Y |
            XCB_CONFIG_WINDOW_WIDTH | XCB_CONFIG_WINDOW_HEIGHT |
            XCB_CONFIG_WINDOW_BORDER_WIDTH,
            vals);
    }
    uint32_t stack[1] = { XCB_STACK_MODE_ABOVE };
    xcb_configure_window(g_conn, win, XCB_CONFIG_WINDOW_STACK_MODE, stack);
    xcb_set_input_focus(g_conn, XCB_INPUT_FOCUS_POINTER_ROOT, win, XCB_CURRENT_TIME);
    g_active_win = win;
    write_windows_manifest();
    xcb_flush(g_conn);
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

    // Auto-shift ASCII uppercase and common shifted punctuation
    if (keysym >= 'A' && keysym <= 'Z') need_shift = 1;
    if (strchr("!@#$%^&*()_+{}|:\"<>?~", (int)keysym) != NULL) need_shift = 1;

    xcb_keycode_t* codes = xcb_key_symbols_get_keycode(g_keysyms, (xcb_keysym_t)keysym);
    if (!codes || codes[0] == XCB_NO_SYMBOL) {
        free(codes);
        return;
    }
    xcb_keycode_t kc = codes[0];
    free(codes);

    xcb_keycode_t shift_kc = 50; // standard X11 Shift_L
    xcb_keycode_t ctrl_kc  = 37; // standard X11 Control_L
    xcb_keycode_t alt_kc   = 64; // standard X11 Alt_L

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
        case LINX_IN_MOVE:
            xcb_test_fake_input(
                g_conn, XCB_MOTION_NOTIFY, 0, XCB_CURRENT_TIME,
                g_screen->root, (int16_t)pkt->a, (int16_t)pkt->b, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_BTN_DOWN:
            xcb_test_fake_input(g_conn, XCB_BUTTON_PRESS, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_BTN_UP:
            xcb_test_fake_input(g_conn, XCB_BUTTON_RELEASE, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_CLICK:
            xcb_test_fake_input(g_conn, XCB_BUTTON_PRESS, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_test_fake_input(g_conn, XCB_BUTTON_RELEASE, (uint8_t)pkt->a, XCB_CURRENT_TIME, XCB_NONE, 0, 0, 0);
            xcb_flush(g_conn);
            break;
        case LINX_IN_KEYSYM:
            inject_keysym((uint32_t)pkt->a, (uint32_t)pkt->b);
            break;
        case LINX_IN_FOCUS_WINDOW:
            if (pkt->a > 0) {
                focus_and_maximize((xcb_window_t)pkt->a, 1);
            }
            break;
        case LINX_IN_CLOSE_WINDOW:
            if (pkt->a > 0) {
                send_close_window((xcb_window_t)pkt->a);
            }
            break;
    }
}

static void handle_xcb_event(xcb_generic_event_t* ev) {
    uint8_t type = ev->response_type & ~0x80;
    switch (type) {
        case XCB_MAP_REQUEST: {
            xcb_map_request_event_t* e = (xcb_map_request_event_t*)ev;
            int is_dialog = is_transient_dialog(e->window);
            xcb_map_window(g_conn, e->window);
            if (!is_dialog) {
                register_window(e->window);
                focus_and_maximize(e->window, 1);
            } else {
                focus_and_maximize(e->window, 0);
            }
            break;
        }
        case XCB_CONFIGURE_REQUEST: {
            xcb_configure_request_event_t* e = (xcb_configure_request_event_t*)ev;
            if (!is_transient_dialog(e->window)) {
                focus_and_maximize(e->window, 1);
            } else {
                uint32_t vals[7];
                uint16_t mask = 0;
                int i = 0;
                if (e->value_mask & XCB_CONFIG_WINDOW_X) { mask |= XCB_CONFIG_WINDOW_X; vals[i++] = (uint32_t)e->x; }
                if (e->value_mask & XCB_CONFIG_WINDOW_Y) { mask |= XCB_CONFIG_WINDOW_Y; vals[i++] = (uint32_t)e->y; }
                if (e->value_mask & XCB_CONFIG_WINDOW_WIDTH) { mask |= XCB_CONFIG_WINDOW_WIDTH; vals[i++] = e->width; }
                if (e->value_mask & XCB_CONFIG_WINDOW_HEIGHT) { mask |= XCB_CONFIG_WINDOW_HEIGHT; vals[i++] = e->height; }
                if (mask) xcb_configure_window(g_conn, e->window, mask, vals);
            }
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
            unregister_window(e->window);
            break;
        }
        default:
            break;
    }
}

int main(void) {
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
    g_keysyms = xcb_key_symbols_alloc(g_conn);
    g_atom_wm_protocols = intern_atom("WM_PROTOCOLS");
    g_atom_wm_delete = intern_atom("WM_DELETE_WINDOW");

    // Claim window manager role on root window
    uint32_t root_mask[1] = {
        XCB_EVENT_MASK_SUBSTRUCTURE_REDIRECT | XCB_EVENT_MASK_SUBSTRUCTURE_NOTIFY
    };
    xcb_change_window_attributes(g_conn, g_screen->root, XCB_CW_EVENT_MASK, root_mask);
    xcb_flush(g_conn);

    // Open non-blocking Unix datagram socket for Trackpad & IME input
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
    fprintf(stderr, "[linx-wm] Ready %ux%u | sock=%s\n",
            g_screen->width_in_pixels, g_screen->height_in_pixels, sock_path);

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
    if (g_keysyms) xcb_key_symbols_free(g_keysyms);
    xcb_disconnect(g_conn);
    return 0;
}

/*
 * linx-display-demo — Lightweight zero-dependency X11 Display Self-Test & Health Check.
 * Proves X11 rendering, resizing, FPS pacing, pointer/touch/click, keyboard input,
 * and X11 extensions (RANDR, MIT-SHM, Composite, XFIXES, DAMAGE) are alive.
 */
#define _GNU_SOURCE
#include <poll.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <xcb/xcb.h>

struct bitmap_glyph { int advance; uint64_t rows[62]; };
struct bitmap_font { const struct bitmap_glyph *glyph; int width, height, baseline; };
#include "desktop_font.inc"

static xcb_connection_t *c;
static xcb_drawable_t win;
static xcb_gcontext_t gc;
static int win_w = 720, win_h = 520;
static int ptr_x = 360, ptr_y = 260;
static int click_x = -1, click_y = -1, click_btn = 0, click_ttl = 0;
static int last_keycode = 0;
static int ext_randr = 0, ext_shm = 0, ext_comp = 0, ext_xfixes = 0, ext_damage = 0;

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
}

static void fill_rect(int x, int y, int w, int h, uint32_t color) {
    if (w <= 0 || h <= 0) return;
    xcb_change_gc(c, gc, XCB_GC_FOREGROUND, &color);
    xcb_rectangle_t r = {(int16_t)x, (int16_t)y, (uint16_t)w, (uint16_t)h};
    xcb_poly_fill_rectangle(c, win, gc, 1, &r);
}

static void draw_str(int x, int y, const char *text, const struct bitmap_font *f, uint32_t color) {
    if (!text) return;
    xcb_change_gc(c, gc, XCB_GC_FOREGROUND, &color);
    int cx = x;
    for (const unsigned char *p = (const unsigned char *)text; *p; ++p) {
        int ch = (*p >= 32 && *p <= 126) ? *p : '?';
        const struct bitmap_glyph *g = &f->glyph[ch - 32];
        xcb_rectangle_t spans[256];
        int sc = 0;
        for (int row = 0; row < f->height; ++row) {
            uint64_t bits = g->rows[row];
            int col = 0;
            while (col < f->width) {
                if (!(bits & (1ULL << col))) { ++col; continue; }
                int start = col;
                while (col < f->width && (bits & (1ULL << col))) ++col;
                spans[sc++] = (xcb_rectangle_t){
                    (int16_t)(cx + start), (int16_t)(y - f->baseline + row),
                    (uint16_t)(col - start), 1
                };
                if (sc == 256) {
                    xcb_poly_fill_rectangle(c, win, gc, sc, spans);
                    sc = 0;
                }
            }
        }
        if (sc) xcb_poly_fill_rectangle(c, win, gc, sc, spans);
        cx += g->advance;
    }
}

static int query_ext(const char *name) {
    xcb_query_extension_cookie_t ck = xcb_query_extension(c, (uint16_t)strlen(name), name);
    xcb_query_extension_reply_t *rep = xcb_query_extension_reply(c, ck, NULL);
    int ok = (rep && rep->present) ? 1 : 0;
    free(rep);
    return ok;
}

static void paint(int fps, int tick) {
    // Deep slate background
    fill_rect(0, 0, win_w, win_h, 0x0d1625);

    // Animated accent bar at top (proves continuous rendering)
    int bar_w = win_w / 3;
    int bar_x = (tick * 6) % (win_w + bar_w) - bar_w;
    fill_rect(0, 0, win_w, 6, 0x1e2c42);
    fill_rect(bar_x < 0 ? 0 : bar_x, 0, bar_w, 6, 0x5eead4);

    // Header card
    fill_rect(24, 24, win_w - 48, 86, 0x152236);
    draw_str(42, 62, "Linx Display Demo & Health Check", &heading, 0xf2f7ff);
    char sub[128];
    const char *gpu = getenv("LINX_GPU_TIER");
    snprintf(sub, sizeof(sub), "Resolution: %dx%d  |  FPS: %d  |  GPU: %s",
             win_w, win_h, fps, (gpu && gpu[0]) ? gpu : "auto");
    draw_str(42, 92, sub, &regular, 0x94f1d0);

    // Extension badges
    fill_rect(24, 126, win_w - 48, 72, 0x152236);
    draw_str(42, 152, "X11 Extensions", &regular, 0x9bb0cc);
    char exts[160];
    snprintf(exts, sizeof(exts), "RANDR:%s  SHM:%s  Composite:%s  XFIXES:%s  DAMAGE:%s",
             ext_randr ? "OK" : "-", ext_shm ? "OK" : "-",
             ext_comp ? "OK" : "-", ext_xfixes ? "OK" : "-", ext_damage ? "OK" : "-");
    draw_str(42, 182, exts, &regular, 0xf2f7ff);

    // Interactive input canvas
    int cx = 24, cy = 214, cw = win_w - 48, ch = win_h - 274;
    if (ch < 80) ch = 80;
    fill_rect(cx, cy, cw, ch, 0x101c2e);

    // Color calibration strip inside canvas
    static const uint32_t swatches[] = {0xef4444, 0xf59e0b, 0x22c55e, 0x06b6d4, 0x3b82f6, 0xa855f7, 0xf2f7ff};
    int sw = (cw - 32) / 7;
    for (int i = 0; i < 7; ++i) {
        fill_rect(cx + 16 + i * sw, cy + 14, sw - 6, 18, swatches[i]);
    }

    // Live pointer crosshair inside canvas
    int px = ptr_x < cx ? cx : (ptr_x > cx + cw - 1 ? cx + cw - 1 : ptr_x);
    int py = ptr_y < cy ? cy : (ptr_y > cy + ch - 1 ? cy + ch - 1 : ptr_y);
    fill_rect(cx, py, cw, 1, 0x2a4563);
    fill_rect(px, cy, 1, ch, 0x2a4563);
    fill_rect(px - 6, py - 6, 12, 12, 0x5eead4);

    // Click ripple marker
    if (click_ttl > 0 && click_x >= cx && click_y >= cy) {
        int r = (20 - click_ttl) * 2 + 8;
        uint32_t col = (click_btn == 3) ? 0xf59e0b : 0x5eead4;
        fill_rect(click_x - r, click_y - r, r * 2, 2, col);
        fill_rect(click_x - r, click_y + r, r * 2, 2, col);
        fill_rect(click_x - r, click_y - r, 2, r * 2, col);
        fill_rect(click_x + r, click_y - r, 2, r * 2, col);
    }

    // Live input readout
    char inp[160];
    snprintf(inp, sizeof(inp), "Pointer: (%d, %d)  |  Last Click: btn %d  |  Last Keycode: %d",
             ptr_x, ptr_y, click_btn, last_keycode);
    draw_str(cx + 16, cy + ch - 18, inp, &regular, 0xf2f7ff);

    // Footer hint
    draw_str(24, win_h - 22, "Move, click, right-click, or type to test input. Press Esc or Q to close.",
             &regular, 0x9bb0cc);
    xcb_flush(c);
}

int main(void) {
    (void)wordmark;
    int screen_num = 0;
    c = xcb_connect(NULL, &screen_num);
    if (!c || xcb_connection_has_error(c)) {
        fprintf(stderr, "linx-display-demo: cannot connect to X11 display '%s'\n",
                getenv("DISPLAY") ? getenv("DISPLAY") : "(unset)");
        return 1;
    }

    const xcb_setup_t *setup = xcb_get_setup(c);
    xcb_screen_iterator_t iter = xcb_setup_roots_iterator(setup);
    for (int i = 0; i < screen_num; ++i) xcb_screen_next(&iter);
    xcb_screen_t *scr = iter.data;

    if (scr->width_in_pixels > 0 && scr->width_in_pixels < win_w) win_w = scr->width_in_pixels - 24;
    if (scr->height_in_pixels > 0 && scr->height_in_pixels - 80 < win_h) win_h = scr->height_in_pixels - 80;
    if (win_w < 320) win_w = 320;
    if (win_h < 320) win_h = 320;

    ext_randr  = query_ext("RANDR");
    ext_shm    = query_ext("MIT-SHM");
    ext_comp   = query_ext("Composite");
    ext_xfixes = query_ext("XFIXES");
    ext_damage = query_ext("DAMAGE");

    win = xcb_generate_id(c);
    uint32_t mask = XCB_CW_BACK_PIXEL | XCB_CW_EVENT_MASK;
    uint32_t vals[2] = {
        0x0d1625,
        XCB_EVENT_MASK_EXPOSURE | XCB_EVENT_MASK_STRUCTURE_NOTIFY |
        XCB_EVENT_MASK_POINTER_MOTION | XCB_EVENT_MASK_BUTTON_PRESS |
        XCB_EVENT_MASK_KEY_PRESS
    };
    xcb_create_window(c, XCB_COPY_FROM_PARENT, win, scr->root,
                      20, 20, (uint16_t)win_w, (uint16_t)win_h, 0,
                      XCB_WINDOW_CLASS_INPUT_OUTPUT, scr->root_visual, mask, vals);

    const char *title = "Linx Display Demo";
    xcb_change_property(c, XCB_PROP_MODE_REPLACE, win, XCB_ATOM_WM_NAME,
                        XCB_ATOM_STRING, 8, (uint32_t)strlen(title), title);

    // Handle WM_DELETE_WINDOW cleanly
    xcb_intern_atom_cookie_t pck = xcb_intern_atom(c, 1, 12, "WM_PROTOCOLS");
    xcb_intern_atom_cookie_t dck = xcb_intern_atom(c, 0, 16, "WM_DELETE_WINDOW");
    xcb_intern_atom_reply_t *prep = xcb_intern_atom_reply(c, pck, NULL);
    xcb_intern_atom_reply_t *drep = xcb_intern_atom_reply(c, dck, NULL);
    xcb_atom_t wm_delete = (drep) ? drep->atom : XCB_NONE;
    if (prep && drep) {
        xcb_change_property(c, XCB_PROP_MODE_REPLACE, win, prep->atom, XCB_ATOM_ATOM, 32, 1, &wm_delete);
    }
    free(prep);
    free(drep);

    gc = xcb_generate_id(c);
    xcb_create_gc(c, gc, win, 0, NULL);
    xcb_map_window(c, win);
    xcb_flush(c);

    int xfd = xcb_get_file_descriptor(c);
    int frames = 0, fps = 60, tick = 0;
    uint64_t fps_t0 = now_ms();
    bool running = true;

    while (running && !xcb_connection_has_error(c)) {
        struct pollfd pfd = {xfd, POLLIN, 0};
        poll(&pfd, 1, 16);

        xcb_generic_event_t *ev;
        while ((ev = xcb_poll_for_event(c)) != NULL) {
            uint8_t t = ev->response_type & ~0x80;
            if (t == XCB_CONFIGURE_NOTIFY) {
                xcb_configure_notify_event_t *ce = (xcb_configure_notify_event_t *)ev;
                if (ce->width > 64 && ce->height > 64) {
                    win_w = ce->width;
                    win_h = ce->height;
                }
            } else if (t == XCB_MOTION_NOTIFY) {
                xcb_motion_notify_event_t *me = (xcb_motion_notify_event_t *)ev;
                ptr_x = me->event_x;
                ptr_y = me->event_y;
            } else if (t == XCB_BUTTON_PRESS) {
                xcb_button_press_event_t *be = (xcb_button_press_event_t *)ev;
                click_x = be->event_x;
                click_y = be->event_y;
                click_btn = be->detail;
                click_ttl = 20;
            } else if (t == XCB_KEY_PRESS) {
                xcb_key_press_event_t *ke = (xcb_key_press_event_t *)ev;
                last_keycode = ke->detail;
                // X11 evdev keycodes: 9 = Escape, 24 = Q
                if (ke->detail == 9 || ke->detail == 24) running = false;
            } else if (t == XCB_CLIENT_MESSAGE) {
                xcb_client_message_event_t *cm = (xcb_client_message_event_t *)ev;
                if (wm_delete != XCB_NONE && cm->data.data32[0] == wm_delete) running = false;
            }
            free(ev);
        }

        if (click_ttl > 0) --click_ttl;
        paint(fps, tick++);
        ++frames;
        uint64_t t1 = now_ms();
        if (t1 - fps_t0 >= 1000) {
            fps = frames;
            frames = 0;
            fps_t0 = t1;
        }
    }

    xcb_disconnect(c);
    return 0;
}

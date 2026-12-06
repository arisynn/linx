#define _GNU_SOURCE
#include "linx_desktop.h"

#include <ctype.h>
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <time.h>
#include <unistd.h>

#define APP_LIMIT 256
#define HIT_LIMIT (MAX_WINDOWS + 32)

enum surface_id { WALLPAPER, PANEL, DOCK, MENU, DIVIDER, SURFACE_COUNT };
enum icon_id { APPS, HOME, SPLIT, CLOSE, SWAP, BROWSER, TERMINAL, FILES, SETTINGS, PREVIOUS, NEXT, APP, WINDOWS };
enum command_id { PICK_APP, HOST_TERMINAL, HOST_FILES, HOST_SETTINGS, SHOW_MENU, SHOW_WINDOWS,
                  SHOW_HOME, TOGGLE_SPLIT, SWAP_PANES, CLOSE_ACTIVE, PICK_WINDOW, PAGE_PREV, PAGE_NEXT };

struct bitmap_glyph { int advance; uint64_t rows[62]; };
struct bitmap_font { const struct bitmap_glyph *glyph; int width, height, baseline; };
#include "desktop_font.inc"

struct palette { uint32_t bg, panel, raised, border, ink, muted, accent, selected, horizon, hill, fore; };
static const struct palette themes[] = {
    {0x101b25, 0x15222d, 0x213342, 0x354953, 0xf3f7f3, 0xabc1c7, 0x9ae6be, 0x28483e, 0x244e4b, 0x1a3a3c, 0x142d34},
    {0xe9f1e9, 0xf7faf5, 0xe2ece3, 0xbccfc2, 0x202e2a, 0x4e625b, 0x146049, 0xcbe8d5, 0xc6dec9, 0xaccfbb, 0x96bda9}
};
static const struct palette *theme = &themes[0];

struct surface {
    xcb_window_t win;
    int x, y, w, h;
    bool visible, dirty;
};
struct hit {
    int x, y, w, h;
    enum surface_id surface;
    enum command_id command;
    unsigned value;
};
struct app { char name[128], exec[768], path[PATH_MAX]; };

static xcb_connection_t *connection;
static xcb_screen_t *screen;
static xcb_gcontext_t gc;
static xcb_drawable_t target;
static struct surface surfaces[SURFACE_COUNT];
static struct hit hits[HIT_LIMIT];
static struct app apps[APP_LIMIT];
static int hit_count, app_count, page, view_w, view_h, window_count;
static int hover_surface = -1, hover_x, hover_y;
static int clock_minute = -1;
static bool show_home, show_split, show_fullscreen, dragging_divider, window_menu;
static bool geometry_dirty;
static char host_file[PATH_MAX], message[128];
static const managed_win_t *clients;
static xcb_window_t active_client;

static int min_int(int a, int b) { return a < b ? a : b; }
static int max_int(int a, int b) { return a > b ? a : b; }

static void ink(uint32_t color) {
    xcb_change_gc(connection, gc, XCB_GC_FOREGROUND, &color);
}

static void rect(int x, int y, int w, int h, uint32_t color) {
    if (w <= 0 || h <= 0) return;
    xcb_rectangle_t box = {x, y, w, h};
    ink(color);
    xcb_poly_fill_rectangle(connection, target, gc, 1, &box);
}

static void round_rect(int x, int y, int w, int h, int radius, uint32_t color) {
    radius = min_int(radius, min_int(w, h) / 2);
    if (radius <= 0) return;
    int d = radius * 2;
    xcb_rectangle_t boxes[] = {{x + radius, y, w - d, h}, {x, y + radius, w, h - d}};
    xcb_arc_t arcs[] = {
        {x, y, d, d, 90 * 64, 90 * 64}, {x + w - d, y, d, d, 0, 90 * 64},
        {x, y + h - d, d, d, 180 * 64, 90 * 64}, {x + w - d, y + h - d, d, d, 270 * 64, 90 * 64}
    };
    ink(color);
    xcb_poly_fill_rectangle(connection, target, gc, 2, boxes);
    xcb_poly_fill_arc(connection, target, gc, 4, arcs);
}

static void line(int x, int y, const xcb_point_t *points, int count, uint32_t color) {
    xcb_point_t p[12];
    for (int i = 0; i < count; ++i) p[i] = (xcb_point_t){x + points[i].x, y + points[i].y};
    ink(color);
    xcb_poly_line(connection, XCB_COORD_MODE_ORIGIN, target, gc, count, p);
}

static uint8_t glyph_id(const unsigned char **p) {
    unsigned char ch = *(*p)++;
    if (ch >= 128) {
        while ((**p & 0xc0) == 0x80) ++*p;
        return '?';
    }
    return ch < 32 ? ' ' : ch;
}

static int text_width(const struct bitmap_font *font, const char *text) {
    const unsigned char *p = (const unsigned char *)text;
    int width = 0;
    while (*p) width += font->glyph[glyph_id(&p)].advance;
    return width;
}

static void draw_text(int x, int y, int limit, const char *text, const struct bitmap_font *font, uint32_t color) {
    if (limit <= 0) return;
    xcb_rectangle_t spans[2048];
    int count = 0;
    bool clipped = text_width(font, text) > limit;
    int ellipsis = clipped ? text_width(font, "...") : 0;
    const unsigned char *p = (const unsigned char *)text;
    const unsigned char *dots = (const unsigned char *)"...";
    int end = x + limit;
    y -= font->baseline;
    ink(color);
    while (*p && x < end) {
        const struct bitmap_glyph *glyph = &font->glyph[glyph_id(&p)];
        if (x + glyph->advance + ellipsis > end) {
            if (!clipped) break;
            p = dots;
            clipped = false;
            ellipsis = 0;
            continue;
        }
        for (int row = 0; row < font->height; ++row) {
            uint64_t bits = glyph->rows[row];
            while (bits) {
                int left = __builtin_ctzll(bits);
                int right = left;
                do {
                    bits &= ~(UINT64_C(1) << right++);
                } while (right < font->width && ((bits >> right) & 1));
                int width = min_int(right - left, end - x - left);
                if (width <= 0) break;
                spans[count++] = (xcb_rectangle_t){x + left, y + row, width, 1};
                if (count == (int)(sizeof(spans) / sizeof(spans[0]))) {
                    xcb_poly_fill_rectangle(connection, target, gc, count, spans);
                    count = 0;
                }
            }
        }
        x += glyph->advance;
    }
    if (count) xcb_poly_fill_rectangle(connection, target, gc, count, spans);
}

static void centered(int x, int y, int width, const char *text, const struct bitmap_font *font, uint32_t color) {
    int measured = text_width(font, text);
    int left = x + max_int(0, (width - measured) / 2);
    draw_text(left, y, x + width - left, text, font, color);
}

#define STROKE(...) do { \
    const xcb_point_t points[] = {__VA_ARGS__}; \
    line(x, y, points, (int)(sizeof(points) / sizeof(points[0])), color); \
} while (0)

static void icon(int x, int y, enum icon_id kind, uint32_t color) {
    switch (kind) {
        case APPS:
            for (int i = 0; i < 4; ++i) rect(x + 2 + i % 2 * 11, y + 2 + i / 2 * 11, 7, 7, color);
            break;
        case HOME:
            STROKE({2, 11}, {12, 2}, {22, 11}, {20, 11}, {20, 22}, {4, 22}, {4, 11});
            break;
        case SPLIT:
            STROKE({2, 4}, {22, 4}, {22, 20}, {2, 20}, {2, 4});
            STROKE({12, 4}, {12, 20});
            break;
        case CLOSE:
            STROKE({5, 5}, {19, 19});
            STROKE({19, 5}, {5, 19});
            break;
        case SWAP:
            STROKE({2, 7}, {21, 7}, {16, 2});
            STROKE({22, 17}, {3, 17}, {8, 22});
            break;
        case WINDOWS:
            STROKE({7, 5}, {7, 2}, {22, 2}, {22, 16}, {19, 16});
            STROKE({2, 7}, {17, 7}, {17, 22}, {2, 22}, {2, 7});
            break;
        case BROWSER: {
            xcb_arc_t circle = {x+2, y+2, 20, 20, 0, 360*64};
            ink(color);
            xcb_poly_arc(connection, target, gc, 1, &circle);
            STROKE({2, 12}, {22, 12});
            STROKE({12, 2}, {8, 8}, {8, 16}, {12, 22}, {16, 16}, {16, 8}, {12, 2});
            break;
        }
        case TERMINAL:
            STROKE({2, 4}, {22, 4}, {22, 20}, {2, 20}, {2, 4});
            STROKE({6, 8}, {9, 11}, {6, 14});
            STROKE({12, 14}, {17, 14});
            break;
        case FILES:
            STROKE({2, 20}, {2, 5}, {10, 5}, {13, 8}, {22, 8}, {22, 20}, {2, 20});
            break;
        case SETTINGS:
            STROKE({4, 6}, {20, 6});
            STROKE({4, 12}, {20, 12});
            STROKE({4, 18}, {20, 18});
            rect(x+7, y+3, 3, 6, color);
            rect(x+15, y+9, 3, 6, color);
            rect(x+10, y+15, 3, 6, color);
            break;
        case PREVIOUS: STROKE({15, 4}, {7, 12}, {15, 20}); break;
        case NEXT: STROKE({9, 4}, {17, 12}, {9, 20}); break;
        case APP:
            STROKE({12, 2}, {22, 8}, {22, 17}, {12, 22}, {2, 17}, {2, 8}, {12, 2});
            STROKE({2, 8}, {12, 14}, {22, 8});
            STROKE({12, 14}, {12, 22});
            break;
    }
}

static bool hit_box(enum surface_id surface, int x, int y, int w, int h,
                    enum command_id command, unsigned value) {
    if (hit_count >= HIT_LIMIT) return false;
    hits[hit_count] = (struct hit){x, y, w, h, surface, command, value};
    ++hit_count;
    return hover_surface == (int)surface && hover_x >= x && hover_x < x+w && hover_y >= y && hover_y < y+h;
}

static void button(enum surface_id surface, int x, int y, int w, int h, enum icon_id glyph,
                   const char *text, enum command_id command, unsigned value, bool selected) {
    bool hovered = hit_box(surface, x, y, w, h, command, value);
    uint32_t color = selected || hovered ? theme->accent : theme->ink;
    round_rect(x, y, w, h, 9, selected || hovered ? theme->selected : theme->raised);
    icon(text ? x + 10 : x + (w - 24) / 2, y + (h - 24) / 2, glyph, color);
    if (text) draw_text(x + 43, y + h / 2 + 6, w - 49, text, &regular, color);
}

static uint32_t blend(uint32_t low, uint32_t high, unsigned amount) {
    uint32_t result = 0;
    for (int shift = 0; shift <= 16; shift += 8) {
        unsigned a = (low >> shift) & 255, b = (high >> shift) & 255;
        result |= ((a * (100 - amount) + b * amount) / 100) << shift;
    }
    return result;
}

static void paint_wallpaper(void) {
    for (int y = 0; y < view_h; y += 5) {
        rect(0, y, view_w, 5, blend(theme->bg, theme->horizon, (unsigned)(y * 94 / view_h)));
    }

    int size = min_int(view_w * 57 / 100, view_h * 68 / 100);
    int cx = view_w * 68 / 100, cy = view_h * 49 / 100;
    xcb_arc_t sun = {cx - size/2, cy - size/2, size, size, 0, 360*64};
    ink(blend(theme->horizon, theme->accent, theme == &themes[0] ? 24 : 13));
    xcb_poly_fill_arc(connection, target, gc, 1, &sun);
    for (int i = 0; i < 3; ++i) {
        int d = size + 28 + i * 25;
        xcb_arc_t orbit = {cx - d/2, cy - d/2, d, d, 0, 360*64};
        ink(blend(theme->horizon, theme->accent, 31 - i * 7));
        xcb_poly_arc(connection, target, gc, 1, &orbit);
    }

    xcb_point_t ridge[] = {{0, view_h*75/100}, {view_w*18/100, view_h*65/100},
        {view_w*33/100, view_h*70/100}, {view_w*53/100, view_h*56/100},
        {view_w*61/100, view_h*63/100}, {view_w*83/100, view_h*52/100},
        {view_w, view_h*62/100}, {view_w, view_h}, {0, view_h}};
    xcb_point_t front[] = {{0, view_h*85/100}, {view_w*25/100, view_h*73/100},
        {view_w*42/100, view_h*81/100}, {view_w*72/100, view_h*66/100},
        {view_w, view_h*75/100}, {view_w, view_h}, {0, view_h}};
    ink(theme->hill);
    xcb_fill_poly(connection, target, gc, XCB_POLY_SHAPE_NONCONVEX, XCB_COORD_MODE_ORIGIN,
                  sizeof(ridge)/sizeof(ridge[0]), ridge);
    ink(theme->fore);
    xcb_fill_poly(connection, target, gc, XCB_POLY_SHAPE_NONCONVEX, XCB_COORD_MODE_ORIGIN,
                  sizeof(front)/sizeof(front[0]), front);
    int left = max_int(25, view_w * 9 / 100);
    int top = max_int(76, view_h * 28 / 100);
    rect(left, top, 40, 3, theme->accent);
    draw_text(left, top + 64, view_w - left - 12, "Linx", &wordmark, theme->ink);
    draw_text(left, top + 94, view_w - left - 12, "Linux workspace", &heading, theme->ink);
}

static bool parse_desktop(const char *path, struct app *entry) {
    FILE *file = fopen(path, "r");
    if (!file) return false;
    char line[2048];
    bool main_section = false, hidden = false, terminal = false;
    memset(entry, 0, sizeof(*entry));
    while (fgets(line, sizeof(line), file)) {
        line[strcspn(line, "\r\n")] = 0;
        if (line[0] == '[') {
            if (main_section) break;
            main_section = !strcmp(line, "[Desktop Entry]");
        } else if (main_section) {
            if (!strncmp(line, "Name=", 5)) snprintf(entry->name, sizeof(entry->name), "%.*s", (int)sizeof(entry->name)-1, line+5);
            if (!strncmp(line, "Exec=", 5)) snprintf(entry->exec, sizeof(entry->exec), "%.*s", (int)sizeof(entry->exec)-1, line+5);
            if (!strcmp(line, "Hidden=true") || !strcmp(line, "NoDisplay=true")) hidden = true;
            if (!strcmp(line, "Terminal=true")) terminal = true;
            if (!strncmp(line, "Type=", 5) && strcmp(line+5, "Application")) hidden = true;
        }
    }
    fclose(file);
    snprintf(entry->path, sizeof(entry->path), "%s", path);
    if (terminal && access("/usr/bin/xterm", X_OK) == 0 && strlen(entry->exec) + 10 < sizeof(entry->exec)) {
        size_t length = strlen(entry->exec);
        memmove(entry->exec + 9, entry->exec, length + 1);
        memcpy(entry->exec, "xterm -e ", 9);
        terminal = false;
    }
    return entry->name[0] && entry->exec[0] && !hidden && !terminal;
}

static const char *filename(const char *path) {
    const char *slash = strrchr(path, '/');
    return slash ? slash + 1 : path;
}

static void scan_apps(const char *dir) {
    DIR *stream = opendir(dir);
    if (!stream) return;
    struct dirent *d;
    while (app_count < APP_LIMIT && (d = readdir(stream))) {
        size_t n = strlen(d->d_name);
        if (n <= 8 || strcmp(d->d_name+n-8, ".desktop")) continue;
        if (!strncasecmp(d->d_name, "firefox", 7) && app_count && !strcmp(apps[0].name, "Firefox")) continue;
        char path[PATH_MAX];
        if (snprintf(path, sizeof(path), "%s/%s", dir, d->d_name) >= (int)sizeof(path)) continue;
        if (!parse_desktop(path, &apps[app_count])) continue;
        bool duplicate = false;
        for (int i = 0; i < app_count; ++i) {
            if (!strcmp(filename(apps[i].path), d->d_name)) { duplicate = true; break; }
        }
        if (!duplicate) ++app_count;
    }
    closedir(stream);
}

static int app_compare(const void *a, const void *b) {
    const struct app *first = a, *second = b;
    return strcasecmp(first->name, second->name);
}

static void find_apps(void) {
    app_count = 0;
    if (access("/usr/lib/firefox/firefox", X_OK) == 0 ||
        access("/usr/bin/firefox", X_OK) == 0) {
        apps[app_count++] = (struct app){"Firefox", "/usr/bin/linx-firefox", ""};
    }
    int first = app_count;
    const char *home = getenv("HOME");
    char dir[PATH_MAX];
    if (home && snprintf(dir, sizeof(dir), "%s/.local/share/applications", home) < (int)sizeof(dir))
        scan_apps(dir);
    scan_apps("/usr/local/share/applications");
    scan_apps("/usr/share/applications");
    qsort(apps + first, app_count - first, sizeof(apps[0]), app_compare);
}

static void launch_app(const struct app *app) {
    char command[sizeof(app->exec)];
    char *args[64];
    size_t n = 0;
    const char *read = app->exec;
    char *out = command;
    while (*read && n + 1 < sizeof(args)/sizeof(args[0])) {
        while (isspace((unsigned char)*read)) ++read;
        if (!*read) break;
        char quote = 0;
        char *start = out;
        while (*read && (quote || !isspace((unsigned char)*read))) {
            char ch = *read++;
            if (ch == '\\' && *read) { *out++ = *read++; continue; }
            if (ch == quote) { quote = 0; continue; }
            if (!quote && ch == '"') { quote = ch; continue; }
            if (ch == '%' && *read) {
                char field = *read++;
                if (field == '%') *out++ = '%';
                if (field == 'c' && !quote && out == start && (!*read || isspace((unsigned char)*read)))
                    args[n++] = (char *)app->name;
                if (field == 'k' && !quote && out == start && (!*read || isspace((unsigned char)*read)))
                    args[n++] = (char *)app->path;
                continue;
            }
            *out++ = ch;
        }
        if (out != start) {
            args[n++] = start;
            *out++ = 0;
        }
    }
    if (!n) return;
    args[n] = NULL;
    pid_t child = fork();
    if (child == 0) {
        close(xcb_get_file_descriptor(connection));
        execvp(args[0], args);
        perror(args[0]);
        _exit(127);
    }
    if (child < 0) snprintf(message, sizeof(message), "Unable to start application");
}

static void open_host(const char *destination) {
    char temp[PATH_MAX];
    if (!host_file[0] || snprintf(temp, sizeof(temp), "%s.tmp", host_file) >= (int)sizeof(temp)) return;
    FILE *file = fopen(temp, "w");
    if (!file) return;
    fputs(destination, file);
    if (fclose(file) == 0) rename(temp, host_file);
}

static void place(enum surface_id id, int x, int y, int w, int h, bool visible) {
    struct surface *s = &surfaces[id];
    if (visible) {
        if (s->x != x || s->y != y || s->w != w || s->h != h) {
            uint32_t size[] = {x, y, w, h};
            xcb_configure_window(connection, s->win, XCB_CONFIG_WINDOW_X | XCB_CONFIG_WINDOW_Y |
                                 XCB_CONFIG_WINDOW_WIDTH | XCB_CONFIG_WINDOW_HEIGHT, size);
            s->x = x; s->y = y; s->w = w; s->h = h;
            s->dirty = true;
        }
        if (!s->visible) { xcb_map_window(connection, s->win); s->dirty = true; }
    } else if (s->visible) {
        xcb_unmap_window(connection, s->win);
    }
    s->visible = visible;
}

static void stack(enum surface_id id, uint32_t direction) {
    if (surfaces[id].visible)
        xcb_configure_window(connection, surfaces[id].win, XCB_CONFIG_WINDOW_STACK_MODE, &direction);
}

static void paint_panel(void) {
    rect(0, 0, view_w, LINX_PANEL_HEIGHT, theme->panel);
    rect(0, LINX_PANEL_HEIGHT - 1, view_w, 1, theme->border);
    button(PANEL, 8, 7, 108, 38, APPS, "Apps", SHOW_MENU, 0, surfaces[MENU].visible && !window_menu);
    button(PANEL, 123, 7, 46, 38, HOME, NULL, SHOW_HOME, 0, show_home);
    button(PANEL, 176, 7, 46, 38, SPLIT, NULL, TOGGLE_SPLIT, 0, show_split);
    if (show_split && window_count >= 2) button(PANEL, 229, 7, 46, 38, SWAP, NULL, SWAP_PANES, 0, false);

    int left = show_split && window_count >= 2 ? 283 : 230;
    bool clock = view_w >= 410;
    int right = view_w - (clock ? 77 : 8);
    if (window_count) {
        button(PANEL, right - 44, 7, 44, 38, CLOSE, NULL, CLOSE_ACTIVE, 0, false);
        right -= 50;
    }
    if (window_count && right - left >= 47) {
        button(PANEL, left, 7, 44, 38, WINDOWS, NULL, SHOW_WINDOWS, 0, surfaces[MENU].visible && window_menu);
        left += 52;
    }
    if (right - left >= 105 && window_count) {
        int task_width = min_int(230, (right - left) / min_int(window_count, max_int(1, (right-left)/120)));
        for (int i = 0; i < window_count && left + task_width <= right; ++i) {
            button(PANEL, left, 7, task_width - 6, 38, APP, clients[i].title,
                   PICK_WINDOW, clients[i].win, !show_home && clients[i].win == active_client);
            left += task_width;
        }
    }
    if (clock) {
        time_t now = time(NULL);
        struct tm local;
        char value[16] = "";
        if (localtime_r(&now, &local)) strftime(value, sizeof(value), "%H:%M", &local);
        centered(view_w - 73, 32, 65, value, &regular, theme->muted);
    }
}

static void paint_dock(void) {
    int w = surfaces[DOCK].w, item = (w - 16) / 4;
    const char *labels[] = {"Browser", "Terminal", "Files", "Settings"};
    enum icon_id icons[] = {BROWSER, TERMINAL, FILES, SETTINGS};
    enum command_id commands[] = {PICK_APP, HOST_TERMINAL, HOST_FILES, HOST_SETTINGS};
    rect(0, 0, w, 76, theme->panel);
    rect(0, 0, w, 2, theme->border);
    for (int i = 0; i < 4; ++i) {
        int x = 8 + item*i;
        bool over = hit_box(DOCK, x, 7, item-3, 62, commands[i], APP_LIMIT);
        if (over) round_rect(x, 7, item-3, 62, 10, theme->selected);
        icon(x + (item-27)/2, 13, icons[i], theme->accent);
        centered(x, 58, item-3, labels[i], &regular, theme->ink);
    }
}

static int menu_items(int height) {
    return max_int(1, (height - 119) / 45);
}

static void paint_menu(void) {
    int w = surfaces[MENU].w, h = surfaces[MENU].h;
    int count = window_menu ? window_count : app_count;
    int rows = menu_items(h);
    int pages = max_int(1, (count + rows - 1) / rows);
    page = min_int(page, pages - 1);
    rect(0, 0, w, h, theme->panel);
    rect(0, 0, w, 2, theme->accent);
    draw_text(18, 37, w-68, window_menu ? "Open windows" : "Applications", &heading, theme->ink);
    button(MENU, w-49, 11, 38, 36, CLOSE, NULL, window_menu ? SHOW_WINDOWS : SHOW_MENU, 0, false);
    rect(18, 57, w-36, 1, theme->border);

    if (!count)
        draw_text(18, 92, w-36, window_menu ? "No open Linux windows" : "Install an app with pkg in Terminal",
                  &regular, theme->muted);
    for (int i = page * rows, row = 0; i < count && row < rows; ++i, ++row) {
        const char *title = window_menu ? clients[i].title : apps[i].name;
        button(MENU, 13, 66 + row*45, w-26, 39, window_menu ? WINDOWS : APP, title,
               window_menu ? PICK_WINDOW : PICK_APP, window_menu ? clients[i].win : (unsigned)i,
               window_menu && clients[i].win == active_client);
    }
    if (pages > 1) {
        char indicator[32];
        snprintf(indicator, sizeof(indicator), "%d / %d", page+1, pages);
        centered(50, h-17, w-100, indicator, &regular, theme->muted);
        if (page > 0) button(MENU, 13, h-41, 36, 31, PREVIOUS, NULL, PAGE_PREV, 0, false);
        if (page+1 < pages) button(MENU, w-49, h-41, 36, 31, NEXT, NULL, PAGE_NEXT, 0, false);
    } else if (*message) {
        draw_text(18, h-17, w-36, message, &regular, theme->muted);
    }
}

static void paint_divider(void) {
    struct surface *s = &surfaces[DIVIDER];
    rect(0, 0, s->w, s->h, theme->panel);
    if (s->w > s->h) round_rect(s->w/2-18, s->h/2-2, 36, 4, 2, theme->accent);
    else round_rect(s->w/2-2, s->h/2-18, 4, 36, 2, theme->accent);
}

void desktop_init(xcb_connection_t *conn, xcb_screen_t *display, const char *linx_home) {
    connection = conn;
    screen = display;
    snprintf(host_file, sizeof(host_file), "%s/tmp/linx_desktop_action", linx_home);
    gc = xcb_generate_id(connection);
    uint32_t style[] = {2, XCB_CAP_STYLE_ROUND, XCB_JOIN_STYLE_ROUND, 0};
    xcb_create_gc(connection, gc, screen->root,
                  XCB_GC_LINE_WIDTH | XCB_GC_CAP_STYLE | XCB_GC_JOIN_STYLE | XCB_GC_GRAPHICS_EXPOSURES, style);
    xcb_intern_atom_cookie_t cookie = xcb_intern_atom(connection, 0, 16, "_LINX_SHELL_ROLE");
    xcb_intern_atom_reply_t *role = xcb_intern_atom_reply(connection, cookie, NULL);
    const char *names[] = {"wallpaper", "panel", "dock", "launcher", "divider"};
    for (int i = 0; i < SURFACE_COUNT; ++i) {
        uint32_t attributes[] = {theme->bg, 1, XCB_EVENT_MASK_EXPOSURE | XCB_EVENT_MASK_BUTTON_PRESS |
            XCB_EVENT_MASK_BUTTON_RELEASE | XCB_EVENT_MASK_POINTER_MOTION | XCB_EVENT_MASK_LEAVE_WINDOW};
        surfaces[i].win = xcb_generate_id(connection);
        xcb_create_window(connection, XCB_COPY_FROM_PARENT, surfaces[i].win, screen->root,
                          0, 0, 1, 1, 0, XCB_WINDOW_CLASS_INPUT_OUTPUT, screen->root_visual,
                          XCB_CW_BACK_PIXEL | XCB_CW_OVERRIDE_REDIRECT | XCB_CW_EVENT_MASK, attributes);
        if (role) xcb_change_property(connection, XCB_PROP_MODE_REPLACE, surfaces[i].win, role->atom,
                                      XCB_ATOM_STRING, 8, strlen(names[i]), names[i]);
    }
    free(role);
}

void desktop_update(int width, int height, const managed_win_t *windows, int count,
                    xcb_window_t active, bool home, bool split, bool fullscreen) {
    geometry_dirty = geometry_dirty || view_w != width || view_h != height || show_home != home || show_fullscreen != fullscreen;
    if (window_count != count || active_client != active || show_split != split || geometry_dirty) hover_surface = -1;
    view_w = width; view_h = height; clients = windows; window_count = count;
    active_client = active; show_home = home; show_split = split; show_fullscreen = fullscreen;
    int dock_width = min_int(width - 24, 420);
    place(WALLPAPER, 0, 0, width, height, true);
    place(PANEL, 0, 0, width, LINX_PANEL_HEIGHT, !fullscreen);
    place(DOCK, (width-dock_width)/2, height-94, dock_width, 76, home && !fullscreen);
    place(MENU, 8, fullscreen ? 8 : LINX_PANEL_HEIGHT + 7, min_int(width-16, 428),
          min_int(height - LINX_PANEL_HEIGHT - 18, 447), surfaces[MENU].visible);
    if ((!split || count < 2 || home || fullscreen) && surfaces[DIVIDER].visible) place(DIVIDER, 0, 0, 0, 0, false);
    stack(WALLPAPER, home ? XCB_STACK_MODE_ABOVE : XCB_STACK_MODE_BELOW);
    stack(DOCK, XCB_STACK_MODE_ABOVE);
    stack(PANEL, XCB_STACK_MODE_ABOVE);
    stack(MENU, XCB_STACK_MODE_ABOVE);
    surfaces[PANEL].dirty = true;
    surfaces[MENU].dirty = true;
}

void desktop_divider(int x, int y, int width, int height) {
    place(DIVIDER, x, y, width, height, show_split && !show_home && !show_fullscreen);
    stack(DIVIDER, XCB_STACK_MODE_ABOVE);
    stack(MENU, XCB_STACK_MODE_ABOVE);
}

void desktop_set_theme(bool light) {
    const struct palette *next = &themes[light];
    if (theme == next) return;
    theme = next;
    for (int i = 0; i < SURFACE_COUNT; ++i) surfaces[i].dirty = true;
}

static void set_menu(bool visible, bool windows) {
    if (visible) {
        *message = 0;
        if (!windows) find_apps();
        page = 0;
    }
    window_menu = windows;
    hover_surface = -1;
    place(MENU, 8, show_fullscreen ? 8 : LINX_PANEL_HEIGHT + 7, min_int(view_w-16, 428),
          min_int(view_h - LINX_PANEL_HEIGHT - 18, 447), visible);
    stack(MENU, XCB_STACK_MODE_ABOVE);
    surfaces[PANEL].dirty = surfaces[MENU].dirty = true;
}

void desktop_menu(void) { set_menu(!surfaces[MENU].visible, false); }

bool desktop_owns(xcb_window_t window) {
    for (int i = 0; i < SURFACE_COUNT; ++i)
        if (surfaces[i].win == window) return true;
    return false;
}

void desktop_dismiss_outside(int x, int y) {
    for (int i = PANEL; i < SURFACE_COUNT; ++i) {
        const struct surface *s = &surfaces[i];
        if (s->visible && x >= s->x && y >= s->y && x < s->x+s->w && y < s->y+s->h) return;
    }
    if (surfaces[MENU].visible) set_menu(false, window_menu);
}

xcb_window_t desktop_browser_window(void) {
    for (int i = window_count - 1; i >= 0; --i) {
        xcb_get_property_cookie_t cookie = xcb_get_property(connection, 0, clients[i].win,
                                                             XCB_ATOM_WM_CLASS, XCB_ATOM_STRING, 0, 64);
        xcb_get_property_reply_t *reply = xcb_get_property_reply(connection, cookie, NULL);
        if (!reply) continue;
        size_t length = xcb_get_property_value_length(reply);
        const char *value = xcb_get_property_value(reply);
        bool browser = false;
        for (size_t j = 0; j < length;) {
            size_t n = strnlen(value+j, length-j);
            if (n == 7 && !strncasecmp(value+j, "firefox", n)) browser = true;
            j += n + 1;
        }
        free(reply);
        if (browser) return clients[i].win;
    }
    return XCB_NONE;
}

static bool restore_browser(desktop_input_t *input) {
    input->window = desktop_browser_window();
    if (input->window == XCB_NONE) return false;
    input->action = DESKTOP_FOCUS;
    set_menu(false, false);
    return true;
}

static int hit_at(enum surface_id id, int x, int y) {
    for (int i = 0; i < hit_count; ++i) {
        struct hit *hit = &hits[i];
        if (hit->surface == id && x >= hit->x && x < hit->x+hit->w && y >= hit->y && y < hit->y+hit->h)
            return i;
    }
    return -1;
}

static void run_hit(const struct hit *hit, desktop_input_t *input) {
    switch (hit->command) {
        case SHOW_HOME: set_menu(false, window_menu); input->action = DESKTOP_HOME; break;
        case TOGGLE_SPLIT: set_menu(false, window_menu); input->action = DESKTOP_SPLIT; break;
        case SWAP_PANES: input->action = DESKTOP_SWAP; break;
        case CLOSE_ACTIVE: input->action = DESKTOP_CLOSE; input->window = active_client; break;
        case PICK_WINDOW: set_menu(false, window_menu); input->action = DESKTOP_FOCUS; input->window = hit->value; break;
        case SHOW_MENU: set_menu(!surfaces[MENU].visible || window_menu, false); break;
        case SHOW_WINDOWS: set_menu(!surfaces[MENU].visible || !window_menu, true); break;
        case HOST_TERMINAL: open_host("terminal"); break;
        case HOST_FILES: open_host("files"); break;
        case HOST_SETTINGS: open_host("settings"); break;
        case PAGE_PREV: if (page > 0) --page; surfaces[MENU].dirty = true; break;
        case PAGE_NEXT: ++page; surfaces[MENU].dirty = true; break;
        case PICK_APP:
            if (hit->value == APP_LIMIT) {
                if (restore_browser(input)) break;
                set_menu(true, false);
                if (app_count && !strcmp(apps[0].name, "Firefox")) {
                    launch_app(&apps[0]);
                    set_menu(false, false);
                } else {
                    snprintf(message, sizeof(message), "Install Firefox from Linx Settings");
                }
            } else if (hit->value < (unsigned)app_count) {
                if (!strcmp(apps[hit->value].exec, "/usr/bin/linx-firefox") && restore_browser(input)) break;
                launch_app(&apps[hit->value]);
                set_menu(false, false);
            }
            break;
    }
}

bool desktop_event(xcb_generic_event_t *event, desktop_input_t *input) {
    uint8_t type = event->response_type & 0x7f;
    xcb_window_t win;
    switch (type) {
        case XCB_EXPOSE: win = ((xcb_expose_event_t *)event)->window; break;
        case XCB_BUTTON_PRESS: case XCB_BUTTON_RELEASE: case XCB_MOTION_NOTIFY:
            win = ((xcb_button_press_event_t *)event)->event; break;
        case XCB_LEAVE_NOTIFY: win = ((xcb_leave_notify_event_t *)event)->event; break;
        default: return false;
    }
    int id = 0;
    while (id < SURFACE_COUNT && surfaces[id].win != win) ++id;
    if (id == SURFACE_COUNT) return false;

    if (type == XCB_EXPOSE) surfaces[id].dirty = true;
    if (type == XCB_LEAVE_NOTIFY) {
        if (hover_surface == id) {
            hover_surface = -1;
            surfaces[id].dirty = true;
        }
        return true;
    }
    if (type != XCB_BUTTON_PRESS && type != XCB_BUTTON_RELEASE && type != XCB_MOTION_NOTIFY) return true;
    xcb_button_press_event_t *e = (xcb_button_press_event_t *)event;
    if (id == DIVIDER) {
        if (type == XCB_BUTTON_PRESS && e->detail == 1) dragging_divider = true;
        if (type == XCB_BUTTON_RELEASE && e->detail == 1) dragging_divider = false;
        if (type == XCB_MOTION_NOTIFY && dragging_divider) {
            input->action = DESKTOP_RESIZE_SPLIT;
            input->root_x = e->root_x; input->root_y = e->root_y;
        }
        return true;
    }
    int hit = hit_at(id, e->event_x, e->event_y);
    if (type == XCB_MOTION_NOTIFY) {
        int previous = hover_surface == id ? hit_at(id, hover_x, hover_y) : -1;
        if (hover_surface >= 0 && hover_surface != id) surfaces[hover_surface].dirty = true;
        if (hit != previous) surfaces[id].dirty = true;
        hover_surface = id;
        hover_x = e->event_x;
        hover_y = e->event_y;
    }
    if (type == XCB_BUTTON_PRESS && id == MENU && (e->detail == 4 || e->detail == 5)) {
        page = max_int(0, page + (e->detail == 4 ? -1 : 1));
        surfaces[id].dirty = true;
    }
    if (type == XCB_BUTTON_RELEASE && e->detail == 1 && hit >= 0) run_hit(&hits[hit], input);
    if (type == XCB_BUTTON_RELEASE && e->detail == 3 && id == WALLPAPER) desktop_menu();
    return true;
}

void desktop_paint(void) {
    int minute = (int)(time(NULL) / 60);
    if (minute != clock_minute) { clock_minute = minute; surfaces[PANEL].dirty = true; }
    for (int i = 0; i < SURFACE_COUNT; ++i) {
        if (surfaces[i].visible && surfaces[i].dirty) {
            int kept = 0;
            for (int j = 0; j < hit_count; ++j)
                if (hits[j].surface != (enum surface_id)i) hits[kept++] = hits[j];
            hit_count = kept;
            target = surfaces[i].win;
            switch (i) {
                case WALLPAPER: paint_wallpaper(); break;
                case PANEL: paint_panel(); break;
                case DOCK: paint_dock(); break;
                case MENU: paint_menu(); break;
                case DIVIDER: paint_divider(); break;
            }
            surfaces[i].dirty = false;
        }
    }
    geometry_dirty = false;
    xcb_flush(connection);
}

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

enum surface_id { WALLPAPER, PANEL, DESK_ICONS, MENU, DIVIDER, SURFACE_COUNT };
enum icon_id { LYNX, HOME, SPLIT, CLOSE, SWAP, BROWSER, TERMINAL, FILES, SETTINGS, PREVIOUS, NEXT, APP, WINDOWS, MINIMIZE };
enum menu_type { LAUNCHER_MENU, WINDOWS_MENU, SETTINGS_MENU, CONTEXT_MENU, TASK_MENU, TERMINAL_MENU };
enum command_id { PICK_APP, OPEN_TERMINAL, INSTALL_TERMINAL, HOST_FILES, HOST_SETTINGS, SHOW_MENU, SHOW_WINDOWS, SHOW_SETTINGS,
                  DISMISS_MENU, SHOW_HOME, TOGGLE_SPLIT, SWAP_PANES, PICK_WINDOW, TASK_WINDOW,
                  MINIMIZE_WINDOW, CLOSE_WINDOW, SPLIT_WINDOW, PAGE_PREV, PAGE_NEXT,
                  TASK_PREV, TASK_NEXT,
                  CYCLE_THEME, CYCLE_WALLPAPER, TOGGLE_ALIGNMENT };

struct bitmap_glyph { int advance; uint64_t rows[62]; };
struct bitmap_font { const struct bitmap_glyph *glyph; int width, height, baseline; };
#include "desktop_font.inc"

struct palette { uint32_t bg, panel, raised, border, ink, muted, accent, selected, horizon, hill, fore; };
static const struct palette themes[] = {
    {0x0d1625, 0x151e2d, 0x222e40, 0x35445a, 0xf2f7ff, 0xa7bad4, 0x94f1d0, 0x21463f, 0x1b3956, 0x203750, 0x163041},
    {0xe0edf1, 0xf2f7fa, 0xe5edf2, 0xb9cdd7, 0x17263b, 0x4d6074, 0x126047, 0xcde9dd, 0xc3dfea, 0xc6dedf, 0xa2c4d0}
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
static int hit_count, app_count, page, task_scroll, view_w, view_h, window_count;
static int hover_surface = -1, hover_x, hover_y;
static int clock_minute = -1;
static bool show_home, show_split, show_fullscreen, dragging_divider;
static bool panel_dragging, panel_drag_moved;
static int panel_drag_x;
static bool android_light, taskbar_left;
static enum menu_type menu_kind;
static int menu_anchor_x, menu_anchor_y;
static unsigned theme_choice, wallpaper_choice;
static xcb_window_t task_menu_client;
static char preferences_file[PATH_MAX];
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
        case LYNX:
            STROKE({2, 4}, {7, 8}, {17, 8}, {22, 4}, {21, 16}, {16, 21}, {12, 23},
                   {8, 21}, {3, 16}, {2, 4});
            STROKE({7, 13}, {9, 14});
            STROKE({17, 13}, {15, 14});
            STROKE({10, 17}, {12, 18}, {14, 17});
            break;
        case MINIMIZE:
            STROKE({5, 19}, {19, 19});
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

static void polygon(const xcb_point_t *points, unsigned int count, uint32_t color) {
    ink(color);
    xcb_fill_poly(connection, target, gc, XCB_POLY_SHAPE_NONCONVEX, XCB_COORD_MODE_ORIGIN, count, points);
}

static void paint_wallpaper(void) {
    const int w = view_w, h = view_h;
    xcb_pixmap_t background = xcb_generate_id(connection);
    xcb_create_pixmap(connection, screen->root_depth, background, screen->root, w, h);
    target = background;
    for (int y = 0; y < h; y += 4)
        rect(0, y, w, 4, blend(theme->bg, theme->horizon, (unsigned)(y * 100 / h)));

    if (wallpaper_choice == 1) {
        int diameter = min_int(w * 36 / 100, h * 52 / 100);
        xcb_arc_t sun = {w*62/100 - diameter/2, h*39/100 - diameter/2, diameter, diameter, 0, 360*64};
        ink(blend(theme->horizon, theme->accent, 40));
        xcb_poly_fill_arc(connection, target, gc, 1, &sun);
        const xcb_point_t peaks[] = {{0,h*74/100},{w*23/100,h*56/100},{w*35/100,h*64/100},
            {w*56/100,h*44/100},{w*70/100,h*62/100},{w*84/100,h*48/100},{w,h*64/100},{w,h},{0,h}};
        const xcb_point_t hills[] = {{0,h*84/100},{w*22/100,h*68/100},{w*40/100,h*81/100},
            {w*73/100,h*66/100},{w,h*83/100},{w,h},{0,h}};
        polygon(peaks, sizeof(peaks)/sizeof(peaks[0]), theme->hill);
        polygon(hills, sizeof(hills)/sizeof(hills[0]), theme->fore);
    } else if (wallpaper_choice == 2) {
        uint32_t grid = blend(theme->horizon, theme->accent, 20);
        for (int x = 0; x < w; x += 38) rect(x, 0, 1, h, grid);
        for (int y = 0; y < h; y += 38) rect(0, y, w, 1, grid);
        int size = min_int(w, h) * 44 / 100;
        for (int i = 0; i < 5; ++i) {
            int d = size + i*25;
            xcb_arc_t orbit = {w*63/100 - d/2, h/2 - d/2, d, d, 0, 360*64};
            ink(blend(grid, theme->accent, 52u - (unsigned)i*7));
            xcb_poly_arc(connection, target, gc, 1, &orbit);
        }
    } else {
        /* Layer angular ribbons with a gradient along the edge. */
        for (int i = 23; i >= 0; --i) {
            const int y = i * h / 100;
            const xcb_point_t band[] = {{0,h*74/100+y},{w*19/100,h*64/100+y},{w*44/100,h*72/100+y},
                {w*76/100,h*42/100+y},{w,h*35/100+y},{w,h*69/100+y},{w*65/100,h*85/100+y},{0,h}};
            polygon(band, sizeof(band)/sizeof(band[0]),
                    blend(theme->fore, theme->accent, (unsigned)(45 - i)));
        }
        const xcb_point_t ribbon[] = {{w*32/100,h*59/100},{w*70/100,h*35/100},{w,h*12/100},
            {w,h*29/100},{w*76/100,h*39/100},{w*57/100,h*57/100},{w*44/100,h*64/100}};
        polygon(ribbon, sizeof(ribbon)/sizeof(ribbon[0]), blend(theme->horizon, theme->accent, 34));
    }

    int right = w - max_int(22, w / 15);
    draw_text(right - 130, max_int(81, h*26/100), 135, "Linx", &wordmark, theme->ink);
    target = surfaces[WALLPAPER].win;
    xcb_change_window_attributes(connection, target, XCB_CW_BACK_PIXMAP, &background);
    xcb_clear_area(connection, 0, target, 0, 0, w, h);
    xcb_free_pixmap(connection, background);
}

static bool executable_in_path(const char *name) {
    const char *path = getenv("PATH");
    if (!path) return false;
    while (*path) {
        size_t n = strcspn(path, ":");
        char candidate[PATH_MAX];
        if (n && n < sizeof(candidate) &&
            snprintf(candidate, sizeof(candidate), "%.*s/%s", (int)n, path, name) < (int)sizeof(candidate) &&
            access(candidate, X_OK) == 0) return true;
        path += n;
        if (*path == ':') ++path;
    }
    return false;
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
    if (terminal && executable_in_path("xterm") && strlen(entry->exec) + 10 < sizeof(entry->exec)) {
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
    rect(0, 0, view_w, 1, theme->border);
    const bool compact = view_w < 605;
    const int launcher_width = compact ? 52 : 98;
    const int system_width = view_w >= 465 ? 112 : 60;
    const int pinned = (compact ? 2 : 3) * 48;
    const int task_space = window_count ? min_int(530, max_int(48, window_count * 152)) : 0;
    const int total = launcher_width + pinned + (window_count ? task_space + 9 : 0);
    int left = taskbar_left ? 10 : max_int(10, (view_w - min_int(total, view_w-system_width-26)) / 2 - system_width / 2);
    int right = view_w - system_width - 5;

    button(PANEL, left, 9, launcher_width, 44, LYNX, compact ? NULL : "Linx",
           SHOW_MENU, 0, menu_kind == LAUNCHER_MENU && surfaces[MENU].visible);
    left += launcher_width;
    button(PANEL, left + 3, 9, 43, 44, BROWSER, NULL, PICK_APP, APP_LIMIT, false);
    left += 48;
    button(PANEL, left + 3, 9, 43, 44, FILES, NULL, HOST_FILES, 0, false);
    left += 48;
    if (!compact) {
        button(PANEL, left + 3, 9, 43, 44, TERMINAL, NULL, OPEN_TERMINAL, 0, false);
        left += 48;
    }

    if (window_count && right - left >= 45) {
        rect(left+6, 16, 1, 30, theme->border);
        left += 13;
        int avail = right - left;
        int slots = max_int(1, avail / (compact ? 43 : 92));
        bool overflow = slots < window_count;
        int visible = overflow ? max_int(1, (avail - 64) / (compact ? 46 : 88)) : window_count;
        if (visible > window_count) visible = window_count;
        int max_scroll = max_int(0, window_count - visible);
        if (task_scroll > max_scroll) task_scroll = max_scroll;
        if (task_scroll < 0) task_scroll = 0;

        if (overflow && avail < 110) {
            button(PANEL, left, 9, min_int(avail, 45), 44, WINDOWS, NULL, SHOW_WINDOWS, 0, false);
        } else {
            int arrows_w = overflow ? 60 : 0;
            int width = max_int(41, min_int(165, (avail - arrows_w) / max_int(1, visible)));
            if (overflow) {
                button(PANEL, left, 9, 28, 44, PREVIOUS, NULL, TASK_PREV, 0, task_scroll > 0);
                left += 30;
            }
            for (int i = 0; i < visible && (task_scroll + i) < window_count; ++i) {
                const managed_win_t *win = &clients[task_scroll + i];
                bool focused = !show_home && win->win == active_client;
                button(PANEL, left, 9, width - 4, 44, APP, width >= 105 ? win->title : NULL,
                       TASK_WINDOW, win->win, focused);
                if (!win->minimized)
                    round_rect(left+(width-4)/2-8, 49, 16, 3, 1, focused ? theme->accent : theme->muted);
                left += width;
            }
            if (overflow) {
                button(PANEL, left, 9, 28, 44, NEXT, NULL, TASK_NEXT, 0, task_scroll < max_scroll);
            }
        }
    } else {
        task_scroll = 0;
    }

    int tray_x = view_w - system_width;
    rect(tray_x - 4, 16, 1, 30, theme->border);
    button(PANEL, tray_x+3, 9, 37, 44, SETTINGS, NULL, SHOW_SETTINGS, 0, false);
    if (system_width > 60) {
        time_t now = time(NULL);
        struct tm local;
        char time_text[12] = "", date_text[16] = "";
        if (localtime_r(&now, &local)) {
            strftime(time_text, sizeof(time_text), "%H:%M", &local);
            strftime(date_text, sizeof(date_text), "%d %b", &local);
        }
        centered(tray_x + 41, 26, 60, time_text, &regular, theme->ink);
        centered(tray_x + 41, 47, 60, date_text, &regular, theme->muted);
    }
    bool over = hit_box(PANEL, view_w-10, 4, 10, LINX_PANEL_HEIGHT-8, SHOW_HOME, 0);
    rect(view_w-5, 11, over ? 3 : 1, 40, over ? theme->accent : theme->border);
}

static void paint_shortcuts(void) {
    const char *names[] = {"Files", "Terminal", "Browser"};
    const enum icon_id icons[] = {FILES, TERMINAL, BROWSER};
    const enum command_id actions[] = {HOST_FILES, OPEN_TERMINAL, PICK_APP};
    rect(0, 0, 110, 84 * 3, theme->bg);
    for (int i = 0; i < 3; ++i) {
        int y = i * 84;
        bool over = hit_box(DESK_ICONS, 0, y, 110, 78, actions[i], APP_LIMIT);
        round_rect(2, y+2, 106, 73, 10, over ? theme->selected : theme->panel);
        round_rect(35, y+8, 39, 39, 11, theme->raised);
        icon(42, y+15, icons[i], theme->accent);
        centered(6, y+66, 98, names[i], &regular, theme->ink);
    }
}

static int menu_items(int height) {
    return max_int(1, (height - (menu_kind == LAUNCHER_MENU ? 208 : 123)) / 43);
}

static void menu_background(int w, int h) {
    rect(0, 0, w, h, theme->border);
    rect(1, 1, w-2, h-2, theme->panel);
}

static void menu_row(int index, enum icon_id symbol, const char *label, enum command_id command, unsigned value) {
    int rows = menu_kind == SETTINGS_MENU ? 6 : menu_kind == CONTEXT_MENU ? 5 : 4;
    int pitch = min_int(43, (surfaces[MENU].h - 60) / rows);
    button(MENU, 10, 56 + index*pitch, surfaces[MENU].w-20, pitch-3, symbol, label, command, value, false);
}

static void paint_menu(void) {
    int w = surfaces[MENU].w, h = surfaces[MENU].h;
    menu_background(w, h);
    const char *headings[] = {"Linx launcher", "Open windows", "Desktop settings", "Desktop", "Window actions", "X11 Terminal"};
    draw_text(18, 34, w - 66, headings[menu_kind], &heading, theme->ink);
    button(MENU, w-47, 9, 36, 34, CLOSE, NULL, DISMISS_MENU, 0, false);
    rect(11, 49, w-22, 1, theme->border);

    if (menu_kind == CONTEXT_MENU) {
        menu_row(0, APP, "Open launcher", SHOW_MENU, 0);
        menu_row(1, TERMINAL, "Open terminal", OPEN_TERMINAL, 0);
        menu_row(2, FILES, "Open File Manager", HOST_FILES, 0);
        menu_row(3, HOME, show_home ? "Show open windows" : "Show desktop", SHOW_HOME, 0);
        menu_row(4, SETTINGS, "Desktop settings", SHOW_SETTINGS, 0);
        return;
    }
    if (menu_kind == TERMINAL_MENU) {
        draw_text(16, 82, w-30, "Install xterm to open a terminal window", &regular, theme->muted);
        draw_text(16, 106, w-30, "inside this desktop.", &regular, theme->muted);
        button(MENU, 12, 119, w-24, 40, TERMINAL, "Install X11 Terminal", INSTALL_TERMINAL, 0, false);
        return;
    }
    if (menu_kind == TASK_MENU) {
        menu_row(0, WINDOWS, "Show window", PICK_WINDOW, task_menu_client);
        menu_row(1, MINIMIZE, "Minimize", MINIMIZE_WINDOW, task_menu_client);
        menu_row(2, SPLIT, "Split with another app", SPLIT_WINDOW, task_menu_client);
        menu_row(3, CLOSE, "Close window", CLOSE_WINDOW, task_menu_client);
        return;
    }
    if (menu_kind == SETTINGS_MENU) {
        const char *theme_labels[] = {"Theme / Follow Android", "Theme / Light", "Theme / Dark"};
        const char *walls[] = {"Wallpaper / Aurora", "Wallpaper / Ridgeline", "Wallpaper / Blueprint"};
        menu_row(0, SETTINGS, theme_labels[theme_choice], CYCLE_THEME, 0);
        menu_row(1, HOME, walls[wallpaper_choice], CYCLE_WALLPAPER, 0);
        menu_row(2, LYNX, taskbar_left ? "Taskbar / Left" : "Taskbar / Center", TOGGLE_ALIGNMENT, 0);
        menu_row(3, SPLIT, show_split ? "Window layout / Split" : "Window layout / Single", TOGGLE_SPLIT, 0);
        menu_row(4, SWAP, "Swap split panes", SWAP_PANES, 0);
        menu_row(5, SETTINGS, "Android settings", HOST_SETTINGS, 0);
        return;
    }

    bool windows = menu_kind == WINDOWS_MENU;
    int start_y = 56;
    if (!windows) {
        const enum icon_id icons[] = {BROWSER, FILES, TERMINAL, SETTINGS};
        const enum command_id actions[] = {PICK_APP, HOST_FILES, OPEN_TERMINAL, SHOW_SETTINGS};
        const char *labels[] = {"Browser", "Files", "Terminal", "Desktop"};
        int tile = (w - 30) / 4;
        for (int i = 0; i < 4; ++i) {
            int x = 9 + i * (tile + 4);
            bool over = hit_box(MENU, x, 59, tile, 64, actions[i], APP_LIMIT);
            round_rect(x, 59, tile, 64, 10, over ? theme->selected : theme->raised);
            icon(x+(tile-24)/2, 66, icons[i], theme->accent);
            centered(x+2, 113, tile-4, labels[i], &regular, theme->ink);
        }
        draw_text(14, 150, w-28, "All Linux apps", &regular, theme->muted);
        start_y = 160;
    }

    int count = windows ? window_count : app_count;
    int rows = menu_items(h);
    int pages = max_int(1, (count + rows - 1) / rows);
    page = min_int(page, pages - 1);
    if (!count)
        draw_text(15, start_y+29, w-30, windows ? "No open Linux windows" : "Install Linux apps from Terminal.",
                  &regular, theme->muted);

    for (int i = page * rows, row = 0; i < count && row < rows; ++i, ++row) {
        const char *title = windows ? clients[i].title : apps[i].name;
        button(MENU, 10, start_y + row*43, w-20, 38, windows ? WINDOWS : APP, title,
               windows ? PICK_WINDOW : PICK_APP, windows ? clients[i].win : (unsigned)i,
               windows && clients[i].win == active_client);
    }
    if (pages > 1) {
        char indicator[28];
        snprintf(indicator, sizeof(indicator), "%d / %d", page+1, pages);
        centered(50, h-15, w-100, indicator, &regular, theme->muted);
        if (page > 0) button(MENU, 12, h-41, 36, 31, PREVIOUS, NULL, PAGE_PREV, 0, false);
        if (page+1 < pages) button(MENU, w-48, h-41, 36, 31, NEXT, NULL, PAGE_NEXT, 0, false);
    } else if (*message) {
        draw_text(14, h-15, w-28, message, &regular, theme->muted);
    }
}

static void paint_divider(void) {
    struct surface *s = &surfaces[DIVIDER];
    rect(0, 0, s->w, s->h, theme->panel);
    if (s->w > s->h) round_rect(s->w/2-18, s->h/2-2, 36, 4, 2, theme->accent);
    else round_rect(s->w/2-2, s->h/2-18, 4, 36, 2, theme->accent);
}

static void update_theme(void) {
    bool light = theme_choice == 0 ? android_light : theme_choice == 1;
    theme = &themes[light];
    for (int i = 0; i < SURFACE_COUNT; ++i) surfaces[i].dirty = true;
}

static void save_preferences(void) {
    char temporary[PATH_MAX];
    if (!preferences_file[0] || snprintf(temporary, sizeof(temporary), "%s.tmp", preferences_file) >= (int)sizeof(temporary))
        return;
    FILE *file = fopen(temporary, "w");
    if (!file) return;
    fprintf(file, "%u %u %d\n", theme_choice, wallpaper_choice, taskbar_left);
    if (fclose(file) == 0) rename(temporary, preferences_file);
}

static void place_menu(void) {
    int pane_bottom = show_fullscreen ? view_h : view_h - LINX_PANEL_HEIGHT;
    int width = min_int(view_w-20, (menu_kind == LAUNCHER_MENU) ? 480 : 392);
    int available = max_int(180, pane_bottom - 20);
    int preferred_h = menu_kind == LAUNCHER_MENU ? 480 : menu_kind == WINDOWS_MENU ? 396 :
                      menu_kind == SETTINGS_MENU ? 322 : menu_kind == CONTEXT_MENU ? 280 :
                      menu_kind == TERMINAL_MENU ? 174 : 237;
    int height = min_int(available, preferred_h);
    bool anchored = menu_kind == CONTEXT_MENU || menu_kind == TASK_MENU;
    int x = anchored ? menu_anchor_x : taskbar_left && menu_kind == LAUNCHER_MENU ? 10 : (view_w-width)/2;
    int y = anchored ? menu_anchor_y : pane_bottom - height - 9;
    if (anchored && y + height > pane_bottom - 5) y -= height;
    place(MENU, max_int(5, min_int(x, view_w-width-5)), max_int(5, min_int(y, pane_bottom-height-5)),
          width, height, surfaces[MENU].visible);
}

void desktop_init(xcb_connection_t *conn, xcb_screen_t *display, const char *linx_home) {
    connection = conn;
    screen = display;
    snprintf(host_file, sizeof(host_file), "%s/tmp/linx_desktop_action", linx_home);
    snprintf(preferences_file, sizeof(preferences_file), "%s/linx_desktop.conf", linx_home);
    FILE *settings = fopen(preferences_file, "r");
    if (settings) {
        unsigned theme_value, wallpaper_value, alignment;
        if (fscanf(settings, "%u %u %u", &theme_value, &wallpaper_value, &alignment) == 3) {
            theme_choice = theme_value <= 2 ? theme_value : 0;
            wallpaper_choice = wallpaper_value <= 2 ? wallpaper_value : 0;
            taskbar_left = alignment == 1;
        }
        fclose(settings);
    }
    update_theme();
    gc = xcb_generate_id(connection);
    uint32_t style[] = {2, XCB_CAP_STYLE_ROUND, XCB_JOIN_STYLE_ROUND, 0};
    xcb_create_gc(connection, gc, screen->root,
                  XCB_GC_LINE_WIDTH | XCB_GC_CAP_STYLE | XCB_GC_JOIN_STYLE | XCB_GC_GRAPHICS_EXPOSURES, style);
    xcb_intern_atom_cookie_t cookie = xcb_intern_atom(connection, 0, 16, "_LINX_SHELL_ROLE");
    xcb_intern_atom_reply_t *role = xcb_intern_atom_reply(connection, cookie, NULL);
    const char *names[] = {"wallpaper", "panel", "shortcuts", "launcher", "divider"};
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
    if (window_count != count || active_client != active || show_split != split ||
        view_w != width || view_h != height || show_home != home || show_fullscreen != fullscreen) hover_surface = -1;
    view_w = width; view_h = height; clients = windows; window_count = count;
    active_client = active; show_home = home; show_split = split; show_fullscreen = fullscreen;
    place(WALLPAPER, 0, 0, width, height, true);
    place(PANEL, 0, height - LINX_PANEL_HEIGHT, width, LINX_PANEL_HEIGHT, !fullscreen);
    place(DESK_ICONS, 14, 14, 110, 252, home && !fullscreen && height >= 330);
    place_menu();
    int visible = 0;
    for (int i = 0; i < count; ++i) if (!windows[i].minimized) ++visible;
    if (!split || visible < 2 || home || fullscreen) place(DIVIDER, 0, 0, 0, 0, false);
    stack(WALLPAPER, home ? XCB_STACK_MODE_ABOVE : XCB_STACK_MODE_BELOW);
    stack(DESK_ICONS, XCB_STACK_MODE_ABOVE);
    stack(PANEL, XCB_STACK_MODE_ABOVE);
    stack(MENU, XCB_STACK_MODE_ABOVE);
    surfaces[PANEL].dirty = surfaces[MENU].dirty = true;
}

void desktop_divider(int x, int y, int width, int height) {
    place(DIVIDER, x, y, width, height, show_split && !show_home && !show_fullscreen);
    stack(DIVIDER, XCB_STACK_MODE_ABOVE);
    stack(MENU, XCB_STACK_MODE_ABOVE);
}

void desktop_set_theme(bool light) {
    if (light == android_light) return;
    android_light = light;
    if (theme_choice == 0) update_theme();
}

static void hide_menu(void) {
    place(MENU, 0, 0, 0, 0, false);
    hover_surface = -1;
    surfaces[PANEL].dirty = true;
}

static void show_menu(enum menu_type kind) {
    *message = 0;
    page = 0;
    if (kind == LAUNCHER_MENU) find_apps();
    menu_kind = kind;
    hover_surface = -1;
    if (!surfaces[MENU].visible)
        place(MENU, 0, 0, 1, 1, true);
    place_menu();
    stack(MENU, XCB_STACK_MODE_ABOVE);
    surfaces[PANEL].dirty = surfaces[MENU].dirty = true;
}

static void toggle_menu(enum menu_type kind) {
    if (surfaces[MENU].visible && menu_kind == kind) hide_menu();
    else show_menu(kind);
}

void desktop_menu(void) { toggle_menu(LAUNCHER_MENU); }
void desktop_settings(void) { toggle_menu(SETTINGS_MENU); }
bool desktop_close_menu(void) {
    if (!surfaces[MENU].visible) return false;
    hide_menu();
    return true;
}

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
    if (surfaces[MENU].visible) hide_menu();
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
    hide_menu();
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
        case SHOW_HOME: hide_menu(); input->action = DESKTOP_HOME; break;
        case TOGGLE_SPLIT: hide_menu(); input->action = DESKTOP_SPLIT; break;
        case SWAP_PANES: hide_menu(); input->action = DESKTOP_SWAP; break;
        case CLOSE_WINDOW: hide_menu(); input->action = DESKTOP_CLOSE; input->window = hit->value; break;
        case MINIMIZE_WINDOW: hide_menu(); input->action = DESKTOP_MINIMIZE; input->window = hit->value; break;
        case PICK_WINDOW:
        case TASK_WINDOW:
            hide_menu();
            input->action = hit->command == TASK_WINDOW && hit->value == active_client && !show_home
                          ? DESKTOP_MINIMIZE : DESKTOP_FOCUS;
            input->window = hit->value;
            break;
        case SPLIT_WINDOW:
            hide_menu(); input->action = DESKTOP_SPLIT_TARGET; input->window = hit->value; break;
        case SHOW_MENU: toggle_menu(LAUNCHER_MENU); break;
        case SHOW_WINDOWS: toggle_menu(WINDOWS_MENU); break;
        case SHOW_SETTINGS: toggle_menu(SETTINGS_MENU); break;
        case DISMISS_MENU: hide_menu(); break;
        case OPEN_TERMINAL:
            if (executable_in_path("xterm")) {
                struct app terminal = {"Linx Terminal", "linx-x11-terminal", ""};
                if (theme == &themes[1]) strcat(terminal.exec, " --light");
                launch_app(&terminal);
                hide_menu();
            } else {
                show_menu(TERMINAL_MENU);
            }
            break;
        case INSTALL_TERMINAL: hide_menu(); open_host("install_terminal"); break;
        case HOST_FILES: hide_menu(); open_host("files"); break;
        case HOST_SETTINGS: hide_menu(); open_host("settings"); break;
        case CYCLE_THEME:
            theme_choice = (theme_choice + 1) % 3;
            save_preferences();
            update_theme();
            break;
        case CYCLE_WALLPAPER:
            wallpaper_choice = (wallpaper_choice + 1) % 3;
            save_preferences();
            surfaces[WALLPAPER].dirty = surfaces[MENU].dirty = true;
            break;
        case TOGGLE_ALIGNMENT:
            taskbar_left = !taskbar_left;
            save_preferences();
            surfaces[PANEL].dirty = surfaces[MENU].dirty = true;
            break;
        case PAGE_PREV: if (page > 0) --page; surfaces[MENU].dirty = true; break;
        case PAGE_NEXT: ++page; surfaces[MENU].dirty = true; break;
        case TASK_PREV: if (task_scroll > 0) --task_scroll; surfaces[PANEL].dirty = true; break;
        case TASK_NEXT: if (task_scroll + 1 < window_count) ++task_scroll; surfaces[PANEL].dirty = true; break;
        case PICK_APP:
            if (hit->value == APP_LIMIT) {
                if (restore_browser(input)) break;
                show_menu(LAUNCHER_MENU);
                if (app_count && !strcmp(apps[0].name, "Firefox")) {
                    launch_app(&apps[0]);
                    hide_menu();
                } else {
                    snprintf(message, sizeof(message), "Install Firefox from Linx Settings");
                }
            } else if (hit->value < (unsigned)app_count) {
                if (!strcmp(filename(apps[hit->value].path), "xterm.desktop")) {
                    struct hit terminal = {.command = OPEN_TERMINAL};
                    run_hit(&terminal, input);
                    break;
                }
                if (!strcmp(apps[hit->value].exec, "/usr/bin/linx-firefox") && restore_browser(input)) break;
                launch_app(&apps[hit->value]);
                hide_menu();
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

    if (type == XCB_EXPOSE && id != WALLPAPER) surfaces[id].dirty = true;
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
    if (id == PANEL) {
        if (type == XCB_BUTTON_PRESS && (e->detail == 4 || e->detail == 6)) {
            if (task_scroll > 0) { --task_scroll; surfaces[PANEL].dirty = true; }
            return true;
        }
        if (type == XCB_BUTTON_PRESS && (e->detail == 5 || e->detail == 7)) {
            if (task_scroll + 1 < window_count) { ++task_scroll; surfaces[PANEL].dirty = true; }
            return true;
        }
        if (type == XCB_BUTTON_PRESS && e->detail == 1) {
            panel_dragging = true;
            panel_drag_moved = false;
            panel_drag_x = e->event_x;
        } else if (type == XCB_MOTION_NOTIFY && panel_dragging) {
            int dx = e->event_x - panel_drag_x;
            if (dx >= 42) {
                if (task_scroll > 0) { --task_scroll; surfaces[PANEL].dirty = true; }
                panel_drag_x = e->event_x;
                panel_drag_moved = true;
            } else if (dx <= -42) {
                if (task_scroll + 1 < window_count) { ++task_scroll; surfaces[PANEL].dirty = true; }
                panel_drag_x = e->event_x;
                panel_drag_moved = true;
            }
        } else if (type == XCB_BUTTON_RELEASE && e->detail == 1) {
            bool was_drag = panel_drag_moved;
            panel_dragging = false;
            panel_drag_moved = false;
            if (was_drag) return true;
        }
    }
    if (type == XCB_BUTTON_PRESS && id == MENU &&
        (menu_kind == LAUNCHER_MENU || menu_kind == WINDOWS_MENU) && (e->detail == 4 || e->detail == 5)) {
        page = max_int(0, page + (e->detail == 4 ? -1 : 1));
        surfaces[id].dirty = true;
    }
    if (type == XCB_BUTTON_RELEASE && e->detail == 1 && hit >= 0) run_hit(&hits[hit], input);
    if (type == XCB_BUTTON_RELEASE && e->detail == 3 &&
        (id == WALLPAPER || id == DESK_ICONS || id == PANEL)) {
        menu_anchor_x = e->root_x;
        menu_anchor_y = e->root_y;
        if (id == PANEL && hit >= 0 && hits[hit].command == TASK_WINDOW) {
            task_menu_client = hits[hit].value;
            show_menu(TASK_MENU);
        } else {
            show_menu(CONTEXT_MENU);
        }
    }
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
                case DESK_ICONS: paint_shortcuts(); break;
                case MENU: paint_menu(); break;
                case DIVIDER: paint_divider(); break;
            }
            surfaces[i].dirty = false;
        }
    }
    xcb_flush(connection);
}

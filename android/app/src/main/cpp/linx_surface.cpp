#include <jni.h>
#include "linx_cursor.h"
#include <algorithm>
#include <android/log.h>
#include <android/bitmap.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

#include <mutex>
#include <string>

#define LOG_TAG "LinxSurface"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct LinxInputPacket {
    uint32_t type;
    int32_t a;
    int32_t b;
    uint32_t flags;
};

struct MappedFb {
    std::string path;
    int fd = -1;
    uint8_t* ptr = nullptr;
    size_t size = 0;
    ino_t inode = 0;
    uint64_t lastHash = 0;
    void* lastSurfaceId = nullptr;
    uint32_t lastW = 0;
    uint32_t lastH = 0;

    void closeMapping() {
        if (ptr && ptr != MAP_FAILED) {
            munmap(ptr, size);
        }
        if (fd >= 0) {
            close(fd);
        }
        ptr = nullptr;
        fd = -1;
        size = 0;
        inode = 0;
        lastHash = 0;
        lastSurfaceId = nullptr;
        lastW = 0;
        lastH = 0;
        path.clear();
    }
};

std::mutex g_fbMutex;
MappedFb g_fb;
MappedFb g_cursor;
linx_cursor_frame g_cursorFrame{};
uint32_t g_lastPresentedCursor = 0;

std::mutex g_sockMutex;
int g_inSockFd = -1;

bool ensureMappedLocked(MappedFb& mapping, const std::string& path, size_t minimum) {
    struct stat st{};
    if (stat(path.c_str(), &st) != 0 || st.st_size < 0 || static_cast<size_t>(st.st_size) < minimum) {
        mapping.closeMapping();
        return false;
    }
    if (mapping.ptr && mapping.path == path && mapping.inode == st.st_ino &&
        mapping.size == static_cast<size_t>(st.st_size)) {
        return true;
    }

    mapping.closeMapping();
    int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) return false;

    void* mapped = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_SHARED, fd, 0);
    if (mapped == MAP_FAILED) {
        close(fd);
        return false;
    }

    mapping.path = path;
    mapping.fd = fd;
    mapping.ptr = static_cast<uint8_t*>(mapped);
    mapping.size = static_cast<size_t>(st.st_size);
    mapping.inode = st.st_ino;
    return true;
}

void refreshCursor(const std::string& path) {
    if (!ensureMappedLocked(g_cursor, path, sizeof(linx_cursor_frame))) {
        g_cursorFrame.sequence = 0;
        return;
    }
    const auto* shared = reinterpret_cast<const linx_cursor_frame*>(g_cursor.ptr);
    uint32_t sequence = __atomic_load_n(&shared->sequence, __ATOMIC_ACQUIRE);
    if (!sequence || (sequence & 1u) || (sequence == g_cursorFrame.sequence && g_cursor.lastHash == g_cursor.inode)) return;

    linx_cursor_frame candidate;
    memcpy(&candidate, shared, sizeof(candidate));
    __atomic_thread_fence(__ATOMIC_ACQUIRE);
    if (__atomic_load_n(&shared->sequence, __ATOMIC_RELAXED) == sequence) {
        g_cursorFrame = candidate;
        g_cursor.lastHash = g_cursor.inode;
    }
}

uint32_t cursorBlend(uint32_t background, uint32_t cursor) {
    const uint32_t alpha = cursor >> 24;
    if (alpha == 0) return background;
    const uint32_t inv = 255 - alpha;
    const uint32_t r = std::min(255u, ((cursor >> 16) & 255u) + (((background & 255u) * inv + 127) / 255));
    const uint32_t g = std::min(255u, ((cursor >> 8) & 255u) + ((((background >> 8) & 255u) * inv + 127) / 255));
    const uint32_t b = std::min(255u, (cursor & 255u) + ((((background >> 16) & 255u) * inv + 127) / 255));
    return 0xff000000u | (b << 16) | (g << 8) | r;
}

void compositeCursor(uint32_t* pixels, int stride, int width, int height, int sourceW, int sourceH) {
    const auto& cursor = g_cursorFrame;
    if (!cursor.sequence || cursor.width > LINX_CURSOR_LIMIT || cursor.height > LINX_CURSOR_LIMIT ||
        cursor.xhot > LINX_CURSOR_LIMIT || cursor.yhot > LINX_CURSOR_LIMIT) return;
    const int left = cursor.x - static_cast<int>(cursor.xhot);
    const int top = cursor.y - static_cast<int>(cursor.yhot);
    const int right = left + static_cast<int>(cursor.width);
    const int bottom = top + static_cast<int>(cursor.height);
    const int outLeft = std::max(0, left) * width / sourceW;
    const int outTop = std::max(0, top) * height / sourceH;
    const int outRight = std::min(width, (right * width + sourceW - 1) / sourceW);
    const int outBottom = std::min(height, (bottom * height + sourceH - 1) / sourceH);
    for (int y = outTop; y < outBottom; ++y) {
        const int sy = y * sourceH / height - top;
        if (sy < 0 || sy >= static_cast<int>(cursor.height)) continue;
        auto* row = pixels + static_cast<size_t>(y) * stride;
        const auto* sprite = cursor.argb + sy * cursor.width;
        for (int x = outLeft; x < outRight; ++x) {
            const int sx = x * sourceW / width - left;
            if (sx >= 0 && sx < static_cast<int>(cursor.width)) row[x] = cursorBlend(row[x], sprite[sx]);
        }
    }
}

inline uint32_t readBe32(const uint8_t* p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return ntohl(v);
}

std::string javaString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

struct XwdFrame {
    const uint8_t* pixels = nullptr;
    uint32_t width = 0, height = 0, bytesPerLine = 0, cropW = 0, cropH = 0;
};

XwdFrame readFrame(const std::string& path, jint cropW, jint cropH) {
    if (!ensureMappedLocked(g_fb, path, 100)) return {};
    const uint32_t headerSize = readBe32(g_fb.ptr);
    const uint32_t fileVersion = readBe32(g_fb.ptr + 4);
    const uint32_t width = readBe32(g_fb.ptr + 16);
    const uint32_t height = readBe32(g_fb.ptr + 20);
    const uint32_t line = readBe32(g_fb.ptr + 48);
    const uint32_t colors = readBe32(g_fb.ptr + 76);
    if (fileVersion != 7 || width == 0 || height == 0 || width > 4096 || height > 4096 || line < width * 4u)
        return {};
    const size_t offset = static_cast<size_t>(headerSize) + static_cast<size_t>(colors) * 12u;
    if (offset + static_cast<size_t>(line) * height > g_fb.size) return {};
    return {
        g_fb.ptr + offset, width, height, line,
        cropW > 0 ? std::min(width, static_cast<uint32_t>(cropW)) : width,
        cropH > 0 ? std::min(height, static_cast<uint32_t>(cropH)) : height
    };
}

uint64_t hashViewport(const uint8_t* base, uint32_t vpW, uint32_t vpH, uint32_t bytesPerLine) {
    uint64_t h = 14695981039346656037ULL ^ (static_cast<uint64_t>(vpW) << 32) ^ vpH;
    const size_t rowU64 = (static_cast<size_t>(vpW) * 4u) / 8u;
    for (uint32_t y = 0; y < vpH; y += 2) {
        const auto* row = reinterpret_cast<const uint64_t*>(base + static_cast<size_t>(y) * bytesPerLine);
        for (size_t x = 0; x < rowU64; x += 2) {
            h ^= row[x];
            h *= 1099511628211ULL;
        }
    }
    for (uint32_t y = 1; y < vpH; y += 7) {
        const auto* row = reinterpret_cast<const uint64_t*>(base + static_cast<size_t>(y) * bytesPerLine);
        for (size_t x = 1; x < rowU64; x += 5) {
            h ^= row[x];
            h *= 1099511628211ULL;
        }
    }
    return h | 1ULL;
}

inline void copyRowBgrxToRgba(const uint32_t* srcRow, uint32_t* dstRow, uint32_t count) {
    uint32_t x = 0;
#if defined(__aarch64__)
    const uint8_t* s8 = reinterpret_cast<const uint8_t*>(srcRow);
    uint8_t* d8 = reinterpret_cast<uint8_t*>(dstRow);
    const uint8x16_t alphaFF = vdupq_n_u8(0xFF);
    for (; x + 16 <= count; x += 16) {
        uint8x16x4_t bgrx = vld4q_u8(s8 + (x << 2));
        uint8x16x4_t rgba;
        rgba.val[0] = bgrx.val[2];
        rgba.val[1] = bgrx.val[1];
        rgba.val[2] = bgrx.val[0];
        rgba.val[3] = alphaFF;
        vst4q_u8(d8 + (x << 2), rgba);
    }
#endif
    for (; x < count; ++x) {
        uint32_t px = srcRow[x];
        uint32_t r = (px >> 16) & 0xFFu;
        uint32_t g = (px >> 8) & 0xFFu;
        uint32_t b = px & 0xFFu;
        dstRow[x] = 0xFF000000u | (b << 16) | (g << 8) | r;
    }
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_dev_linx_app_nativebridge_LinxSurfaceBridge_nativeBlitXwdToSurface(
    JNIEnv* env,
    jclass,
    jstring jFbPath,
    jstring jCursorPath,
    jobject jSurface,
    jint jCropW,
    jint jCropH) {
    if (!jFbPath || !jSurface) return 0;

    const std::string fbPath = javaString(env, jFbPath);
    const std::string cursorPath = javaString(env, jCursorPath);
    std::lock_guard<std::mutex> lock(g_fbMutex);
    const auto frame = readFrame(fbPath, jCropW, jCropH);
    if (!frame.pixels) return 0;

    ANativeWindow* window = ANativeWindow_fromSurface(env, jSurface);
    if (!window) return 0;
    refreshCursor(cursorPath);
    const auto* srcBase = frame.pixels;
    const uint32_t vpW = frame.cropW, vpH = frame.cropH, bytesPerLine = frame.bytesPerLine;
    const jint dimensions = static_cast<jint>((frame.width << 16) | frame.height);
    uint64_t frameHash = hashViewport(srcBase, vpW, vpH, bytesPerLine);
    if (frameHash == g_fb.lastHash && g_cursorFrame.sequence == g_lastPresentedCursor &&
        window == g_fb.lastSurfaceId &&
        vpW == g_fb.lastW &&
        vpH == g_fb.lastH) {
        ANativeWindow_release(window);
        return dimensions;
    }

    ANativeWindow_setBuffersGeometry(
        window,
        static_cast<int32_t>(vpW),
        static_cast<int32_t>(vpH),
        WINDOW_FORMAT_RGBA_8888);

    ANativeWindow_Buffer buffer{};
    if (ANativeWindow_lock(window, &buffer, nullptr) == 0) {
        auto* dstBase = static_cast<uint32_t*>(buffer.bits);
        uint32_t copyW = (static_cast<uint32_t>(buffer.width) < vpW) ? static_cast<uint32_t>(buffer.width) : vpW;
        uint32_t copyH = (static_cast<uint32_t>(buffer.height) < vpH) ? static_cast<uint32_t>(buffer.height) : vpH;

        for (uint32_t y = 0; y < copyH; ++y) {
            const auto* srcRow = reinterpret_cast<const uint32_t*>(srcBase + static_cast<size_t>(y) * bytesPerLine);
            uint32_t* dstRow = dstBase + static_cast<size_t>(y) * buffer.stride;
            copyRowBgrxToRgba(srcRow, dstRow, copyW);
        }
        compositeCursor(dstBase, buffer.stride, copyW, copyH, copyW, copyH);
        ANativeWindow_unlockAndPost(window);
        g_fb.lastHash = frameHash;
        g_fb.lastSurfaceId = window;
        g_fb.lastW = vpW;
        g_fb.lastH = vpH;
        g_lastPresentedCursor = g_cursorFrame.sequence;
    }

    ANativeWindow_release(window);
    return dimensions;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxSurfaceBridge_nativeCaptureDesktop(
    JNIEnv* env, jclass, jstring jFbPath, jstring jCursorPath, jint cropW, jint cropH, jobject bitmap) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || !info.width || !info.height ||
        info.width > 1280 || info.height > 1280 || info.stride < info.width * 4u) return JNI_FALSE;
    const auto fbPath = javaString(env, jFbPath);
    const auto cursorPath = javaString(env, jCursorPath);
    std::lock_guard<std::mutex> lock(g_fbMutex);
    const auto frame = readFrame(fbPath, cropW, cropH);
    if (!frame.pixels) return JNI_FALSE;
    refreshCursor(cursorPath);

    void* memory = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &memory) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    auto* pixels = static_cast<uint32_t*>(memory);
    const auto stride = info.stride / sizeof(uint32_t);
    for (uint32_t y = 0; y < info.height; ++y) {
        const auto* source = reinterpret_cast<const uint32_t*>(
            frame.pixels + (y * frame.cropH / info.height) * frame.bytesPerLine);
        auto* output = pixels + y * stride;
        if (frame.cropW == info.width) {
            copyRowBgrxToRgba(source, output, info.width);
            continue;
        }
        for (uint32_t x = 0; x < info.width; ++x) {
            const uint32_t pixel = source[x * frame.cropW / info.width];
            output[x] = 0xff000000u | ((pixel & 0xffu) << 16) | (pixel & 0xff00u) | ((pixel >> 16) & 0xffu);
        }
    }
    compositeCursor(pixels, stride, info.width, info.height, frame.cropW, frame.cropH);
    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxSurfaceBridge_nativeReleaseFb(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_fbMutex);
    g_fb.closeMapping();
    g_cursor.closeMapping();
    g_cursorFrame.sequence = 0;
    g_lastPresentedCursor = 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxSurfaceBridge_nativeSendInputPacket(
    JNIEnv* env,
    jclass,
    jstring jSockPath,
    jint type,
    jint a,
    jint b,
    jint flags) {
    if (!jSockPath) return JNI_FALSE;

    const char* cSock = env->GetStringUTFChars(jSockPath, nullptr);
    std::string sockPath = cSock ? cSock : "";
    if (cSock) env->ReleaseStringUTFChars(jSockPath, cSock);
    if (sockPath.empty() || sockPath.size() >= sizeof(sockaddr_un::sun_path)) {
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(g_sockMutex);
    if (g_inSockFd < 0) {
        g_inSockFd = socket(AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK, 0);
        if (g_inSockFd < 0) return JNI_FALSE;
    }

    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, sockPath.c_str(), sockPath.size() + 1);

    LinxInputPacket pkt{};
    pkt.type = static_cast<uint32_t>(type);
    pkt.a = static_cast<int32_t>(a);
    pkt.b = static_cast<int32_t>(b);
    pkt.flags = static_cast<uint32_t>(flags);

    ssize_t sent = sendto(
        g_inSockFd, &pkt, sizeof(pkt), MSG_DONTWAIT,
        reinterpret_cast<const sockaddr*>(&addr), sizeof(addr));
    return sent == static_cast<ssize_t>(sizeof(pkt)) ? JNI_TRUE : JNI_FALSE;
}

#include <jni.h>
#include <android/log.h>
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

std::mutex g_sockMutex;
int g_inSockFd = -1;

bool ensureMappedLocked(const std::string& path) {
    struct stat st{};
    if (stat(path.c_str(), &st) != 0 || st.st_size < 100) {
        g_fb.closeMapping();
        return false;
    }
    if (g_fb.ptr && g_fb.path == path && g_fb.inode == st.st_ino &&
        g_fb.size == static_cast<size_t>(st.st_size)) {
        return true;
    }

    g_fb.closeMapping();
    int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) return false;

    void* mapped = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_SHARED, fd, 0);
    if (mapped == MAP_FAILED) {
        close(fd);
        return false;
    }

    g_fb.path = path;
    g_fb.fd = fd;
    g_fb.ptr = static_cast<uint8_t*>(mapped);
    g_fb.size = static_cast<size_t>(st.st_size);
    g_fb.inode = st.st_ino;
    return true;
}

inline uint32_t readBe32(const uint8_t* p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return ntohl(v);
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
    jobject jSurface,
    jint jCropW,
    jint jCropH) {
    if (!jFbPath || !jSurface) return 0;

    const char* cPath = env->GetStringUTFChars(jFbPath, nullptr);
    std::string fbPath = cPath ? cPath : "";
    if (cPath) env->ReleaseStringUTFChars(jFbPath, cPath);

    std::lock_guard<std::mutex> lock(g_fbMutex);
    if (!ensureMappedLocked(fbPath)) {
        return 0;
    }

    if (g_fb.size < 100) return 0;
    uint32_t headerSize = readBe32(g_fb.ptr + 0);
    uint32_t fileVersion = readBe32(g_fb.ptr + 4);
    uint32_t fbW = readBe32(g_fb.ptr + 16);
    uint32_t fbH = readBe32(g_fb.ptr + 20);
    uint32_t bytesPerLine = readBe32(g_fb.ptr + 48);
    uint32_t ncolors = readBe32(g_fb.ptr + 76);

    if (fileVersion != 7 || fbW == 0 || fbH == 0 || fbW > 4096 || fbH > 4096) {
        return 0;
    }

    size_t pixelOffset = static_cast<size_t>(headerSize) + static_cast<size_t>(ncolors) * 12u;
    size_t needed = pixelOffset + static_cast<size_t>(bytesPerLine) * static_cast<size_t>(fbH);
    if (needed > g_fb.size) {
        return 0;
    }

    uint32_t vpW = (jCropW > 0 && static_cast<uint32_t>(jCropW) <= fbW) ? static_cast<uint32_t>(jCropW) : fbW;
    uint32_t vpH = (jCropH > 0 && static_cast<uint32_t>(jCropH) <= fbH) ? static_cast<uint32_t>(jCropH) : fbH;

    ANativeWindow* window = ANativeWindow_fromSurface(env, jSurface);
    if (!window) return 0;

    const uint8_t* srcBase = g_fb.ptr + pixelOffset;
    uint64_t frameHash = hashViewport(srcBase, vpW, vpH, bytesPerLine);
    if (frameHash == g_fb.lastHash &&
        window == g_fb.lastSurfaceId &&
        vpW == g_fb.lastW &&
        vpH == g_fb.lastH) {
        ANativeWindow_release(window);
        return static_cast<jint>(((fbW & 0xFFFFu) << 16) | (fbH & 0xFFFFu));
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
        ANativeWindow_unlockAndPost(window);
        g_fb.lastHash = frameHash;
        g_fb.lastSurfaceId = window;
        g_fb.lastW = vpW;
        g_fb.lastH = vpH;
    }

    ANativeWindow_release(window);
    return static_cast<jint>(((fbW & 0xFFFFu) << 16) | (fbH & 0xFFFFu));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxSurfaceBridge_nativeReleaseFb(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_fbMutex);
    g_fb.closeMapping();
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

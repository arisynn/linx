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

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_dev_linx_app_nativebridge_LinxSurfaceBridge_nativeBlitXwdToSurface(
    JNIEnv* env,
    jclass,
    jstring jFbPath,
    jobject jSurface) {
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
    uint32_t width = readBe32(g_fb.ptr + 16);
    uint32_t height = readBe32(g_fb.ptr + 20);
    uint32_t bytesPerLine = readBe32(g_fb.ptr + 48);
    uint32_t ncolors = readBe32(g_fb.ptr + 76);

    if (fileVersion != 7 || width == 0 || height == 0 || width > 4096 || height > 4096) {
        return 0;
    }

    // XWDColor struct is 12 bytes per palette entry on 32-bit/standard XWD header
    size_t pixelOffset = static_cast<size_t>(headerSize) + static_cast<size_t>(ncolors) * 12u;
    size_t needed = pixelOffset + static_cast<size_t>(bytesPerLine) * static_cast<size_t>(height);
    if (needed > g_fb.size) {
        return 0;
    }

    ANativeWindow* window = ANativeWindow_fromSurface(env, jSurface);
    if (!window) return 0;

    ANativeWindow_setBuffersGeometry(
        window,
        static_cast<int32_t>(width),
        static_cast<int32_t>(height),
        WINDOW_FORMAT_RGBA_8888);

    ANativeWindow_Buffer buffer{};
    if (ANativeWindow_lock(window, &buffer, nullptr) == 0) {
        const uint8_t* srcBase = g_fb.ptr + pixelOffset;
        auto* dstBase = static_cast<uint32_t*>(buffer.bits);
        uint32_t copyW = (static_cast<uint32_t>(buffer.width) < width) ? static_cast<uint32_t>(buffer.width) : width;
        uint32_t copyH = (static_cast<uint32_t>(buffer.height) < height) ? static_cast<uint32_t>(buffer.height) : height;

        for (uint32_t y = 0; y < copyH; ++y) {
            const auto* srcRow = reinterpret_cast<const uint32_t*>(srcBase + static_cast<size_t>(y) * bytesPerLine);
            uint32_t* dstRow = dstBase + static_cast<size_t>(y) * buffer.stride;
            for (uint32_t x = 0; x < copyW; ++x) {
                // Xvfb 24-bit XRGB (little-endian memory: B, G, R, X) -> Android RGBA_8888 (R, G, B, 0xFF)
                uint32_t px = srcRow[x];
                uint32_t r = (px >> 16) & 0xFFu;
                uint32_t g = (px >> 8) & 0xFFu;
                uint32_t b = px & 0xFFu;
                dstRow[x] = 0xFF000000u | (b << 16) | (g << 8) | r;
            }
        }
        ANativeWindow_unlockAndPost(window);
    }

    ANativeWindow_release(window);
    return static_cast<jint>(((width & 0xFFFFu) << 16) | (height & 0xFFFFu));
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

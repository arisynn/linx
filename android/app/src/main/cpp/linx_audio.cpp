#include <jni.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <atomic>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "LinxAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::atomic<bool> g_audioRunning{false};
std::thread g_audioThread;
int g_serverFd = -1;
std::string g_sockPath;

void playClientStream(int clientFd) {
    AAudioStreamBuilder* builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
        close(clientFd);
        return;
    }

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSampleRate(builder, 48000);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
#if __ANDROID_API__ >= 28
    AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MOVIE);
#endif
    AAudioStreamBuilder_setBufferCapacityInFrames(builder, 4800);

    AAudioStream* stream = nullptr;
    aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (res != AAUDIO_OK || !stream) {
        LOGE("AAudio openStream failed: %d", res);
        close(clientFd);
        return;
    }

    AAudioStream_requestStart(stream);
    LOGI("AAudio playback started (rate=%d ch=%d burst=%d)",
         AAudioStream_getSampleRate(stream),
         AAudioStream_getChannelCount(stream),
         AAudioStream_getFramesPerBurst(stream));
    constexpr size_t kFrameBytes = 4;  // 2ch * int16_t
    constexpr size_t kChunkBytes = 1024 * kFrameBytes;
    std::vector<uint8_t> buf(kChunkBytes + kFrameBytes);
    size_t carry = 0;

    while (g_audioRunning.load()) {
        ssize_t n = recv(clientFd, buf.data() + carry, kChunkBytes, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;

        size_t total = carry + static_cast<size_t>(n);
        size_t alignedBytes = total - (total % kFrameBytes);
        int32_t frames = static_cast<int32_t>(alignedBytes / kFrameBytes);
        if (frames > 0) {
            AAudioStream_write(stream, buf.data(), frames, 200000000LL);
        }
        carry = total - alignedBytes;
        if (carry > 0) {
            memmove(buf.data(), buf.data() + alignedBytes, carry);
        }
    }

    AAudioStream_requestStop(stream);
    AAudioStream_close(stream);
    close(clientFd);
}

void audioServerLoop(std::string sockPath) {
    unlink(sockPath.c_str());
    int sfd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (sfd < 0) {
        LOGE("socket failed: %s", strerror(errno));
        g_audioRunning.store(false);
        return;
    }

    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (sockPath.size() >= sizeof(addr.sun_path)) {
        close(sfd);
        g_audioRunning.store(false);
        return;
    }
    memcpy(addr.sun_path, sockPath.c_str(), sockPath.size() + 1);

    if (bind(sfd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 ||
        listen(sfd, 16) != 0) {
        LOGE("bind/listen failed: %s", strerror(errno));
        close(sfd);
        g_audioRunning.store(false);
        return;
    }

    g_serverFd = sfd;
    LOGI("AAudio multi-stream bridge ready on %s", sockPath.c_str());

    while (g_audioRunning.load()) {
        pollfd pfd{};
        pfd.fd = sfd;
        pfd.events = POLLIN;
        int r = poll(&pfd, 1, 250);
        if (r > 0 && (pfd.revents & POLLIN)) {
            int cfd = accept(sfd, nullptr, nullptr);
            if (cfd >= 0) {
                // Spawn concurrent AAudio worker so multiple Firefox tabs mix natively in Android AudioFlinger
                std::thread(playClientStream, cfd).detach();
            }
        }
    }

    close(sfd);
    g_serverFd = -1;
    unlink(sockPath.c_str());
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStartAudioServer(
    JNIEnv* env, jclass, jstring jSockPath) {
    if (g_audioRunning.load()) return JNI_TRUE;
    const char* cPath = jSockPath ? env->GetStringUTFChars(jSockPath, nullptr) : nullptr;
    if (!cPath) return JNI_FALSE;
    g_sockPath = cPath;
    env->ReleaseStringUTFChars(jSockPath, cPath);

    g_audioRunning.store(true);
    g_audioThread = std::thread(audioServerLoop, g_sockPath);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStopAudioServer(JNIEnv*, jclass) {
    if (!g_audioRunning.exchange(false)) return;
    if (g_audioThread.joinable()) {
        g_audioThread.join();
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeIsRunning(JNIEnv*, jclass) {
    return g_audioRunning.load() ? JNI_TRUE : JNI_FALSE;
}

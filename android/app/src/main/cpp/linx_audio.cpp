#include <jni.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <dlfcn.h>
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

// Runtime dlsym for API 28+ AAudio builder setters (keeps minSdk 26 compatibility while enabling full Android 9-16 routing)
using SetInt32Fn = void (*)(AAudioStreamBuilder*, int32_t);

void applyOutputAttributes(AAudioStreamBuilder* builder) {
    static auto setUsage = reinterpret_cast<SetInt32Fn>(
        dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setUsage"));
    static auto setContentType = reinterpret_cast<SetInt32Fn>(
        dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setContentType"));
    if (setUsage) setUsage(builder, 1);         // AAUDIO_USAGE_MEDIA
    if (setContentType) setContentType(builder, 3);  // AAUDIO_CONTENT_TYPE_MOVIE
}

void applyInputPreset(AAudioStreamBuilder* builder, int32_t preset) {
    static auto setPreset = reinterpret_cast<SetInt32Fn>(
        dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setInputPreset"));
    if (setPreset) setPreset(builder, preset);
}

std::atomic<bool> g_audioRunning{false};
std::thread g_audioThread;
std::string g_sockPath;

std::atomic<bool> g_micRunning{false};
std::thread g_micThread;
std::string g_micSockPath;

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
    applyOutputAttributes(builder);
    AAudioStreamBuilder_setBufferCapacityInFrames(builder, 4800);

    AAudioStream* stream = nullptr;
    aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (res != AAUDIO_OK || !stream) {
        LOGE("AAudio output openStream failed: %d", res);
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
            aaudio_result_t wr = AAudioStream_write(stream, buf.data(), frames, 200000000LL);
            if (wr < 0) {
                LOGE("AAudio write error: %d", wr);
                break;
            }
        }
        carry = total - alignedBytes;
        if (carry > 0) {
            memmove(buf.data(), buf.data() + alignedBytes, carry);
        }
    }

    AAudioStream_requestStop(stream);
    AAudioStream_close(stream);
    close(clientFd);
    LOGI("AAudio playback closed");
}

AAudioStream* openMicStreamWithPreset(int32_t preset) {
    AAudioStreamBuilder* builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
        return nullptr;
    }
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_INPUT);
    AAudioStreamBuilder_setSampleRate(builder, 48000);
    AAudioStreamBuilder_setChannelCount(builder, 1);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    applyInputPreset(builder, preset);
    AAudioStreamBuilder_setBufferCapacityInFrames(builder, 4800);

    AAudioStream* stream = nullptr;
    aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (res != AAUDIO_OK || !stream) {
        LOGE("AAudio mic openStream(preset=%d) failed: %d", preset, res);
        return nullptr;
    }
    return stream;
}

void captureClientStream(int clientFd) {
    // Prefer VOICE_COMMUNICATION (7) for built-in hardware AEC/NS; fallback to VOICE_RECOGNITION (6) -> GENERIC (1)
    AAudioStream* stream = openMicStreamWithPreset(7);
    if (!stream) stream = openMicStreamWithPreset(6);
    if (!stream) stream = openMicStreamWithPreset(1);
    if (!stream) {
        LOGE("AAudio microphone unavailable (grant RECORD_AUDIO permission in Linx Settings)");
        close(clientFd);
        return;
    }

    aaudio_result_t startRes = AAudioStream_requestStart(stream);
    if (startRes != AAUDIO_OK) {
        LOGE("AAudio mic requestStart failed: %d", startRes);
        AAudioStream_close(stream);
        close(clientFd);
        return;
    }

    const int32_t actualRate = AAudioStream_getSampleRate(stream);
    const int32_t actualCh = AAudioStream_getChannelCount(stream);
    LOGI("AAudio microphone capture started (rate=%d ch=%d burst=%d)",
         actualRate, actualCh, AAudioStream_getFramesPerBurst(stream));

    constexpr int32_t kReadFrames = 480;  // 10ms @ 48kHz
    std::vector<int16_t> inBuf(static_cast<size_t>(kReadFrames * (actualCh > 0 ? actualCh : 1)));
    std::vector<int16_t> monoBuf(kReadFrames);

    while (g_micRunning.load()) {
        // Detect client disconnect immediately without stalling mic hardware
        pollfd cpfd{};
        cpfd.fd = clientFd;
        cpfd.events = POLLHUP | POLLERR;
        if (poll(&cpfd, 1, 0) > 0 && (cpfd.revents & (POLLHUP | POLLERR | POLLNVAL))) {
            break;
        }

        aaudio_result_t rd = AAudioStream_read(stream, inBuf.data(), kReadFrames, 200000000LL);
        if (rd < 0) {
            LOGE("AAudio mic read error: %d", rd);
            break;
        }
        if (rd == 0) continue;

        const int16_t* sendPtr = inBuf.data();
        size_t sendBytes = static_cast<size_t>(rd) * sizeof(int16_t);
        if (actualCh > 1) {
            for (int32_t i = 0; i < rd; ++i) {
                monoBuf[static_cast<size_t>(i)] = inBuf[static_cast<size_t>(i) * static_cast<size_t>(actualCh)];
            }
            sendPtr = monoBuf.data();
        }

        const uint8_t* raw = reinterpret_cast<const uint8_t*>(sendPtr);
        size_t sent = 0;
        bool broken = false;
        while (sent < sendBytes) {
            ssize_t n = send(clientFd, raw + sent, sendBytes - sent, MSG_NOSIGNAL);
            if (n < 0) {
                if (errno == EINTR) continue;
                broken = true;
                break;
            }
            if (n == 0) {
                broken = true;
                break;
            }
            sent += static_cast<size_t>(n);
        }
        if (broken) break;
    }

    AAudioStream_requestStop(stream);
    AAudioStream_close(stream);
    close(clientFd);
    LOGI("AAudio microphone capture stopped");
}

void unixAcceptLoop(std::string sockPath, std::atomic<bool>& runningFlag,
                    void (*handler)(int), const char* label) {
    unlink(sockPath.c_str());
    int sfd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (sfd < 0) {
        LOGE("%s socket failed: %s", label, strerror(errno));
        runningFlag.store(false);
        return;
    }

    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (sockPath.size() >= sizeof(addr.sun_path)) {
        close(sfd);
        runningFlag.store(false);
        return;
    }
    memcpy(addr.sun_path, sockPath.c_str(), sockPath.size() + 1);

    if (bind(sfd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 ||
        listen(sfd, 16) != 0) {
        LOGE("%s bind/listen failed: %s", label, strerror(errno));
        close(sfd);
        runningFlag.store(false);
        return;
    }

    LOGI("%s bridge ready on %s", label, sockPath.c_str());

    while (runningFlag.load()) {
        pollfd pfd{};
        pfd.fd = sfd;
        pfd.events = POLLIN;
        int r = poll(&pfd, 1, 250);
        if (r > 0 && (pfd.revents & POLLIN)) {
            int cfd = accept(sfd, nullptr, nullptr);
            if (cfd >= 0) {
                std::thread(handler, cfd).detach();
            }
        }
    }

    close(sfd);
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
    g_audioThread = std::thread(unixAcceptLoop, g_sockPath, std::ref(g_audioRunning),
                                playClientStream, "AAudio-Playback");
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

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStartMicServer(
    JNIEnv* env, jclass, jstring jSockPath) {
    if (g_micRunning.load()) return JNI_TRUE;
    const char* cPath = jSockPath ? env->GetStringUTFChars(jSockPath, nullptr) : nullptr;
    if (!cPath) return JNI_FALSE;
    g_micSockPath = cPath;
    env->ReleaseStringUTFChars(jSockPath, cPath);

    g_micRunning.store(true);
    g_micThread = std::thread(unixAcceptLoop, g_micSockPath, std::ref(g_micRunning),
                              captureClientStream, "AAudio-Mic");
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStopMicServer(JNIEnv*, jclass) {
    if (!g_micRunning.exchange(false)) return;
    if (g_micThread.joinable()) {
        g_micThread.join();
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeIsMicRunning(JNIEnv*, jclass) {
    return g_micRunning.load() ? JNI_TRUE : JNI_FALSE;
}

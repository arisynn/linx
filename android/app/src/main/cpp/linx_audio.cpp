#include <jni.h>
#include "linx_mic_session.h"
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <array>
#include <atomic>
#include <mutex>
#include <set>
#include <string>
#include <thread>

#define LOG_TAG "LinxAudio"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int32_t kSampleRate = 48000;
constexpr int64_t kAudioTimeoutNs = 200000000;
using SetInt32Fn = void (*)(AAudioStreamBuilder*, int32_t);

void applyOutputAttributes(AAudioStreamBuilder* builder) {
    static const auto setUsage = reinterpret_cast<SetInt32Fn>(
        dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setUsage"));
    static const auto setContentType = reinterpret_cast<SetInt32Fn>(
        dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setContentType"));
    if (setUsage) setUsage(builder, AAUDIO_USAGE_MEDIA);
    if (setContentType) setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
}

void applyInputPreset(AAudioStreamBuilder* builder, int32_t preset) {
    static const auto setPreset = reinterpret_cast<SetInt32Fn>(
        dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setInputPreset"));
    if (setPreset) setPreset(builder, preset);
}

AAudioStream* openStream(aaudio_direction_t direction, int32_t channels,
                         aaudio_performance_mode_t performance, int32_t inputPreset) {
    AAudioStreamBuilder* builder = nullptr;
    aaudio_result_t status = AAudio_createStreamBuilder(&builder);
    if (status != AAUDIO_OK || !builder) return nullptr;

    AAudioStreamBuilder_setDirection(builder, direction);
    AAudioStreamBuilder_setSampleRate(builder, kSampleRate);
    AAudioStreamBuilder_setChannelCount(builder, channels);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setPerformanceMode(builder, performance);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setBufferCapacityInFrames(builder, kSampleRate / 10);

    if (direction == AAUDIO_DIRECTION_OUTPUT) applyOutputAttributes(builder);
    else applyInputPreset(builder, inputPreset);

    AAudioStream* stream = nullptr;
    status = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (status != AAUDIO_OK || !stream) {
        LOGE("AAudio open failed (direction=%d, preset=%d): %d", direction, inputPreset, status);
        return nullptr;
    }
    if (AAudioStream_getSampleRate(stream) != kSampleRate ||
        AAudioStream_getChannelCount(stream) != channels ||
        AAudioStream_getFormat(stream) != AAUDIO_FORMAT_PCM_I16) {
        LOGE("AAudio negotiated incompatible format (direction=%d)", direction);
        AAudioStream_close(stream);
        return nullptr;
    }
    status = AAudioStream_requestStart(stream);
    if (status != AAUDIO_OK) {
        LOGE("AAudio start failed (direction=%d): %d", direction, status);
        AAudioStream_close(stream);
        return nullptr;
    }
    return stream;
}

void playClientStream(int fd) {
    AAudioStream* stream = openStream(AAUDIO_DIRECTION_OUTPUT, 2, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0);
    if (!stream) stream = openStream(AAUDIO_DIRECTION_OUTPUT, 2, AAUDIO_PERFORMANCE_MODE_NONE, 0);
    if (!stream) return;

    constexpr size_t kFrameBytes = 2 * sizeof(int16_t);
    std::array<int16_t, 2048 + 2> samples;
    auto* bytes = reinterpret_cast<uint8_t*>(samples.data());
    size_t carry = 0;
    bool failed = false;
    while (!failed) {
        ssize_t n = recv(fd, bytes + carry, sizeof(samples) - kFrameBytes, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;

        size_t total = carry + static_cast<size_t>(n);
        int32_t frames = static_cast<int32_t>(total / kFrameBytes);
        int32_t written = 0;
        while (written < frames) {
            aaudio_result_t result = AAudioStream_write(
                stream, samples.data() + 2 * written, frames - written, kAudioTimeoutNs);
            if (result <= 0) {
                LOGE("AAudio write stalled or failed: %d", result);
                failed = true;
                break;
            }
            written += result;
        }
        carry = total % kFrameBytes;
        if (carry) memmove(bytes, bytes + total - carry, carry);
    }
    AAudioStream_requestStop(stream);
    aaudio_stream_state_t state = AAUDIO_STREAM_STATE_UNKNOWN;
    AAudioStream_waitForStateChange(stream, AAUDIO_STREAM_STATE_STOPPING, &state, kAudioTimeoutNs);
    AAudioStream_close(stream);
}

std::atomic<unsigned int> activeMicrophones{0};

class MicrophoneCapture {
public:
    bool start() {
        stream_ = openStream(AAUDIO_DIRECTION_INPUT, 1, AAUDIO_PERFORMANCE_MODE_NONE,
                             AAUDIO_INPUT_PRESET_GENERIC);
        if (!stream_) stream_ = openStream(AAUDIO_DIRECTION_INPUT, 1, AAUDIO_PERFORMANCE_MODE_NONE,
                                           AAUDIO_INPUT_PRESET_VOICE_RECOGNITION);
        if (!stream_) return false;
        ++activeMicrophones;
        return true;
    }

    bool read(int16_t* samples, unsigned int frames) {
        for (unsigned int offset = 0; offset < frames;) {
            auto received = AAudioStream_read(stream_, samples + offset, frames - offset, kAudioTimeoutNs);
            if (received <= 0) {
                LOGE("AAudio microphone read stalled or failed: %d", received);
                return false;
            }
            offset += static_cast<unsigned int>(received);
        }
        return true;
    }

    void stop() {
        AAudioStream_requestStop(stream_);
        AAudioStream_close(stream_);
        stream_ = nullptr;
        --activeMicrophones;
    }

private:
    AAudioStream* stream_ = nullptr;
};

void captureClientStream(int fd) {
    MicrophoneCapture capture;
    linx::serveMicrophone(fd, capture, 750);
}

class AudioServer {
public:
    AudioServer(void (*handler)(int), const char* label)
        : handler_(handler), label_(label) {}

    bool start(const std::string& path) {
        std::lock_guard<std::mutex> lock(lifecycle_);
        if (running_.load() && path == path_) return true;
        stopLocked();

        sockaddr_un addr{};
        if (path.empty() || path.size() >= sizeof(addr.sun_path)) return false;
        addr.sun_family = AF_UNIX;
        memcpy(addr.sun_path, path.c_str(), path.size() + 1);
        const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
        if (fd < 0) {
            LOGE("%s socket failed: %s", label_, strerror(errno));
            return false;
        }
        unlink(path.c_str());
        if (bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
            LOGE("%s bind failed: %s", label_, strerror(errno));
            close(fd);
            return false;
        }
        if (chmod(path.c_str(), S_IRUSR | S_IWUSR) != 0 || listen(fd, 16) != 0) {
            LOGE("%s could not make listener ready: %s", label_, strerror(errno));
            close(fd);
            unlink(path.c_str());
            return false;
        }

        listener_ = fd;
        path_ = path;
        running_.store(true);
        worker_ = std::thread(&AudioServer::acceptClients, this);
        return true;
    }

    void stop() {
        std::lock_guard<std::mutex> lock(lifecycle_);
        stopLocked();
    }

private:
    void stopLocked() {
        running_.store(false);
        if (listener_ >= 0) shutdown(listener_, SHUT_RDWR);
        if (worker_.joinable()) worker_.join();
        if (listener_ >= 0) {
            close(listener_);
            listener_ = -1;
            unlink(path_.c_str());
        }
        std::lock_guard<std::mutex> lock(clientsLock_);
        for (int fd : clients_) shutdown(fd, SHUT_RDWR);
    }

    void acceptClients() {
        while (running_.load()) {
            pollfd listener{listener_, POLLIN, 0};
            int result = poll(&listener, 1, 100);
            if (result < 0 && errno == EINTR) continue;
            if (result < 0 || (listener.revents & (POLLERR | POLLHUP | POLLNVAL))) break;
            if (!(listener.revents & POLLIN)) continue;
            const int client = accept4(listener_, nullptr, nullptr, SOCK_CLOEXEC);
            if (client < 0) continue;

            std::lock_guard<std::mutex> lock(clientsLock_);
            if (clients_.size() >= 16) {
                close(client);
                continue;
            }
            clients_.insert(client);
            std::thread([this, client] {
                handler_(client);
                std::lock_guard<std::mutex> clientLock(clientsLock_);
                clients_.erase(client);
                close(client);
            }).detach();
        }
        running_.store(false);
    }

    void (*handler_)(int);
    const char* label_;
    std::mutex lifecycle_;
    std::mutex clientsLock_;
    std::set<int> clients_;
    std::string path_;
    std::thread worker_;
    std::atomic<bool> running_{false};
    int listener_ = -1;
};

// JNI workers belong to the Android process and are explicitly stopped by the session service.
AudioServer& speaker() {
    static auto* server = new AudioServer(playClientStream, "Speaker");
    return *server;
}

AudioServer& microphone() {
    static auto* server = new AudioServer(captureClientStream, "Microphone");
    return *server;
}

jboolean startServer(AudioServer& server, JNIEnv* env, jstring path) {
    if (!path) return JNI_FALSE;
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (!chars) return JNI_FALSE;
    std::string socketPath(chars);
    env->ReleaseStringUTFChars(path, chars);
    return server.start(socketPath) ? JNI_TRUE : JNI_FALSE;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStartAudioServer(
    JNIEnv* env, jclass, jstring path) {
    return startServer(speaker(), env, path);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStopAudioServer(JNIEnv*, jclass) {
    speaker().stop();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStartMicServer(
    JNIEnv* env, jclass, jstring path) {
    return startServer(microphone(), env, path);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStopMicServer(JNIEnv*, jclass) {
    microphone().stop();
}


extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeIsMicrophoneRecording(JNIEnv*, jclass) {
    return activeMicrophones.load() ? JNI_TRUE : JNI_FALSE;
}

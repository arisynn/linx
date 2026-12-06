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

#include <algorithm>
#include <array>
#include <atomic>
#include <cctype>
#include <cstdio>
#include <map>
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

class LoopbackMixer {
public:
    static constexpr size_t kRingFrames = 8192;          // ~170 ms at 48 kHz
    static constexpr uint64_t kMaxLeadFrames = 4800;     // 100 ms drift clamp
    static constexpr uint64_t kTargetLeadFrames = 1920;  // 40 ms jitter cushion

    struct Producer {
        uint64_t id = 0;
        uint64_t writeCursor = 0;
        std::array<int16_t, kRingFrames * 2> ring{};
    };

    uint64_t registerProducer() {
        std::lock_guard<std::mutex> lock(mutex_);
        const uint64_t id = ++nextId_;
        producers_.emplace(id, Producer{id, 0, {}});
        return id;
    }

    void unregisterProducer(uint64_t id) {
        std::lock_guard<std::mutex> lock(mutex_);
        producers_.erase(id);
    }

    void push(uint64_t id, const int16_t* stereoSamples, uint32_t frames) {
        if (frames == 0 || activeConsumers_.load(std::memory_order_relaxed) == 0) {
            return;
        }
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = producers_.find(id);
        if (it == producers_.end()) return;
        auto& p = it->second;
        for (uint32_t i = 0; i < frames; ++i) {
            const size_t slot = static_cast<size_t>(p.writeCursor % kRingFrames) * 2;
            p.ring[slot] = stereoSamples[i * 2];
            p.ring[slot + 1] = stereoSamples[i * 2 + 1];
            ++p.writeCursor;
        }
    }

    void addConsumer() {
        activeConsumers_.fetch_add(1, std::memory_order_relaxed);
    }

    void removeConsumer() {
        activeConsumers_.fetch_sub(1, std::memory_order_relaxed);
    }

    void read(std::map<uint64_t, uint64_t>& cursors, int16_t* stereoOut, unsigned int frames) {
        std::array<int32_t, LINX_MIC_MAX_FRAMES * 2> acc{};
        {
            std::lock_guard<std::mutex> lock(mutex_);
            for (auto it = cursors.begin(); it != cursors.end();) {
                if (producers_.find(it->first) == producers_.end()) {
                    it = cursors.erase(it);
                } else {
                    ++it;
                }
            }
            for (const auto& [id, p] : producers_) {
                auto cit = cursors.find(id);
                if (cit == cursors.end()) {
                    const uint64_t startCursor =
                        (p.writeCursor > kTargetLeadFrames) ? (p.writeCursor - kTargetLeadFrames) : 0;
                    cit = cursors.emplace(id, startCursor).first;
                }
                uint64_t& rcur = cit->second;
                uint64_t avail = (p.writeCursor > rcur) ? (p.writeCursor - rcur) : 0;
                if (avail > kMaxLeadFrames) {
                    rcur = p.writeCursor - kTargetLeadFrames;
                    avail = kTargetLeadFrames;
                }
                const uint32_t take = static_cast<uint32_t>(std::min<uint64_t>(avail, frames));
                for (uint32_t i = 0; i < take; ++i) {
                    const size_t slot = static_cast<size_t>(rcur % kRingFrames) * 2;
                    acc[i * 2] += p.ring[slot];
                    acc[i * 2 + 1] += p.ring[slot + 1];
                    ++rcur;
                }
            }
        }
        for (unsigned int i = 0; i < frames * 2; ++i) {
            int32_t v = acc[i];
            if (v > 32767) v = 32767;
            else if (v < -32768) v = -32768;
            stereoOut[i] = static_cast<int16_t>(v);
        }
    }

private:
    std::mutex mutex_;
    std::map<uint64_t, Producer> producers_;
    uint64_t nextId_ = 0;
    std::atomic<unsigned int> activeConsumers_{0};
};

LoopbackMixer& loopbackMixer() {
    static auto* mixer = new LoopbackMixer();
    return *mixer;
}

bool containsCaseInsensitive(const char* haystack, size_t len, const char* needle) {
    const size_t nlen = strlen(needle);
    if (nlen == 0 || len < nlen) return false;
    for (size_t i = 0; i + nlen <= len; ++i) {
        size_t j = 0;
        while (j < nlen &&
               std::tolower(static_cast<unsigned char>(haystack[i + j])) ==
                   std::tolower(static_cast<unsigned char>(needle[j]))) {
            ++j;
        }
        if (j == nlen) return true;
    }
    return false;
}

bool procFileMatches(pid_t pid, const char* suffix, const char* needle) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/%s", static_cast<int>(pid), suffix);
    FILE* f = fopen(path, "rb");
    if (!f) return false;
    char buf[256];
    const size_t n = fread(buf, 1, sizeof(buf) - 1, f);
    fclose(f);
    buf[n] = '\0';
    for (size_t i = 0; i < n; ++i) {
        if (buf[i] == '\0') buf[i] = ' ';
    }
    return containsCaseInsensitive(buf, n, needle);
}

// Exclude Telegram Desktop's own voice-chat playback from the loopback monitor
// so remote participants do not hear their own voices echoed back.
bool isTelegramPeer(int fd) {
    ucred cred{};
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0 || cred.pid <= 0) {
        return false;
    }
    return procFileMatches(cred.pid, "cmdline", "telegram") ||
           procFileMatches(cred.pid, "comm", "telegram");
}

void playClientStream(int fd) {
    AAudioStream* stream = openStream(AAUDIO_DIRECTION_OUTPUT, 2, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, 0);
    if (!stream) stream = openStream(AAUDIO_DIRECTION_OUTPUT, 2, AAUDIO_PERFORMANCE_MODE_NONE, 0);
    if (!stream) return;

    const bool feedLoopback = !isTelegramPeer(fd);
    const uint64_t producerId = feedLoopback ? loopbackMixer().registerProducer() : 0;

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
        if (feedLoopback && frames > 0) {
            loopbackMixer().push(producerId, samples.data(), static_cast<uint32_t>(frames));
        }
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
    if (feedLoopback) loopbackMixer().unregisterProducer(producerId);
    AAudioStream_requestStop(stream);
    aaudio_stream_state_t state = AAUDIO_STREAM_STATE_UNKNOWN;
    AAudioStream_waitForStateChange(stream, AAUDIO_STREAM_STATE_STOPPING, &state, kAudioTimeoutNs);
    AAudioStream_close(stream);
}

std::atomic<unsigned int> activeMicrophones{0};
constexpr int kMicPhone = 0;
constexpr int kMicSystemOnly = 1;
constexpr int kMicMixed = 2;
std::atomic<int> micInputMode{kMicPhone};

int64_t nowMonotonicMs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000LL + static_cast<int64_t>(ts.tv_nsec) / 1000000LL;
}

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
    const timeval timeout{0, 500000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));

    MicrophoneCapture capture;
    bool micActive = false;
    bool lbActive = false;
    int64_t nextMicRetryMs = 0;
    std::map<uint64_t, uint64_t> lbCursors;
    std::array<int16_t, LINX_MIC_MAX_FRAMES> micSamples{};
    std::array<int16_t, LINX_MIC_MAX_FRAMES * 2> stereoSamples{};
    std::array<int16_t, LINX_MIC_MAX_FRAMES> outSamples{};

    auto stopMic = [&] {
        if (micActive) {
            capture.stop();
            micActive = false;
        }
    };
    auto ensureMic = [&]() -> bool {
        if (micActive) return true;
        const int64_t now = nowMonotonicMs();
        if (now < nextMicRetryMs) return false;
        if (!capture.start()) {
            nextMicRetryMs = now + 1000;
            return false;
        }
        micActive = true;
        return true;
    };
    auto stopLoopback = [&] {
        if (lbActive) {
            loopbackMixer().removeConsumer();
            lbCursors.clear();
            lbActive = false;
        }
    };
    auto ensureLoopback = [&] {
        if (!lbActive) {
            loopbackMixer().addConsumer();
            lbActive = true;
        }
    };

    for (;;) {
        pollfd client{fd, POLLIN, 0};
        int ready;
        do {
            ready = poll(&client, 1, micActive ? 750 : -1);
        } while (ready < 0 && errno == EINTR);
        if (ready == 0) {
            stopMic();
            continue;
        }
        if (ready < 0 || !(client.revents & POLLIN)) break;

        uint8_t request[2];
        ssize_t bytes;
        do {
            bytes = recv(fd, request, sizeof(request), MSG_WAITALL);
        } while (bytes < 0 && errno == EINTR);
        if (bytes != sizeof(request)) break;

        const unsigned int frames = linx_mic_frame_count(request);
        if (frames == 0 || frames > LINX_MIC_MAX_FRAMES) break;

        const int mode = micInputMode.load(std::memory_order_relaxed);
        if (mode == kMicSystemOnly) {
            stopMic();
            ensureLoopback();
            loopbackMixer().read(lbCursors, stereoSamples.data(), frames);
            for (unsigned int i = 0; i < frames; ++i) {
                const int32_t mix = static_cast<int32_t>(stereoSamples[i * 2]) +
                                    static_cast<int32_t>(stereoSamples[i * 2 + 1]);
                outSamples[i] = static_cast<int16_t>(mix / 2);
            }
        } else if (mode == kMicMixed) {
            ensureLoopback();
            loopbackMixer().read(lbCursors, stereoSamples.data(), frames);
            const bool haveMic = ensureMic() && capture.read(micSamples.data(), frames);
            if (!haveMic) stopMic();
            for (unsigned int i = 0; i < frames; ++i) {
                int32_t v = (static_cast<int32_t>(stereoSamples[i * 2]) +
                             static_cast<int32_t>(stereoSamples[i * 2 + 1])) / 2;
                if (haveMic) v += static_cast<int32_t>(micSamples[i]);
                if (v > 32767) v = 32767;
                else if (v < -32768) v = -32768;
                outSamples[i] = static_cast<int16_t>(v);
            }
        } else {
            stopLoopback();
            if (!(ensureMic() && capture.read(outSamples.data(), frames))) {
                stopMic();
                memset(outSamples.data(), 0, frames * sizeof(int16_t));
            }
        }

        if (!linx::writePcm(fd, outSamples.data(), frames)) break;
    }

    stopMic();
    stopLoopback();
}

void captureLoopbackStream(int fd) {
    const timeval timeout{0, 500000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    std::array<int16_t, LINX_MIC_MAX_FRAMES * 2> samples;
    std::map<uint64_t, uint64_t> cursors;
    loopbackMixer().addConsumer();

    for (;;) {
        pollfd client{fd, POLLIN, 0};
        int ready;
        do {
            ready = poll(&client, 1, -1);
        } while (ready < 0 && errno == EINTR);
        if (ready <= 0 || !(client.revents & POLLIN)) break;

        uint8_t request[2];
        ssize_t bytes;
        do {
            bytes = recv(fd, request, sizeof(request), MSG_WAITALL);
        } while (bytes < 0 && errno == EINTR);
        if (bytes != sizeof(request)) break;

        const unsigned int frames = linx_mic_frame_count(request);
        if (frames == 0 || frames > LINX_MIC_MAX_FRAMES) break;

        loopbackMixer().read(cursors, samples.data(), frames);
        if (!linx::writePcm(fd, samples.data(), frames * 2)) break;
    }

    loopbackMixer().removeConsumer();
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

AudioServer& loopback() {
    static auto* server = new AudioServer(captureLoopbackStream, "Loopback");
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
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStartLoopbackServer(
    JNIEnv* env, jclass, jstring path) {
    return startServer(loopback(), env, path);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeStopLoopbackServer(JNIEnv*, jclass) {
    loopback().stop();
}


extern "C" JNIEXPORT jboolean JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeIsMicrophoneRecording(JNIEnv*, jclass) {
    return activeMicrophones.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeSetMicInputMode(JNIEnv*, jclass, jint mode) {
    const int clamped = (mode == kMicSystemOnly || mode == kMicMixed) ? mode : kMicPhone;
    micInputMode.store(clamped, std::memory_order_relaxed);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_linx_app_nativebridge_LinxAudioBridge_nativeGetMicInputMode(JNIEnv*, jclass) {
    return micInputMode.load(std::memory_order_relaxed);
}

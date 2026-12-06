#ifndef LINX_MIC_SESSION_H
#define LINX_MIC_SESSION_H

#include <array>
#include <cerrno>
#include <poll.h>
#include <sys/socket.h>
#include <sys/time.h>
#include "linx_audio_protocol.h"

namespace linx {

inline bool writePcm(int fd, const int16_t* samples, unsigned int frames) {
    const auto* data = reinterpret_cast<const uint8_t*>(samples);
    size_t remaining = frames * sizeof(*samples);
    while (remaining) {
        ssize_t sent = send(fd, data, remaining, MSG_NOSIGNAL);
        if (sent < 0 && errno == EINTR) continue;
        if (sent <= 0) return false;
        data += sent;
        remaining -= static_cast<size_t>(sent);
    }
    return true;
}

template <typename Capture>
void serveMicrophone(int fd, Capture& capture, int idleMs) {
    const timeval timeout{0, 250000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    std::array<int16_t, LINX_MIC_MAX_FRAMES> samples;
    bool active = false;

    for (;;) {
        pollfd client{fd, POLLIN, 0};
        int ready;
        do {
            ready = poll(&client, 1, active ? idleMs : -1);
        } while (ready < 0 && errno == EINTR);
        if (ready == 0) {
            capture.stop();
            active = false;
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
        if (frames == 0 || frames > samples.size()) break;
        if (!active) {
            if (!capture.start()) break;
            active = true;
        }
        if (!capture.read(samples.data(), frames) || !writePcm(fd, samples.data(), frames)) break;
    }
    if (active) capture.stop();
}

}  // namespace linx

#endif

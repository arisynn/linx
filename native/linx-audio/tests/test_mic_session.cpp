#include "linx_mic_session.h"

#include <atomic>
#include <cassert>
#include <chrono>
#include <thread>
#include <unistd.h>

using namespace std::chrono_literals;

struct FakeCapture {
    std::atomic<int> starts = 0;
    std::atomic<int> stops = 0;

    bool start() { ++starts; return true; }
    bool read(int16_t* samples, unsigned int count) {
        for (unsigned int i = 0; i < count; ++i) samples[i] = static_cast<int16_t>(i + 1024);
        return true;
    }
    void stop() { ++stops; }
};

static void read_samples(int fd) {
    uint8_t request[2];
    linx_mic_request(request, 5);
    assert(send(fd, request, sizeof(request), 0) == sizeof(request));
    int16_t samples[5]{};
    assert(recv(fd, samples, sizeof(samples), MSG_WAITALL) == sizeof(samples));
    for (int i = 0; i < 5; ++i) assert(samples[i] == i + 1024);
}

int main() {
    int fds[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, fds) == 0);
    timeval timeout{2, 0};
    assert(setsockopt(fds[0], SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) == 0);
    FakeCapture capture;
    std::thread bridge([&] { linx::serveMicrophone(fds[1], capture, 100); });

    std::this_thread::sleep_for(130ms);
    assert(capture.starts == 0);
    read_samples(fds[0]);
    read_samples(fds[0]);
    assert(capture.starts == 1);
    for (int attempts = 0; attempts < 25 && capture.stops == 0; ++attempts)
        std::this_thread::sleep_for(20ms);
    assert(capture.stops == 1);
    read_samples(fds[0]);
    assert(capture.starts == 2);
    close(fds[0]);
    bridge.join();
    close(fds[1]);
    assert(capture.stops == 2);
}

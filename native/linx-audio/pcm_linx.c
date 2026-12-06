#define _GNU_SOURCE
#include <alsa/asoundlib.h>
#include <alsa/pcm_external.h>
#include "linx_audio_protocol.h"
#include <errno.h>
#include <poll.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/timerfd.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

/**
 * libasound_module_pcm_linx.so — Bidirectional ALSA ioplug <-> Android AAudio bridge.
 *
 * Supports BOTH:
 * - SND_PCM_STREAM_PLAYBACK -> $LINX_AUDIO_SOCK (Android AAudio OUTPUT 48kHz S16_LE stereo)
 * - SND_PCM_STREAM_CAPTURE  -> $LINX_MIC_SOCK   (Android AAudio INPUT  48kHz S16_LE mono/stereo)
 *
 * Both interleaved read/write and explicit mmap use the transfer callback.
 * A timerfd paces ALSA polling without depending on the Android audio device format.
 */

typedef struct {
    snd_pcm_ioplug_t io;
    snd_pcm_stream_t stream;
    int fd;
    int timer_fd;
    int started;
    int debug;
    int is_loopback;
    uint64_t start_ns;
    uint64_t transferred_frames;
    char sock_path[256];
} linx_pcm_t;

static uint64_t now_monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void arm_timer(int tfd, int enable) {
    if (tfd < 0) return;
    struct itimerspec its;
    memset(&its, 0, sizeof(its));
    if (enable) {
        its.it_value.tv_nsec = 5000000L;     // 5 ms initial tick
        its.it_interval.tv_nsec = 10000000L; // 10 ms periodic wakeup
    }
    timerfd_settime(tfd, 0, &its, NULL);
}

static void linx_disconnect(linx_pcm_t* ctx) {
    if (ctx->fd >= 0) {
        close(ctx->fd);
        ctx->fd = -1;
    }
    ctx->started = 0;
    arm_timer(ctx->timer_fd, 0);
}

static int linx_connect(linx_pcm_t* ctx) {
    if (ctx->fd >= 0) return 0;
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    size_t path_len = strlen(ctx->sock_path);
    if (!path_len || path_len >= sizeof(addr.sun_path)) return -ENAMETOOLONG;

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -errno;

    memcpy(addr.sun_path, ctx->sock_path, path_len + 1);

    if (connect(fd, (struct sockaddr*)&addr, sizeof(addr)) != 0) {
        int err = errno;
        if (ctx->debug) {
            fprintf(stderr, "[pcm_linx] connect(%s) failed: %s\n", ctx->sock_path, strerror(err));
        }
        close(fd);
        return -err;
    }

    int buf_sz = 32768;
    struct timeval timeout = {.tv_sec = 1};
    if (ctx->stream == SND_PCM_STREAM_PLAYBACK) {
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    } else {
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    }

    ctx->fd = fd;
    if (ctx->debug) {
        fprintf(stderr, "[pcm_linx] connected (%s) to %s (fd=%d)\n",
                ctx->stream == SND_PCM_STREAM_CAPTURE ? "capture" : "playback",
                ctx->sock_path, fd);
    }
    return 0;
}

static uint64_t compute_hw_frames(linx_pcm_t* ctx) {
    if (!ctx->started) return ctx->transferred_frames;
    uint64_t elapsed_ns = now_monotonic_ns() - ctx->start_ns;
    uint64_t rate = ctx->io.rate ? (uint64_t)ctx->io.rate : 48000ULL;
    uint64_t elapsed_frames = (elapsed_ns * rate) / 1000000000ULL;

    if (ctx->stream == SND_PCM_STREAM_PLAYBACK) {
        if (elapsed_frames > ctx->transferred_frames) {
            return ctx->transferred_frames;
        }
        return elapsed_frames;
    }

    // Capture: advance hw_ptr monotonically with clock while clamping below buffer overrun
    uint64_t hw = elapsed_frames;
    if (hw < ctx->transferred_frames) {
        hw = ctx->transferred_frames;
    }
    uint64_t max_ahead = (ctx->io.buffer_size > ctx->io.period_size)
                             ? (uint64_t)(ctx->io.buffer_size - ctx->io.period_size)
                             : (uint64_t)ctx->io.period_size;
    if (hw > ctx->transferred_frames + max_ahead) {
        hw = ctx->transferred_frames + max_ahead;
    }
    return hw;
}

static int linx_start(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    int err = linx_connect(ctx);
    if (err < 0) return err;
    ctx->started = 1;
    ctx->start_ns = now_monotonic_ns();
    arm_timer(ctx->timer_fd, 1);
    return 0;
}

static int linx_stop(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    linx_disconnect(ctx);
    return 0;
}

static int linx_prepare(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    linx_disconnect(ctx);
    ctx->transferred_frames = 0;
    ctx->start_ns = now_monotonic_ns();
    if (ctx->stream == SND_PCM_STREAM_PLAYBACK) arm_timer(ctx->timer_fd, 1);
    return 0;
}

static snd_pcm_sframes_t linx_pointer(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (io->buffer_size == 0) return 0;
    uint64_t hw = compute_hw_frames(ctx);
    return (snd_pcm_sframes_t)(hw % (uint64_t)io->buffer_size);
}

static int linx_delay(snd_pcm_ioplug_t* io, snd_pcm_sframes_t* delayp) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (!delayp) return 0;
    uint64_t hw = compute_hw_frames(ctx);
    if (ctx->stream == SND_PCM_STREAM_PLAYBACK) {
        uint64_t buffered = (ctx->transferred_frames > hw) ? (ctx->transferred_frames - hw) : 0;
        *delayp = (snd_pcm_sframes_t)(buffered + 960ULL);
    } else {
        uint64_t queued = (hw > ctx->transferred_frames) ? (hw - ctx->transferred_frames) : 0;
        *delayp = (snd_pcm_sframes_t)(queued + 480ULL);
    }
    return 0;
}

static int linx_poll_revents(
    snd_pcm_ioplug_t* io,
    struct pollfd* pfds,
    unsigned int nfds,
    unsigned short* revents) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    *revents = 0;
    if (nfds > 0 && pfds && (pfds[0].revents & POLLIN)) {
        uint64_t expirations = 0;
        ssize_t ignored = read(ctx->timer_fd, &expirations, sizeof(expirations));
        (void)ignored;
    }

    if (io->state == SND_PCM_STATE_PREPARED || io->state == SND_PCM_STATE_RUNNING ||
        io->state == SND_PCM_STATE_DRAINING) {
        uint64_t hw = compute_hw_frames(ctx);
        if (ctx->stream == SND_PCM_STREAM_PLAYBACK) {
            uint64_t buffered = (ctx->transferred_frames > hw) ? (ctx->transferred_frames - hw) : 0;
            uint64_t avail = (io->buffer_size > buffered) ? (io->buffer_size - buffered) : 0;
            if (avail >= io->period_size || io->state == SND_PCM_STATE_PREPARED) {
                *revents = POLLOUT;
            }
        } else {
            uint64_t avail = (hw > ctx->transferred_frames) ? (hw - ctx->transferred_frames) : 0;
            if (avail >= io->period_size) {
                *revents = POLLIN;
            }
        }
    } else if (io->state == SND_PCM_STATE_XRUN || io->state == SND_PCM_STATE_DISCONNECTED) {
        *revents = POLLERR;
    }
    return 0;
}

static int transfer_bytes(linx_pcm_t* ctx, uint8_t* bytes, size_t length, bool capture) {
    size_t offset = 0;
    while (offset < length) {
        ssize_t n = capture ? recv(ctx->fd, bytes + offset, length - offset, 0)
                            : send(ctx->fd, bytes + offset, length - offset, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) {
            int err = n == 0 ? EPIPE : errno;
            if (ctx->debug) fprintf(stderr, "[pcm_linx] %s stream failed: %s\n",
                                    capture ? "capture" : "playback", strerror(err));
            linx_disconnect(ctx);
            return -err;
        }
        offset += (size_t)n;
    }
    return 0;
}

static snd_pcm_sframes_t linx_transfer_playback(
    linx_pcm_t* ctx,
    const snd_pcm_channel_area_t* areas,
    snd_pcm_uframes_t offset,
    snd_pcm_uframes_t size) {
    const unsigned int ch = ctx->io.channels ? ctx->io.channels : 2;
    const size_t in_frame_bytes = (size_t)ch * 2;
    uint8_t* ptr = (uint8_t*)areas[0].addr + (areas[0].first / 8) + offset * in_frame_bytes;

    if (ch == 2) {
        int err = transfer_bytes(ctx, ptr, (size_t)size * 4, false);
        if (err < 0) return err;
    } else {
        int16_t stereo_chunk[512 * 2];
        const int16_t* mono_in = (const int16_t*)ptr;
        snd_pcm_uframes_t done = 0;
        while (done < size) {
            snd_pcm_uframes_t n = size - done;
            if (n > 512) n = 512;
            for (snd_pcm_uframes_t i = 0; i < n; ++i) {
                stereo_chunk[i * 2] = stereo_chunk[i * 2 + 1] = mono_in[done + i];
            }
            int err = transfer_bytes(ctx, (uint8_t*)stereo_chunk, (size_t)n * 4, false);
            if (err < 0) return err;
            done += n;
        }
    }

    ctx->transferred_frames += (uint64_t)size;
    return (snd_pcm_sframes_t)size;
}

static snd_pcm_sframes_t linx_transfer_capture(
    linx_pcm_t* ctx,
    const snd_pcm_channel_area_t* areas,
    snd_pcm_uframes_t offset,
    snd_pcm_uframes_t size) {
    const unsigned int ch = ctx->io.channels ? ctx->io.channels : (ctx->is_loopback ? 2 : 1);
    const size_t out_frame_bytes = (size_t)ch * 2;
    uint8_t* dst = (uint8_t*)areas[0].addr + (areas[0].first / 8) + offset * out_frame_bytes;

    int16_t scratch[LINX_MIC_MAX_FRAMES * 2];
    snd_pcm_uframes_t done = 0;
    while (done < size) {
        unsigned int n = (size - done > LINX_MIC_MAX_FRAMES)
                         ? LINX_MIC_MAX_FRAMES : (unsigned int)(size - done);
        uint8_t request[2];
        linx_mic_request(request, n);
        int err = transfer_bytes(ctx, request, sizeof(request), false);
        if (err < 0) return err;
        if (ctx->is_loopback) {
            uint8_t* target = ch == 2 ? dst + done * 4 : (uint8_t*)scratch;
            err = transfer_bytes(ctx, target, n * 4u, true);
            if (err < 0) return err;
            if (ch == 1) {
                int16_t* mono_out = (int16_t*)(dst + done * 2);
                for (unsigned int i = 0; i < n; ++i) {
                    int32_t mix = (int32_t)scratch[i * 2] + (int32_t)scratch[i * 2 + 1];
                    mono_out[i] = (int16_t)(mix / 2);
                }
            }
        } else {
            uint8_t* target = ch == 1 ? dst + done * 2 : (uint8_t*)scratch;
            err = transfer_bytes(ctx, target, n * 2u, true);
            if (err < 0) return err;
            if (ch == 2) {
                int16_t* stereo_out = (int16_t*)(dst + done * 4);
                for (unsigned int i = 0; i < n; ++i) {
                    stereo_out[i * 2] = stereo_out[i * 2 + 1] = scratch[i];
                }
            }
        }
        done += n;
    }

    ctx->transferred_frames += (uint64_t)size;
    return (snd_pcm_sframes_t)size;
}

static snd_pcm_sframes_t linx_transfer(
    snd_pcm_ioplug_t* io,
    const snd_pcm_channel_area_t* areas,
    snd_pcm_uframes_t offset,
    snd_pcm_uframes_t size) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (!areas || size == 0) return 0;

    if (ctx->stream == SND_PCM_STREAM_CAPTURE) {
        if (ctx->fd < 0 || !ctx->started) return -EPIPE;
        return linx_transfer_capture(ctx, areas, offset, size);
    }
    int err = linx_connect(ctx);
    return err < 0 ? err : linx_transfer_playback(ctx, areas, offset, size);
}

static int linx_close(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (ctx) {
        linx_disconnect(ctx);
        if (ctx->timer_fd >= 0) {
            close(ctx->timer_fd);
            ctx->timer_fd = -1;
        }
        free(ctx);
    }
    return 0;
}

static const snd_pcm_ioplug_callback_t linx_audio_ops = {
    .start = linx_start,
    .stop = linx_stop,
    .pointer = linx_pointer,
    .transfer = linx_transfer,
    .close = linx_close,
    .prepare = linx_prepare,
    .delay = linx_delay,
    .poll_revents = linx_poll_revents,
};

SND_PCM_PLUGIN_DEFINE_FUNC(linx) {
    (void)root;
    if (stream != SND_PCM_STREAM_PLAYBACK && stream != SND_PCM_STREAM_CAPTURE) {
        return -EINVAL;
    }

    int is_loopback = 0;
    if (conf) {
        snd_config_iterator_t i, next;
        snd_config_for_each(i, next, conf) {
            snd_config_t* n = snd_config_iterator_entry(i);
            const char* id = NULL;
            if (snd_config_get_id(n, &id) < 0 || !id) continue;
            if (strcmp(id, "mode") == 0) {
                const char* val = NULL;
                if (snd_config_get_string(n, &val) == 0 && val && strcmp(val, "loopback") == 0) {
                    is_loopback = 1;
                }
            }
        }
    }

    linx_pcm_t* ctx = (linx_pcm_t*)calloc(1, sizeof(linx_pcm_t));
    if (!ctx) return -ENOMEM;
    ctx->stream = stream;
    ctx->is_loopback = (stream == SND_PCM_STREAM_CAPTURE) ? is_loopback : 0;
    ctx->fd = -1;
    ctx->timer_fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    if (ctx->timer_fd < 0) {
        int err = errno;
        free(ctx);
        return -err;
    }
    ctx->debug = (getenv("LINX_AUDIO_DEBUG") != NULL);

    if (stream == SND_PCM_STREAM_CAPTURE && ctx->is_loopback) {
        const char* env_lb = getenv("LINX_LOOPBACK_SOCK");
        if (env_lb && env_lb[0]) {
            snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s", env_lb);
        } else {
            const char* linx_home = getenv("LINX_HOME");
            if (linx_home && linx_home[0]) {
                snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s/tmp/linx_loopback.sock", linx_home);
            } else {
                snprintf(ctx->sock_path, sizeof(ctx->sock_path), "/data/user/0/dev.linx.app/files/tmp/linx_loopback.sock");
            }
        }
    } else if (stream == SND_PCM_STREAM_CAPTURE) {
        const char* env_mic = getenv("LINX_MIC_SOCK");
        if (env_mic && env_mic[0]) {
            snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s", env_mic);
        } else {
            const char* linx_home = getenv("LINX_HOME");
            if (linx_home && linx_home[0]) {
                snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s/tmp/linx_mic.sock", linx_home);
            } else {
                snprintf(ctx->sock_path, sizeof(ctx->sock_path), "/data/user/0/dev.linx.app/files/tmp/linx_mic.sock");
            }
        }
    } else {
        const char* env_sock = getenv("LINX_AUDIO_SOCK");
        if (env_sock && env_sock[0]) {
            snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s", env_sock);
        } else {
            const char* linx_home = getenv("LINX_HOME");
            if (linx_home && linx_home[0]) {
                snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s/tmp/linx_audio.sock", linx_home);
            } else {
                snprintf(ctx->sock_path, sizeof(ctx->sock_path), "/data/user/0/dev.linx.app/files/tmp/linx_audio.sock");
            }
        }
    }

    ctx->io.version = SND_PCM_IOPLUG_VERSION;
    ctx->io.name = (stream == SND_PCM_STREAM_CAPTURE)
                       ? (ctx->is_loopback ? "Linx System Audio Monitor" : "Linx Android Microphone")
                       : "Linx Android Speaker";
    ctx->io.callback = &linx_audio_ops;
    ctx->io.private_data = ctx;
    ctx->io.poll_fd = ctx->timer_fd;
    ctx->io.poll_events = POLLIN;
    // With pseudo-mmap enabled, alsa-lib skips transfer() for RW_INTERLEAVED.
    ctx->io.mmap_rw = 0;

    int err = snd_pcm_ioplug_create(&ctx->io, name, stream, mode);
    if (err < 0) {
        if (ctx->timer_fd >= 0) close(ctx->timer_fd);
        free(ctx);
        return err;
    }

    static const unsigned int access_list[] = {
        SND_PCM_ACCESS_RW_INTERLEAVED,
        SND_PCM_ACCESS_MMAP_INTERLEAVED
    };
    static const unsigned int format_list[] = { SND_PCM_FORMAT_S16_LE };
    snd_pcm_ioplug_set_param_list(&ctx->io, SND_PCM_IOPLUG_HW_ACCESS, 2, access_list);
    snd_pcm_ioplug_set_param_list(&ctx->io, SND_PCM_IOPLUG_HW_FORMAT, 1, format_list);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_CHANNELS, 1, 2);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_RATE, 48000, 48000);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_PERIOD_BYTES, 256, 65536);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_PERIODS, 2, 32);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_BUFFER_BYTES, 1024, 262144);

    *pcmp = ctx->io.pcm;
    return 0;
}

SND_PCM_PLUGIN_SYMBOL(linx);

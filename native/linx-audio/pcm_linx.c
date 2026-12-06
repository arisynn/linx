#define _GNU_SOURCE
#include <alsa/asoundlib.h>
#include <alsa/pcm_external.h>
#include <errno.h>
#include <poll.h>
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
 * Uses mmap_rw = 1 so both RW_INTERLEAVED and MMAP_INTERLEAVED (plug, cubeb_alsa, OpenAL, arecord)
 * work seamlessly with timerfd-driven poll_fd/poll_revents.
 */

typedef struct {
    snd_pcm_ioplug_t io;
    snd_pcm_stream_t stream;
    int fd;
    int timer_fd;
    int started;
    int debug;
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
    if (ctx->stream == SND_PCM_STREAM_PLAYBACK) {
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));
    } else {
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
        struct timeval tv;
        tv.tv_sec = 0;
        tv.tv_usec = 250000;  // 250ms read timeout so missing mic permission never freezes apps
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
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
    if (ctx->fd < 0) {
        (void)linx_connect(ctx);
    }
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
    ctx->transferred_frames = 0;
    ctx->start_ns = now_monotonic_ns();
    if (ctx->fd < 0) {
        (void)linx_connect(ctx);
    }
    arm_timer(ctx->timer_fd, 1);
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

    if (io->state == SND_PCM_STATE_PREPARED || io->state == SND_PCM_STATE_RUNNING) {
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

static int send_all_bytes(linx_pcm_t* ctx, const uint8_t* ptr, size_t total_bytes) {
    size_t sent_total = 0;
    while (sent_total < total_bytes) {
        ssize_t n = send(ctx->fd, ptr + sent_total, total_bytes - sent_total, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (ctx->debug) {
                fprintf(stderr, "[pcm_linx] send failed: %s\n", strerror(errno));
            }
            linx_disconnect(ctx);
            return -1;
        }
        if (n == 0) {
            linx_disconnect(ctx);
            return -1;
        }
        sent_total += (size_t)n;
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
    const uint8_t* ptr = (const uint8_t*)areas[0].addr + (areas[0].first / 8) + offset * in_frame_bytes;

    if (ctx->fd >= 0) {
        if (ch == 2) {
            (void)send_all_bytes(ctx, ptr, (size_t)size * 4);
        } else {
            // Upmix mono -> stereo for Android AAudio 2ch playback stream
            int16_t stereo_chunk[512 * 2];
            const int16_t* mono_in = (const int16_t*)ptr;
            snd_pcm_uframes_t done = 0;
            while (done < size) {
                snd_pcm_uframes_t n = size - done;
                if (n > 512) n = 512;
                for (snd_pcm_uframes_t i = 0; i < n; ++i) {
                    int16_t s = mono_in[done + i];
                    stereo_chunk[i * 2] = s;
                    stereo_chunk[i * 2 + 1] = s;
                }
                if (send_all_bytes(ctx, (const uint8_t*)stereo_chunk, (size_t)n * 4) < 0) {
                    break;
                }
                done += n;
            }
        }
    }

    if (!ctx->started) {
        ctx->started = 1;
        ctx->start_ns = now_monotonic_ns();
        arm_timer(ctx->timer_fd, 1);
    }
    ctx->transferred_frames += (uint64_t)size;
    return (snd_pcm_sframes_t)size;
}

static snd_pcm_sframes_t linx_transfer_capture(
    linx_pcm_t* ctx,
    const snd_pcm_channel_area_t* areas,
    snd_pcm_uframes_t offset,
    snd_pcm_uframes_t size) {
    const unsigned int ch = ctx->io.channels ? ctx->io.channels : 1;
    const size_t out_frame_bytes = (size_t)ch * 2;
    uint8_t* dst = (uint8_t*)areas[0].addr + (areas[0].first / 8) + offset * out_frame_bytes;

    if (!ctx->started) {
        ctx->started = 1;
        ctx->start_ns = now_monotonic_ns();
        arm_timer(ctx->timer_fd, 1);
    }

    // Wire protocol on linx_mic.sock is 48kHz S16_LE 1ch mono (2 bytes/frame)
    int16_t mono_chunk[512];
    snd_pcm_uframes_t done = 0;
    while (done < size) {
        snd_pcm_uframes_t n = size - done;
        if (n > 512) n = 512;
        size_t need_bytes = (size_t)n * 2;
        uint8_t* raw_dst = (ch == 1) ? (dst + done * 2) : (uint8_t*)mono_chunk;
        size_t got = 0;

        if (ctx->fd >= 0) {
            while (got < need_bytes) {
                ssize_t r = recv(ctx->fd, raw_dst + got, need_bytes - got, 0);
                if (r < 0) {
                    if (errno == EINTR) continue;
                    if (errno == EAGAIN || errno == EWOULDBLOCK) {
                        break;
                    }
                    if (ctx->debug) {
                        fprintf(stderr, "[pcm_linx] mic recv failed: %s\n", strerror(errno));
                    }
                    linx_disconnect(ctx);
                    break;
                }
                if (r == 0) {
                    linx_disconnect(ctx);
                    break;
                }
                got += (size_t)r;
            }
        }
        if (got < need_bytes) {
            memset(raw_dst + got, 0, need_bytes - got);
        }
        if (ch == 2) {
            int16_t* stereo_out = (int16_t*)(dst + done * 4);
            for (snd_pcm_uframes_t i = 0; i < n; ++i) {
                int16_t s = mono_chunk[i];
                stereo_out[i * 2] = s;
                stereo_out[i * 2 + 1] = s;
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

    if (ctx->fd < 0) {
        (void)linx_connect(ctx);
    }

    if (ctx->stream == SND_PCM_STREAM_CAPTURE) {
        return linx_transfer_capture(ctx, areas, offset, size);
    }
    return linx_transfer_playback(ctx, areas, offset, size);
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
    (void)conf;
    if (stream != SND_PCM_STREAM_PLAYBACK && stream != SND_PCM_STREAM_CAPTURE) {
        return -EINVAL;
    }

    linx_pcm_t* ctx = (linx_pcm_t*)calloc(1, sizeof(linx_pcm_t));
    if (!ctx) return -ENOMEM;
    ctx->stream = stream;
    ctx->fd = -1;
    ctx->timer_fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    ctx->debug = (getenv("LINX_AUDIO_DEBUG") != NULL);

    if (stream == SND_PCM_STREAM_CAPTURE) {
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
    ctx->io.name = (stream == SND_PCM_STREAM_CAPTURE) ? "Linx Android Microphone" : "Linx Android Speaker";
    ctx->io.callback = &linx_audio_ops;
    ctx->io.private_data = ctx;
    ctx->io.poll_fd = ctx->timer_fd;
    ctx->io.poll_events = POLLIN;
    // CRITICAL: mmap_rw = 1 tells alsa-lib to back MMAP_INTERLEAVED with an internal buffer & invoke transfer()
    ctx->io.mmap_rw = 1;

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

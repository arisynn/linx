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
#include <sys/timerfd.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

/**
 * libasound_module_pcm_linx.so — Full-featured ALSA ioplug -> Android AAudio bridge.
 *
 * Implements:
 * - timerfd-backed poll_fd + poll_revents (MANDATORY for Firefox cubeb_alsa SND_PCM_NONBLOCK!)
 * - Monotonic hardware-clock pointer() & delay() for tight YouTube A/V lip-sync
 * - Blocking/resilient AF_UNIX SOCK_STREAM write to $LINX_AUDIO_SOCK (Android AAudio 48kHz S16_LE stereo)
 */

typedef struct {
    snd_pcm_ioplug_t io;
    int fd;
    int timer_fd;
    int started;
    int debug;
    uint64_t start_ns;
    uint64_t written_frames;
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
        // 10 ms periodic wakeup so cubeb_alsa poll() refills smoothly with low latency
        its.it_value.tv_nsec = 5000000L;
        its.it_interval.tv_nsec = 10000000L;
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
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -errno;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, ctx->sock_path, sizeof(addr.sun_path) - 1);

    if (connect(fd, (struct sockaddr*)&addr, sizeof(addr)) != 0) {
        int err = errno;
        if (ctx->debug) {
            fprintf(stderr, "[pcm_linx] connect(%s) failed: %s\n", ctx->sock_path, strerror(err));
        }
        close(fd);
        return -err;
    }
    int sndbuf = 32768;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    ctx->fd = fd;
    if (ctx->debug) {
        fprintf(stderr, "[pcm_linx] connected to %s (fd=%d)\n", ctx->sock_path, fd);
    }
    return 0;
}

static uint64_t played_frames_locked(linx_pcm_t* ctx) {
    if (!ctx->started) return 0;
    uint64_t elapsed_ns = now_monotonic_ns() - ctx->start_ns;
    uint64_t rate = ctx->io.rate ? (uint64_t)ctx->io.rate : 48000ULL;
    uint64_t played = (elapsed_ns * rate) / 1000000000ULL;
    if (played > ctx->written_frames) {
        played = ctx->written_frames;
    }
    return played;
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
    ctx->written_frames = 0;
    ctx->start_ns = now_monotonic_ns();
    if (ctx->fd < 0) {
        (void)linx_connect(ctx);
    }
    // Keep timer ticking lightly while prepared so non-blocking first-write poll() wakes immediately
    arm_timer(ctx->timer_fd, 1);
    return 0;
}

static snd_pcm_sframes_t linx_pointer(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (io->buffer_size == 0) return 0;
    uint64_t played = played_frames_locked(ctx);
    return (snd_pcm_sframes_t)(played % (uint64_t)io->buffer_size);
}

static int linx_delay(snd_pcm_ioplug_t* io, snd_pcm_sframes_t* delayp) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (!delayp) return 0;
    uint64_t played = played_frames_locked(ctx);
    uint64_t buffered = (ctx->written_frames > played) ? (ctx->written_frames - played) : 0;
    *delayp = (snd_pcm_sframes_t)(buffered + 960ULL);  // ~20ms AAudio hardware pipeline latency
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
        uint64_t played = played_frames_locked(ctx);
        uint64_t buffered = (ctx->written_frames > played) ? (ctx->written_frames - played) : 0;
        uint64_t avail = (io->buffer_size > buffered) ? (io->buffer_size - buffered) : 0;
        if (avail >= io->period_size || io->state == SND_PCM_STATE_PREPARED) {
            *revents = POLLOUT;
        }
    } else if (io->state == SND_PCM_STATE_XRUN || io->state == SND_PCM_STATE_DISCONNECTED) {
        *revents = POLLERR;
    }
    return 0;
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

    const size_t frame_bytes = 4;  // S16_LE stereo
    const uint8_t* ptr = (const uint8_t*)areas[0].addr + (areas[0].first / 8) + offset * frame_bytes;
    size_t total_bytes = (size_t)size * frame_bytes;

    if (ctx->fd >= 0) {
        size_t sent_total = 0;
        while (sent_total < total_bytes) {
            ssize_t n = send(ctx->fd, ptr + sent_total, total_bytes - sent_total, MSG_NOSIGNAL);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (ctx->debug) {
                    fprintf(stderr, "[pcm_linx] send failed: %s\n", strerror(errno));
                }
                linx_disconnect(ctx);
                break;
            }
            if (n == 0) {
                linx_disconnect(ctx);
                break;
            }
            sent_total += (size_t)n;
        }
    }

    if (!ctx->started) {
        ctx->started = 1;
        ctx->start_ns = now_monotonic_ns();
        arm_timer(ctx->timer_fd, 1);
    }
    ctx->written_frames += (uint64_t)size;
    return (snd_pcm_sframes_t)size;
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
    if (stream != SND_PCM_STREAM_PLAYBACK) {
        return -EINVAL;
    }

    linx_pcm_t* ctx = (linx_pcm_t*)calloc(1, sizeof(linx_pcm_t));
    if (!ctx) return -ENOMEM;
    ctx->fd = -1;
    ctx->timer_fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    ctx->debug = (getenv("LINX_AUDIO_DEBUG") != NULL);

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

    ctx->io.version = SND_PCM_IOPLUG_VERSION;
    ctx->io.name = "Linx Android AAudio";
    ctx->io.callback = &linx_audio_ops;
    ctx->io.private_data = ctx;
    ctx->io.poll_fd = ctx->timer_fd;
    ctx->io.poll_events = POLLIN;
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
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_CHANNELS, 2, 2);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_RATE, 48000, 48000);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_PERIOD_BYTES, 256, 65536);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_PERIODS, 2, 32);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_BUFFER_BYTES, 1024, 262144);

    *pcmp = ctx->io.pcm;
    return 0;
}

SND_PCM_PLUGIN_SYMBOL(linx);

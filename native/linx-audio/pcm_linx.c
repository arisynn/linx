#define _GNU_SOURCE
#include <alsa/asoundlib.h>
#include <alsa/pcm_external.h>
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

/**
 * libasound_module_pcm_linx.so — Zero-bloat ALSA ioplug -> Android AAudio Unix Socket bridge.
 * Streams 48kHz stereo S16_LE PCM directly from Firefox cubeb (and any ALSA Linux app)
 * to LinxAudioBridge ($LINX_AUDIO_SOCK) with monotonic hardware-clock A/V pacing.
 */

typedef struct {
    snd_pcm_ioplug_t io;
    int fd;
    int started;
    uint64_t start_ns;
    uint64_t written_frames;
    char sock_path[256];
} linx_pcm_t;

static uint64_t now_monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void linx_disconnect(linx_pcm_t* ctx) {
    if (ctx->fd >= 0) {
        close(ctx->fd);
        ctx->fd = -1;
    }
    ctx->started = 0;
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
        close(fd);
        return -err;
    }
    int sndbuf = 32768;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    ctx->fd = fd;
    return 0;
}

static int linx_start(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (ctx->fd < 0) {
        (void)linx_connect(ctx);
    }
    ctx->started = 1;
    ctx->start_ns = now_monotonic_ns();
    ctx->written_frames = 0;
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
    return 0;
}

static snd_pcm_sframes_t linx_pointer(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (!ctx->started || io->buffer_size == 0) return 0;
    uint64_t elapsed_ns = now_monotonic_ns() - ctx->start_ns;
    uint64_t played = (elapsed_ns * (uint64_t)(io->rate ? io->rate : 48000)) / 1000000000ULL;
    if (played > ctx->written_frames) {
        played = ctx->written_frames;
    }
    return (snd_pcm_sframes_t)(played % (uint64_t)io->buffer_size);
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

    ctx->written_frames += (uint64_t)size;
    return (snd_pcm_sframes_t)size;
}

static int linx_close(snd_pcm_ioplug_t* io) {
    linx_pcm_t* ctx = (linx_pcm_t*)io->private_data;
    if (ctx) {
        linx_disconnect(ctx);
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
    ctx->io.mmap_rw = 0;

    int err = snd_pcm_ioplug_create(&ctx->io, name, stream, mode);
    if (err < 0) {
        free(ctx);
        return err;
    }

    static const unsigned int access_list[] = { SND_PCM_ACCESS_RW_INTERLEAVED };
    static const unsigned int format_list[] = { SND_PCM_FORMAT_S16_LE };
    snd_pcm_ioplug_set_param_list(&ctx->io, SND_PCM_IOPLUG_HW_ACCESS, 1, access_list);
    snd_pcm_ioplug_set_param_list(&ctx->io, SND_PCM_IOPLUG_HW_FORMAT, 1, format_list);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_CHANNELS, 2, 2);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_RATE, 48000, 48000);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_PERIOD_BYTES, 1024, 16384);
    snd_pcm_ioplug_set_param_minmax(&ctx->io, SND_PCM_IOPLUG_HW_PERIODS, 2, 16);

    *pcmp = ctx->io.pcm;
    return 0;
}

SND_PCM_PLUGIN_SYMBOL(linx);

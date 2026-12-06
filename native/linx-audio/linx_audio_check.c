#include <alsa/asoundlib.h>
#include <stdint.h>
#include <stdio.h>

#define RATE 48000
#define CLIP_FRAMES (RATE * 3 / 2)
#define CHUNK_FRAMES 480

static int open_pcm(snd_pcm_t **device, snd_pcm_stream_t direction, unsigned int channels) {
    int err = snd_pcm_open(device, "default", direction, 0);
    if (err < 0) return err;
    err = snd_pcm_set_params(*device, SND_PCM_FORMAT_S16_LE, SND_PCM_ACCESS_RW_INTERLEAVED,
                             channels, RATE, 1, 100000);
    if (err < 0) snd_pcm_close(*device);
    return err;
}

static int record_clip(int16_t *clip) {
    snd_pcm_t *mic;
    int err = open_pcm(&mic, SND_PCM_STREAM_CAPTURE, 1);
    if (err < 0) return err;
    for (int offset = 0; offset < CLIP_FRAMES;) {
        int count = CLIP_FRAMES - offset;
        if (count > CHUNK_FRAMES) count = CHUNK_FRAMES;
        snd_pcm_sframes_t n = snd_pcm_readi(mic, clip + offset, (snd_pcm_uframes_t)count);
        if (n <= 0) { err = n < 0 ? (int)n : -EIO; break; }
        offset += (int)n;
    }
    snd_pcm_close(mic);
    return err;
}

static int play_clip(const int16_t *clip) {
    snd_pcm_t *speaker;
    int err = open_pcm(&speaker, SND_PCM_STREAM_PLAYBACK, 2);
    if (err < 0) return err;
    for (int offset = 0; offset < CLIP_FRAMES;) {
        int count = CLIP_FRAMES - offset;
        if (count > CHUNK_FRAMES) count = CHUNK_FRAMES;
        int16_t stereo[CHUNK_FRAMES * 2];
        for (int i = 0; i < count; ++i)
            stereo[i * 2] = stereo[i * 2 + 1] = clip[offset + i];
        snd_pcm_sframes_t n = snd_pcm_writei(speaker, stereo, (snd_pcm_uframes_t)count);
        if (n <= 0) { err = n < 0 ? (int)n : -EIO; break; }
        offset += (int)n;
    }
    if (!err) err = snd_pcm_drain(speaker);
    snd_pcm_close(speaker);
    return err;
}

int main(void) {
    static int16_t clip[CLIP_FRAMES];
    int err = record_clip(clip);
    if (err < 0) {
        fprintf(stderr, "Microphone did not deliver samples (%s). Check Android microphone access.\n", snd_strerror(err));
        return 1;
    }
    int peak = 0;
    for (int i = 0; i < CLIP_FRAMES; ++i) {
        int sample = clip[i];
        int magnitude = sample < 0 ? -sample : sample;
        if (magnitude > peak) peak = magnitude;
    }
    if (peak == 0) {
        puts("Microphone returned silence. Check Android's microphone switch and speak during the test.");
        return 1;
    }

    err = play_clip(clip);
    if (err < 0) {
        fprintf(stderr, "Speaker playback failed (%s).\n", snd_strerror(err));
        return 1;
    }
    puts("Microphone recorded and played back through the Linux ALSA device.");
    return 0;
}

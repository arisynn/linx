#ifndef LINX_AUDIO_PROTOCOL_H
#define LINX_AUDIO_PROTOCOL_H

#include <stdint.h>

/* A microphone client sends a 16-bit little-endian frame count before reading PCM. */
#define LINX_MIC_MAX_FRAMES 512

static inline void linx_mic_request(uint8_t header[2], unsigned int frames) {
    header[0] = (uint8_t)frames;
    header[1] = (uint8_t)(frames >> 8);
}

static inline unsigned int linx_mic_frame_count(const uint8_t header[2]) {
    return (unsigned int)header[0] | ((unsigned int)header[1] << 8);
}

#endif

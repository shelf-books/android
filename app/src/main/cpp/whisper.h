// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#pragma once

#include <stdint.h>

typedef struct Whisper Whisper;

enum { WHISPER_RATE = 16000, WHISPER_SAMPLES = 480000, WHISPER_TOKENS = 448 };
enum { WHISPER_LANGUAGE = -1 };

Whisper *whisper_open(const char *path, int threads);
void whisper_close(Whisper *whisper);
int whisper_transcribe(Whisper *whisper, const float *samples, int count,
                       const int32_t *prompt, int prompt_count, int32_t *tokens,
                       int32_t *millis);

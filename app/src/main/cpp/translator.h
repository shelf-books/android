// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#pragma once

#include <stdint.h>

typedef struct Translator Translator;

enum { TRANSLATOR_TOKENS = 512 };

Translator *translator_open(const char *path, int threads);
void translator_close(Translator *translator);
int translator_translate(Translator *translator, const int32_t *source, int count,
                         int32_t *target);

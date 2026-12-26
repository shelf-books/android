// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#define VARIANT fuzz_

#include "translator.c"
#include "fuzz.h"

enum { MODEL_BYTES = 1 << 16 };

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size == 0) return -1;

    // Repeated input stands in for the weights, so inputs stay small enough to mutate well.
    static uint8_t model[MODEL_BYTES];
    for (size_t at = 0; at < MODEL_BYTES; at++) model[at] = data[at % size];

    const char *path = input_file(model, MODEL_BYTES);
    if (!path) return -1;
    Translator *translator = translator_open(path, 1);
    if (!translator) return 0;

    int32_t source[] = {2, 3, 1}, target[TRANSLATOR_TOKENS];
    translator_translate(translator, source, 3, target);
    translator_close(translator);
    return 0;
}

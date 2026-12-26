// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#include <stdio.h>
#include <stdlib.h>
#include <time.h>

#include "translator.h"

static double seconds(void) {
    struct timespec time;
    clock_gettime(CLOCK_MONOTONIC, &time);
    return time.tv_sec + time.tv_nsec / 1e9;
}

int main(int count, char **arguments) {
    if (count != 3) {
        fprintf(stderr, "usage: bench_translator MODEL THREADS < TOKENS, a sentence per line\n");
        return 1;
    }
    double start = seconds(), translating = 0;
    Translator *translator = translator_open(arguments[1], atoi(arguments[2]));
    if (!translator) return 1;
    fprintf(stderr, "opened in %.0f ms\n", 1000 * (seconds() - start));

    char *line = NULL;
    size_t capacity = 0;
    int sentences = 0, tokens = 0;
    while (getline(&line, &capacity, stdin) > 0) {
        int32_t source[TRANSLATOR_TOKENS], target[TRANSLATOR_TOKENS];
        int length = 0;
        char *at = line, *end;
        for (long id = strtol(at, &end, 10); end != at && length < TRANSLATOR_TOKENS;
             id = strtol(at, &end, 10)) {
            source[length++] = (int32_t)id;
            at = end;
        }
        start = seconds();
        int found = translator_translate(translator, source, length, target);
        translating += seconds() - start;
        for (int index = 0; index < found; index++) printf("%d ", target[index]);
        printf("\n");
        sentences++;
        tokens += found;
    }
    fprintf(stderr, "%d sentences, %d tokens in %.2f s: %.0f ms per sentence\n", sentences,
            tokens, translating, 1000 * translating / sentences);
    free(line);
    translator_close(translator);
    return 0;
}

// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

#include "pocket.h"

enum { MAX_FRAMES = 2048 };

static double seconds(clockid_t clock) {
    struct timespec time;
    clock_gettime(clock, &time);
    return time.tv_sec + time.tv_nsec / 1e9;
}

static int read_tokens(const char *path, int32_t *tokens, int capacity) {
    FILE *file = fopen(path, "r");
    int count = 0;
    while (file && count < capacity && fscanf(file, "%d%*[, \n]", &tokens[count]) == 1) count++;
    if (file) fclose(file);
    return count;
}

int main(int count, char **arguments) {
    if (count < 6) {
        fprintf(stderr, "usage: bench_pocket MODEL TOKENS_FILE VOICE THREADS OUTPUT [ROUNDS]\n");
        return 1;
    }
    int32_t tokens[512];
    int token_count = read_tokens(arguments[2], tokens, 512);
    int rounds = count > 6 ? atoi(arguments[6]) : 1;
    Pocket *pocket = pocket_open(arguments[1], atoi(arguments[4]));
    FILE *output = fopen(arguments[5], "wb");
    if (!pocket || !output) {
        fprintf(stderr, "cannot open model or output\n");
        return 1;
    }

    static float samples[POCKET_FRAME];
    double wall = seconds(CLOCK_MONOTONIC), processor = seconds(CLOCK_PROCESS_CPUTIME_ID);
    double first = 0, slowest = 0;
    int frames = 0;
    for (int round = 0; round < rounds; round++) {
        double before = seconds(CLOCK_MONOTONIC);
        if (!pocket_start(pocket, arguments[3], tokens, token_count, 3, 0.3f, round + 1)) return 1;
        first += seconds(CLOCK_MONOTONIC) - before;
        before = seconds(CLOCK_MONOTONIC);
        while (frames < MAX_FRAMES && pocket_next(pocket, samples)) {
            slowest = fmax(slowest, seconds(CLOCK_MONOTONIC) - before);
            before = seconds(CLOCK_MONOTONIC);
            fwrite(samples, sizeof(float), POCKET_FRAME, output);
            frames++;
        }
    }
    wall = seconds(CLOCK_MONOTONIC) - wall;
    processor = seconds(CLOCK_PROCESS_CPUTIME_ID) - processor;

    double audio = (double)frames * POCKET_FRAME / POCKET_RATE;
    printf("%.2f s of speech in %.2f s: %.2fx real time\n", audio, wall, audio / wall);
    printf("processor time %.2f s, %.0f ms per second of speech\n", processor,
           1000 * processor / audio);
    printf("start %.0f ms, slowest frame %.0f ms\n", 1000 * first / rounds, 1000 * slowest);
    fclose(output);
    pocket_close(pocket);
    return 0;
}

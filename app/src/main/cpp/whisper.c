#define PASTE(prefix, name) prefix##name
#define VARIANT_NAME(prefix, name) PASTE(prefix, name)
#define whisper_open VARIANT_NAME(VARIANT, whisper_open)
#define whisper_close VARIANT_NAME(VARIANT, whisper_close)
#define whisper_transcribe VARIANT_NAME(VARIANT, whisper_transcribe)

#include "whisper.h"
#include "engine.h"

enum { MAX_LAYERS = 4, MAX_HEADS = 8, HEAD = 64, MELS = 80, BINS = 201, WINDOW = 400 };
enum { HOP = 160, FRAMES = 3000, AUDIO = 1500, TEXT = WHISPER_TOKENS, TAPS = 3 };
enum { FRAME_MILLIS = 20, END = 50257, MAX_ANSWER = 224, SMOOTH = 7 };

enum { FIRST_LANGUAGE = 50259, LAST_LANGUAGE = 50357 };

typedef struct {
    Linear query, key, value, output;
    const float *norm, *norm_bias;
} Attention;

typedef struct {
    Attention self, cross;
    Linear up, down;
    const float *norm, *norm_bias;
} Layer;

typedef struct {
    Layer layers[MAX_LAYERS];
    int count;
    float *positions;
    const float *norm, *norm_bias;
} Stack;

struct Whisper {
    Engine engine;
    Stack encoder, decoder;
    Linear first_conv, second_conv, embedding, filters;
    const int32_t *alignment;
    int alignment_count, width, heads;
    float cosines[BINS * WINDOW], sines[BINS * WINDOW];

    float *mel, *windows, *x, *normed, *hidden, *query, *key, *value, *attended;
    float *keys[MAX_LAYERS], *values[MAX_LAYERS];
    float *audio_keys[MAX_LAYERS], *audio_values[MAX_LAYERS];
    float *logits, *focus, *cost;
    float languages[LAST_LANGUAGE + 1];
};

static int load_sized(const Engine *engine, Linear *linear, const char *name, int columns,
                      int rows) {
    return load_linear(engine, linear, name) && linear->columns == columns &&
           linear->rows == rows;
}

static const float *load_norm(const Engine *engine, const char *name, int width) {
    const Tensor *tensor = find(engine, name);
    if (!tensor || tensor->type != TYPE_F32 || elements(tensor) != width) return NULL;
    return (const float *)tensor->data;
}

static int load_attention(const Engine *engine, Attention *attention, const char *stack,
                          int layer, const char *name, int width) {
    char prefix[80], full[120];
    snprintf(prefix, sizeof prefix, "%s.layers.%d.%s", stack, layer, name);
    const char *names[] = {"q_proj", "k_proj", "v_proj", "out_proj"};
    Linear *linears[] = {&attention->query, &attention->key, &attention->value,
                         &attention->output};
    for (int index = 0; index < 4; index++) {
        snprintf(full, sizeof full, "%s.%s", prefix, names[index]);
        if (!load_sized(engine, linears[index], full, width, width)) return 0;
    }
    snprintf(full, sizeof full, "%s_layer_norm.weight", prefix);
    attention->norm = load_norm(engine, full, width);
    snprintf(full, sizeof full, "%s_layer_norm.bias", prefix);
    attention->norm_bias = load_norm(engine, full, width);
    return attention->norm && attention->norm_bias;
}

static int load_layer(const Engine *engine, Layer *layer, const char *stack, int index,
                      int width, int crosses) {
    char prefix[80], name[120];
    if (!load_attention(engine, &layer->self, stack, index, "self_attn", width)) return 0;
    if (crosses && !load_attention(engine, &layer->cross, stack, index, "encoder_attn", width)) {
        return 0;
    }
    snprintf(prefix, sizeof prefix, "%s.layers.%d", stack, index);
    snprintf(name, sizeof name, "%s.fc1", prefix);
    if (!load_sized(engine, &layer->up, name, width, 4 * width)) return 0;
    snprintf(name, sizeof name, "%s.fc2", prefix);
    if (!load_sized(engine, &layer->down, name, 4 * width, width)) return 0;
    snprintf(name, sizeof name, "%s.final_layer_norm.weight", prefix);
    layer->norm = load_norm(engine, name, width);
    snprintf(name, sizeof name, "%s.final_layer_norm.bias", prefix);
    layer->norm_bias = load_norm(engine, name, width);
    return layer->norm && layer->norm_bias;
}

static int load_stack(const Engine *engine, Stack *stack, const char *name, int width,
                      int length, int crosses) {
    char full[80];
    for (; stack->count < MAX_LAYERS; stack->count++) {
        Layer *layer = &stack->layers[stack->count];
        if (!load_layer(engine, layer, name, stack->count, width, crosses)) break;
    }
    snprintf(full, sizeof full, "%s.embed_positions.weight", name);
    const Tensor *positions = find(engine, full);
    snprintf(full, sizeof full, "%s.layer_norm.weight", name);
    stack->norm = load_norm(engine, full, width);
    snprintf(full, sizeof full, "%s.layer_norm.bias", name);
    stack->norm_bias = load_norm(engine, full, width);
    if (!positions || elements(positions) != (int64_t)length * width) return 0;
    stack->positions = dense_copy(positions);
    return stack->count > 0 && stack->norm && stack->norm_bias;
}

static int load_alignment(Whisper *whisper) {
    const Tensor *alignment = find(&whisper->engine, "alignment_heads");
    if (!alignment || alignment->type != TYPE_I32 || alignment->shape[0] != 2) return 0;
    whisper->alignment = (const int32_t *)alignment->data;
    whisper->alignment_count = (int)(elements(alignment) / 2);
    for (int index = 0; index < whisper->alignment_count; index++) {
        int32_t head = whisper->alignment[index * 2 + 1];
        if (head < 0 || head >= whisper->heads) return 0;
    }
    return whisper->alignment_count <= MAX_LAYERS * MAX_HEADS;
}

static int load(Whisper *whisper) {
    const Engine *engine = &whisper->engine;
    const Tensor *filters = find(engine, "mel_filters");
    if (!filters || elements(filters) != MELS * BINS) return 0;
    if (!load_linear(engine, &whisper->embedding, "decoder.embed_tokens")) return 0;
    int width = whisper->embedding.columns;
    whisper->width = width;
    whisper->heads = width / HEAD;
    whisper->filters = (Linear){.rows = MELS, .columns = BINS, .dense = dense_copy(filters)};
    return width % HEAD == 0 && whisper->heads <= MAX_HEADS && whisper->embedding.quantized &&
           whisper->embedding.rows > LAST_LANGUAGE && load_alignment(whisper) &&
           load_sized(engine, &whisper->first_conv, "encoder.conv1", TAPS * MELS, width) &&
           load_sized(engine, &whisper->second_conv, "encoder.conv2", TAPS * width, width) &&
           load_stack(engine, &whisper->encoder, "encoder", width, AUDIO, 0) &&
           load_stack(engine, &whisper->decoder, "decoder", width, TEXT, 1);
}

static float *floats(size_t count) {
    return calloc(count, sizeof(float));
}

static void allocate(Whisper *whisper) {
    size_t width = (size_t)whisper->width, audio = AUDIO * width, text = TEXT * width;
    whisper->mel = floats(FRAMES * MELS);
    whisper->windows = floats(FRAMES * TAPS * width);
    whisper->x = floats(FRAMES * width);
    whisper->normed = floats(audio);
    whisper->hidden = floats(audio * 4);
    whisper->query = floats(audio);
    whisper->key = floats(audio);
    whisper->value = floats(audio);
    whisper->attended = floats(audio);
    for (int layer = 0; layer < whisper->decoder.count; layer++) {
        whisper->keys[layer] = floats(text);
        whisper->values[layer] = floats(text);
        whisper->audio_keys[layer] = floats(audio);
        whisper->audio_values[layer] = floats(audio);
    }
    whisper->logits = floats((size_t)whisper->embedding.rows);
    whisper->focus = floats((size_t)whisper->alignment_count * TEXT * AUDIO);
    whisper->cost = floats((size_t)TEXT * AUDIO);
    for (int bin = 0; bin < BINS; bin++) {
        for (int at = 0; at < WINDOW; at++) {
            float taper = 0.5f - 0.5f * cosf(2 * (float)M_PI * at / WINDOW);
            float angle = 2 * (float)M_PI * (bin * at % WINDOW) / WINDOW;
            whisper->cosines[bin * WINDOW + at] = taper * cosf(angle);
            whisper->sines[bin * WINDOW + at] = taper * sinf(angle);
        }
    }
}

typedef struct {
    Whisper *whisper;
    const float *samples;
    int count;
} Spectrum;

static float sample_at(const Spectrum *spectrum, int at) {
    if (at < 0) at = -at;
    return at < spectrum->count ? spectrum->samples[at] : 0;
}

static void mel_frame(void *context, int frame) {
    const Spectrum *spectrum = context;
    const Whisper *whisper = spectrum->whisper;
    float samples[WINDOW], power[BINS];
    for (int at = 0; at < WINDOW; at++) {
        samples[at] = sample_at(spectrum, frame * HOP - WINDOW / 2 + at);
    }
    for (int bin = 0; bin < BINS; bin++) {
        float real = dot(whisper->cosines + bin * WINDOW, samples, WINDOW);
        float imaginary = dot(whisper->sines + bin * WINDOW, samples, WINDOW);
        power[bin] = real * real + imaginary * imaginary;
    }
    for (int mel = 0; mel < MELS; mel++) {
        float energy = dot(whisper->filters.dense + mel * BINS, power, BINS);
        whisper->mel[frame * MELS + mel] = log10f(fmaxf(energy, 1e-10f));
    }
}

static void spectrogram(Whisper *whisper, const float *samples, int count) {
    Spectrum spectrum = {whisper, samples, count};
    parallel(&whisper->engine, FRAMES, mel_frame, &spectrum);
    float largest = -INFINITY;
    for (int at = 0; at < FRAMES * MELS; at++) largest = fmaxf(largest, whisper->mel[at]);
    for (int at = 0; at < FRAMES * MELS; at++) {
        whisper->mel[at] = (fmaxf(whisper->mel[at], largest - 8) + 4) / 4;
    }
}

static void gelu_all(float *values, size_t count) {
    for (size_t at = 0; at < count; at++) {
        values[at] *= 0.5f * (1 + erff(values[at] * 0.70710678f));
    }
}

static void convolve(Whisper *whisper, const Linear *conv, const float *input, int steps,
                     int stride, float *output) {
    int channels = conv->columns / TAPS, outputs = steps / stride;
    memset(whisper->windows, 0, (size_t)outputs * conv->columns * sizeof(float));
    for (int step = 0; step < outputs; step++) {
        for (int tap = 0; tap < TAPS; tap++) {
            int from = step * stride + tap - 1;
            if (from < 0 || from >= steps) continue;
            memcpy(whisper->windows + ((size_t)step * TAPS + tap) * channels,
                   input + (size_t)from * channels, channels * sizeof(float));
        }
    }
    apply(&whisper->engine, conv, whisper->windows, outputs, output);
    gelu_all(output, (size_t)outputs * conv->rows);
}

static float fast_exp(float value) {
    float scaled = (value < -80 ? -80 : value) * 1.44269504f;
    int whole = (int)scaled - 1;
    float part = (scaled - (float)whole) * 0.69314718f;
    float curve = 1 + part * (1 + part * (0.5f + part * (0.16666667f + part * (0.04166667f +
                  part * (0.00833333f + part * 0.00138889f)))));
    union {
        int32_t bits;
        float number;
    } power = {(whole + 127) << 23};
    return curve * power.number;
}

typedef struct {
    const float *query, *keys, *values;
    float *output, *focus;
    int heads, past, causal_from;
} Attending;

static void attend(void *context, int task) {
    const Attending *job = context;
    int token = task / job->heads, head = task % job->heads, width = job->heads * HEAD;
    int past = job->causal_from < 0 ? job->past : job->causal_from + token + 1;
    const float *query = job->query + (size_t)token * width + head * HEAD;
    const float *keys = job->keys + head * HEAD, *values = job->values + head * HEAD;
    float scores[AUDIO], largest = -INFINITY, total = 0, output[HEAD] = {0};
    for (int at = 0; at < past; at++) {
        scores[at] = dot(query, keys + (size_t)at * width, HEAD) * 0.125f;
        largest = fmaxf(largest, scores[at]);
    }
    for (int at = 0; at < past; at++) scores[at] = fast_exp(scores[at] - largest);
    for (int at = 0; at < past; at++) total += scores[at];
    for (int at = 0; at < past; at++) {
        float weight = scores[at] / total;
        const float *value = values + (size_t)at * width;
        for (int index = 0; index < HEAD; index++) output[index] += weight * value[index];
        if (job->focus) job->focus[(size_t)head * AUDIO + at] = weight;
    }
    memcpy(job->output + (size_t)token * width + head * HEAD, output, sizeof output);
}

static void normalize(const float *x, float *output, int count, int width,
                      const float *weight, const float *bias) {
    for (int token = 0; token < count; token++) {
        size_t at = (size_t)token * width;
        layer_norm(x + at, output + at, width, weight, bias, 1e-5f);
    }
}

static void add_all(float *target, const float *update, size_t count) {
    for (size_t at = 0; at < count; at++) target[at] += update[at];
}

static void feed_forward(Whisper *whisper, const Layer *layer, float *x, int count) {
    Engine *engine = &whisper->engine;
    int width = whisper->width;
    normalize(x, whisper->normed, count, width, layer->norm, layer->norm_bias);
    apply(engine, &layer->up, whisper->normed, count, whisper->hidden);
    gelu_all(whisper->hidden, (size_t)count * layer->up.rows);
    apply(engine, &layer->down, whisper->hidden, count, whisper->normed);
    add_all(x, whisper->normed, (size_t)count * width);
}

static void attention(Whisper *whisper, const Attention *attention, float *x, int count,
                      Attending job) {
    Engine *engine = &whisper->engine;
    apply(engine, &attention->query, whisper->normed, count, whisper->query);
    job.query = whisper->query;
    job.output = whisper->attended;
    job.heads = whisper->heads;
    parallel(engine, count * whisper->heads, attend, &job);
    apply(engine, &attention->output, whisper->attended, count, whisper->normed);
    add_all(x, whisper->normed, (size_t)count * whisper->width);
}

static void encode(Whisper *whisper) {
    Engine *engine = &whisper->engine;
    const Stack *stack = &whisper->encoder;
    int width = whisper->width;
    float *x = whisper->x;
    convolve(whisper, &whisper->first_conv, whisper->mel, FRAMES, 1, x);
    convolve(whisper, &whisper->second_conv, x, FRAMES, 2, x);
    add_all(x, stack->positions, (size_t)AUDIO * width);
    for (int index = 0; index < stack->count; index++) {
        const Layer *layer = &stack->layers[index];
        const Attention *self = &layer->self;
        normalize(x, whisper->normed, AUDIO, width, self->norm, self->norm_bias);
        apply(engine, &self->key, whisper->normed, AUDIO, whisper->key);
        apply(engine, &self->value, whisper->normed, AUDIO, whisper->value);
        Attending job = {.keys = whisper->key, .values = whisper->value, .past = AUDIO,
                         .causal_from = -1};
        attention(whisper, self, x, AUDIO, job);
        feed_forward(whisper, layer, x, AUDIO);
    }
    normalize(x, whisper->normed, AUDIO, width, stack->norm, stack->norm_bias);
    for (int index = 0; index < whisper->decoder.count; index++) {
        const Attention *cross = &whisper->decoder.layers[index].cross;
        apply(engine, &cross->key, whisper->normed, AUDIO, whisper->audio_keys[index]);
        apply(engine, &cross->value, whisper->normed, AUDIO, whisper->audio_values[index]);
    }
}

static void keep_focus(Whisper *whisper, int layer, int position, const float *focus) {
    for (int index = 0; index < whisper->alignment_count; index++) {
        if (whisper->alignment[index * 2] != layer) continue;
        int head = whisper->alignment[index * 2 + 1];
        memcpy(whisper->focus + ((size_t)index * TEXT + position) * AUDIO,
               focus + (size_t)head * AUDIO, AUDIO * sizeof(float));
    }
}

static void decode(Whisper *whisper, int32_t token, int position) {
    Engine *engine = &whisper->engine;
    const Stack *stack = &whisper->decoder;
    int width = whisper->width;
    float *x = whisper->x, *normed = whisper->normed;
    float focus[MAX_HEADS * AUDIO];
    size_t at = (size_t)position * width;
    embed(whisper->embedding.quantized, token, width, x);
    add_all(x, stack->positions + at, (size_t)width);
    for (int index = 0; index < stack->count; index++) {
        const Layer *layer = &stack->layers[index];
        const Attention *self = &layer->self, *cross = &layer->cross;
        normalize(x, normed, 1, width, self->norm, self->norm_bias);
        apply(engine, &self->key, normed, 1, whisper->keys[index] + at);
        apply(engine, &self->value, normed, 1, whisper->values[index] + at);
        Attending past = {.keys = whisper->keys[index], .values = whisper->values[index],
                          .causal_from = position};
        attention(whisper, self, x, 1, past);
        normalize(x, normed, 1, width, cross->norm, cross->norm_bias);
        Attending audio = {.keys = whisper->audio_keys[index],
                           .values = whisper->audio_values[index], .past = AUDIO,
                           .causal_from = -1, .focus = focus};
        attention(whisper, cross, x, 1, audio);
        keep_focus(whisper, index, position, focus);
        feed_forward(whisper, layer, x, 1);
    }
    normalize(x, normed, 1, width, stack->norm, stack->norm_bias);
}

static int32_t likeliest(const float *scores, int32_t from, int32_t until) {
    int32_t best = from;
    for (int32_t token = from; token < until; token++) {
        if (scores[token] > scores[best]) best = token;
    }
    return best;
}

static void score_tokens(Whisper *whisper) {
    apply(&whisper->engine, &whisper->embedding, whisper->normed, 1, whisper->logits);
}

static int32_t spoken_language(Whisper *whisper) {
    score_tokens(whisper);
    for (int32_t token = FIRST_LANGUAGE; token <= LAST_LANGUAGE; token++) {
        whisper->languages[token] += whisper->logits[token];
    }
    return likeliest(whisper->languages, FIRST_LANGUAGE, LAST_LANGUAGE + 1);
}

static int32_t next_token(Whisper *whisper, int first) {
    score_tokens(whisper);
    int32_t best = likeliest(whisper->logits, 0, END);
    return !first && whisper->logits[END] >= whisper->logits[best] ? END : best;
}

static float median(const float *row, int at, int frames) {
    float values[SMOOTH];
    for (int index = 0; index < SMOOTH; index++) {
        int from = at + index - SMOOTH / 2;
        float value = row[from < 0 ? 0 : from >= frames ? frames - 1 : from];
        int slot = index;
        for (; slot > 0 && values[slot - 1] > value; slot--) values[slot] = values[slot - 1];
        values[slot] = value;
    }
    return values[SMOOTH / 2];
}

static void add_costs(Whisper *whisper, int head, int first, int rows, int frames) {
    const float *focus = whisper->focus + (size_t)head * TEXT * AUDIO;
    float column[TEXT];
    for (int frame = 0; frame < frames; frame++) {
        float mean = 0, variance = 0;
        for (int row = 0; row < rows; row++) {
            column[row] = median(focus + (size_t)row * AUDIO, frame, frames);
            mean += column[row] / (float)rows;
        }
        for (int row = 0; row < rows; row++) {
            variance += (column[row] - mean) * (column[row] - mean) / (float)rows;
        }
        float factor = 1 / (sqrtf(variance) + 1e-9f);
        for (int row = first; row < rows; row++) {
            whisper->cost[(size_t)(row - first) * AUDIO + frame] -= (column[row] - mean) * factor;
        }
    }
}

static float cheapest_before(const float *cost, int row, int frame) {
    float stay = frame ? cost[(size_t)row * AUDIO + frame - 1] : INFINITY;
    float step = row ? cost[(size_t)(row - 1) * AUDIO + frame] : INFINITY;
    float both = row && frame ? cost[(size_t)(row - 1) * AUDIO + frame - 1] : INFINITY;
    return fminf(both, fminf(stay, step));
}

static void locate(Whisper *whisper, int first, int count, int frames, int32_t *millis) {
    float *cost = whisper->cost;
    memset(cost, 0, (size_t)(count + 1) * AUDIO * sizeof(float));
    for (int head = 0; head < whisper->alignment_count; head++) {
        add_costs(whisper, head, first, first + count + 1, frames);
    }
    for (int at = 1; at < (count + 1) * AUDIO; at++) {
        if (at % AUDIO < frames) cost[at] += cheapest_before(cost, at / AUDIO, at % AUDIO);
    }
    int row = count, frame = frames - 1;
    while (row > 0 || frame > 0) {
        if (row < count) millis[row] = frame * FRAME_MILLIS;
        float best = cheapest_before(cost, row, frame);
        int up = row && (!frame || cost[(size_t)(row - 1) * AUDIO + frame] == best);
        int diagonal = row && frame && cost[(size_t)(row - 1) * AUDIO + frame - 1] == best;
        if (diagonal || !up) frame--;
        if (diagonal || up) row--;
    }
    millis[0] = 0;
}

int whisper_transcribe(Whisper *whisper, const float *samples, int count,
                       const int32_t *prompt, int prompt_count, int32_t *tokens,
                       int32_t *millis) {
    int frames = (count + 2 * HOP - 1) / (2 * HOP);
    if (count < 1 || frames > AUDIO || prompt_count < 1) return 0;
    if (prompt_count + MAX_ANSWER > TEXT) return 0;
    spectrogram(whisper, samples, count);
    encode(whisper);
    for (int at = 0; at < prompt_count; at++) {
        int32_t token = prompt[at] == WHISPER_LANGUAGE ? spoken_language(whisper) : prompt[at];
        if (token < 0 || token >= whisper->embedding.rows) return 0;
        decode(whisper, token, at);
    }
    int found = 0;
    while (found < MAX_ANSWER) {
        int32_t token = next_token(whisper, found == 0);
        if (token == END) break;
        decode(whisper, token, prompt_count + found);
        tokens[found++] = token;
    }
    if (found) locate(whisper, prompt_count - 1, found, frames, millis);
    return found;
}

Whisper *whisper_open(const char *path, int threads) {
    Whisper *whisper = calloc(1, sizeof(Whisper));
    if (!open_engine(&whisper->engine, path) || !load(whisper)) {
        whisper_close(whisper);
        return NULL;
    }
    allocate(whisper);
    start_engine(&whisper->engine, (size_t)AUDIO * 4 * whisper->width, threads);
    return whisper;
}

void whisper_close(Whisper *whisper) {
    if (!whisper) return;
    float *buffers[] = {whisper->encoder.positions, whisper->decoder.positions,
                        whisper->first_conv.dense, whisper->second_conv.dense,
                        whisper->filters.dense, whisper->mel, whisper->windows, whisper->x,
                        whisper->normed, whisper->hidden, whisper->query, whisper->key,
                        whisper->value, whisper->attended, whisper->logits, whisper->focus,
                        whisper->cost};
    for (size_t index = 0; index < sizeof buffers / sizeof *buffers; index++) free(buffers[index]);
    for (int layer = 0; layer < MAX_LAYERS; layer++) {
        free(whisper->keys[layer]);
        free(whisper->values[layer]);
        free(whisper->audio_keys[layer]);
        free(whisper->audio_values[layer]);
    }
    close_engine(&whisper->engine);
    free(whisper);
}

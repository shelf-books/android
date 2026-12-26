// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#define PASTE(prefix, name) prefix##name
#define VARIANT_NAME(prefix, name) PASTE(prefix, name)
#define translator_open VARIANT_NAME(VARIANT, translator_open)
#define translator_close VARIANT_NAME(VARIANT, translator_close)
#define translator_translate VARIANT_NAME(VARIANT, translator_translate)

#include "translator.h"
#include "engine.h"

enum { MAX_LAYERS = 6, HEADS = 8, TOKENS = TRANSLATOR_TOKENS, HIDDEN = 1536 };
enum { END = 0, FIRST_PIECE = 2, LONGEST_FACTOR = 3, LONGEST_EXTRA = 16 };

typedef struct {
    const float *weight, *bias;
} Norm;

typedef struct {
    Linear query, key, value, output;
    Norm norm;
} Attention;

typedef struct {
    Linear up, down;
    Norm norm;
} FeedForward;

typedef struct {
    Attention self;
    FeedForward ffn;
} EncoderLayer;

typedef struct {
    Linear candidate, forget;
    Norm norm;
    Attention cross;
    FeedForward ffn;
} DecoderLayer;

struct Translator {
    Engine engine;
    Linear source, target;
    EncoderLayer encoder[MAX_LAYERS];
    DecoderLayer decoder[MAX_LAYERS];
    int encoder_count, decoder_count, width;

    float *x, *update, *hidden, *query, *key, *value, *attended, *logits;
    float *keys[MAX_LAYERS], *values[MAX_LAYERS], *states[MAX_LAYERS];
};

static int load_part(const Engine *engine, Linear *linear, const char *prefix,
                     const char *name, int columns, int rows) {
    char full[120];
    snprintf(full, sizeof full, "%s.%s", prefix, name);
    return load_sized(engine, linear, full, columns, rows);
}

static int load_scales(const Engine *engine, Norm *norm, const char *prefix, int width) {
    char full[120];
    snprintf(full, sizeof full, "%s.norm.weight", prefix);
    norm->weight = load_norm(engine, full, width);
    snprintf(full, sizeof full, "%s.norm.bias", prefix);
    norm->bias = load_norm(engine, full, width);
    return norm->weight && norm->bias;
}

static int load_attention(const Engine *engine, Attention *attention, const char *format,
                          int layer, int width) {
    char prefix[80];
    snprintf(prefix, sizeof prefix, format, layer);
    return load_part(engine, &attention->query, prefix, "query", width, width) &&
           load_part(engine, &attention->key, prefix, "key", width, width) &&
           load_part(engine, &attention->value, prefix, "value", width, width) &&
           load_part(engine, &attention->output, prefix, "output", width, width) &&
           load_scales(engine, &attention->norm, prefix, width);
}

static int load_ffn(const Engine *engine, FeedForward *ffn, const char *format, int layer,
                    int width) {
    char prefix[80];
    snprintf(prefix, sizeof prefix, format, layer);
    return load_part(engine, &ffn->up, prefix, "up", width, HIDDEN) &&
           load_part(engine, &ffn->down, prefix, "down", HIDDEN, width) &&
           load_scales(engine, &ffn->norm, prefix, width);
}

static int load_encoder(Translator *translator) {
    const Engine *engine = &translator->engine;
    int width = translator->width, index = 0;
    for (; index < MAX_LAYERS; index++) {
        EncoderLayer *layer = &translator->encoder[index];
        if (!load_attention(engine, &layer->self, "encoder.%d.self", index, width)) break;
        if (!load_ffn(engine, &layer->ffn, "encoder.%d.ffn", index, width)) return 0;
    }
    translator->encoder_count = index;
    return index > 0;
}

static int load_decoder(Translator *translator) {
    const Engine *engine = &translator->engine;
    int width = translator->width, index = 0;
    for (; index < MAX_LAYERS; index++) {
        DecoderLayer *layer = &translator->decoder[index];
        char prefix[80];
        snprintf(prefix, sizeof prefix, "decoder.%d.state", index);
        if (!load_part(engine, &layer->candidate, prefix, "candidate", width, width)) break;
        if (!load_part(engine, &layer->forget, prefix, "forget", width, width) ||
            !load_scales(engine, &layer->norm, prefix, width) ||
            !load_attention(engine, &layer->cross, "decoder.%d.cross", index, width) ||
            !load_ffn(engine, &layer->ffn, "decoder.%d.ffn", index, width)) {
            return 0;
        }
    }
    translator->decoder_count = index;
    return index > 0;
}

static int load(Translator *translator) {
    const Engine *engine = &translator->engine;
    if (!load_linear(engine, &translator->target, "target")) return 0;
    if (!load_linear(engine, &translator->source, "source")) {
        translator->source = translator->target;
    }
    int width = translator->width = translator->target.columns;
    return width % (HEADS * LANES) == 0 && width <= HIDDEN &&
           translator->source.columns == width && translator->target.rows > FIRST_PIECE &&
           translator->source.quantized && translator->target.quantized &&
           load_encoder(translator) && load_decoder(translator);
}

static void allocate(Translator *translator) {
    size_t size = (size_t)TOKENS * translator->width;
    assert(translator->width > 0 && translator->width % HEADS == 0);
    assert(translator->encoder_count > 0 && translator->encoder_count <= MAX_LAYERS);
    assert(translator->decoder_count > 0 && translator->decoder_count <= MAX_LAYERS);
    translator->x = floats(size);
    translator->update = floats(size);
    translator->hidden = floats((size_t)TOKENS * HIDDEN);
    translator->query = floats(size);
    translator->key = floats(size);
    translator->value = floats(size);
    translator->attended = floats(size);
    translator->logits = floats((size_t)translator->target.rows);
    for (int layer = 0; layer < translator->decoder_count; layer++) {
        translator->keys[layer] = floats(size);
        translator->values[layer] = floats(size);
        translator->states[layer] = floats((size_t)translator->width);
    }
}

static void add_position(float *x, int position, int width) {
    int half_width = width / 2;
    float step = logf(10000.0f) / (float)(half_width - 1);
    for (int index = 0; index < half_width; index++) {
        float angle = (float)position * expf(-step * (float)index);
        x[index] += sinf(angle);
        x[half_width + index] += cosf(angle);
    }
}

static void embed_token(const Linear *table, int32_t token, float *x) {
    assert(token >= 0 && token < table->rows);
    float scale = sqrtf((float)table->columns);
    embed(table->quantized, token, table->columns, x);
    for (int index = 0; index < table->columns; index++) x[index] *= scale;
}

static void add_update(Translator *translator, const Norm *norm, int count) {
    assert(count >= 1 && count <= TOKENS);
    int width = translator->width;
    add_all(translator->x, translator->update, (size_t)count * width);
    for (int token = 0; token < count; token++) {
        float *x = translator->x + (size_t)token * width;
        layer_norm(x, x, width, norm->weight, norm->bias, 1e-6f);
    }
}

typedef struct {
    const float *query, *keys, *values;
    float *output;
    int width, past;
} Attending;

static void attend(void *context, int task) {
    const Attending *job = context;
    int head = job->width / HEADS, offset = task % HEADS * head;
    size_t at = (size_t)(task / HEADS) * job->width + offset;
    float scores[TOKENS], *output = job->output + at;
    assert(job->past >= 1 && job->past <= TOKENS);
    float scale = 1.0f / sqrtf((float)head);
    for (int past = 0; past < job->past; past++) {
        const float *key = job->keys + (size_t)past * job->width + offset;
        scores[past] = dot(job->query + at, key, head) * scale;
    }
    float total = softmax(scores, job->past);
    memset(output, 0, (size_t)head * sizeof(float));
    for (int past = 0; past < job->past; past++) {
        const float *value = job->values + (size_t)past * job->width + offset;
        float weight = scores[past] / total;
        for (int index = 0; index < head; index++) output[index] += weight * value[index];
    }
}

static void attention(Translator *translator, const Attention *attention, const float *keys,
                      const float *values, int count, int past) {
    Engine *engine = &translator->engine;
    apply(engine, &attention->query, translator->x, count, translator->query);
    Attending job = {translator->query, keys, values, translator->attended,
                     translator->width, past};
    parallel(engine, count * HEADS, attend, &job);
    apply(engine, &attention->output, translator->attended, count, translator->update);
    add_update(translator, &attention->norm, count);
}

static void feed_forward(Translator *translator, const FeedForward *ffn, int count) {
    Engine *engine = &translator->engine;
    float *hidden = translator->hidden;
    apply(engine, &ffn->up, translator->x, count, hidden);
    for (int index = 0; index < count * HIDDEN; index++) hidden[index] = fmaxf(hidden[index], 0);
    apply(engine, &ffn->down, hidden, count, translator->update);
    add_update(translator, &ffn->norm, count);
}

static void encode(Translator *translator, const int32_t *tokens, int count) {
    Engine *engine = &translator->engine;
    int width = translator->width;
    for (int token = 0; token < count; token++) {
        float *x = translator->x + (size_t)token * width;
        embed_token(&translator->source, tokens[token], x);
        add_position(x, token, width);
    }
    for (int index = 0; index < translator->encoder_count; index++) {
        const EncoderLayer *layer = &translator->encoder[index];
        apply(engine, &layer->self.key, translator->x, count, translator->key);
        apply(engine, &layer->self.value, translator->x, count, translator->value);
        attention(translator, &layer->self, translator->key, translator->value, count, count);
        feed_forward(translator, &layer->ffn, count);
    }
    for (int index = 0; index < translator->decoder_count; index++) {
        const Attention *cross = &translator->decoder[index].cross;
        apply(engine, &cross->key, translator->x, count, translator->keys[index]);
        apply(engine, &cross->value, translator->x, count, translator->values[index]);
        memset(translator->states[index], 0, (size_t)width * sizeof(float));
    }
}

static void remember(Translator *translator, const DecoderLayer *layer, float *state) {
    Engine *engine = &translator->engine;
    float *candidate = translator->key, *forget = translator->value;
    apply(engine, &layer->candidate, translator->x, 1, candidate);
    apply(engine, &layer->forget, translator->x, 1, forget);
    for (int index = 0; index < translator->width; index++) {
        float keep = 1 / (1 + fast_exp(-forget[index]));
        state[index] = keep * state[index] + (1 - keep) * candidate[index];
        translator->update[index] = fmaxf(state[index], 0);
    }
    add_update(translator, &layer->norm, 1);
}

static int32_t decode(Translator *translator, int position, int source_count) {
    assert(position >= 0 && position < TOKENS);
    add_position(translator->x, position, translator->width);
    for (int index = 0; index < translator->decoder_count; index++) {
        const DecoderLayer *layer = &translator->decoder[index];
        remember(translator, layer, translator->states[index]);
        attention(translator, &layer->cross, translator->keys[index],
                  translator->values[index], 1, source_count);
        feed_forward(translator, &layer->ffn, 1);
    }
    float *logits = translator->logits;
    apply(&translator->engine, &translator->target, translator->x, 1, logits);
    int32_t best = likeliest(logits, FIRST_PIECE, translator->target.rows);
    return logits[END] >= logits[best] ? END : best;
}

int translator_translate(Translator *translator, const int32_t *source, int count,
                         int32_t *target) {
    if (count < 1 || count > TOKENS) return 0;
    for (int index = 0; index < count; index++) {
        if (source[index] < 0 || source[index] >= translator->source.rows) return 0;
    }
    encode(translator, source, count);
    memset(translator->x, 0, (size_t)translator->width * sizeof(float));
    int longest = LONGEST_FACTOR * count + LONGEST_EXTRA, found = 0;
    if (longest > TOKENS) longest = TOKENS;
    while (found < longest) {
        int32_t token = decode(translator, found, count);
        if (token == END) break;
        embed_token(&translator->target, token, translator->x);
        target[found++] = token;
    }
    assert(found <= TOKENS);
    return found;
}

Translator *translator_open(const char *path, int threads) {
    Translator *translator = calloc(1, sizeof(Translator));
    if (!open_engine(&translator->engine, path) || !load(translator)) {
        translator_close(translator);
        return NULL;
    }
    allocate(translator);
    start_engine(&translator->engine, (size_t)TOKENS * HIDDEN, threads);
    return translator;
}

void translator_close(Translator *translator) {
    if (!translator) return;
    float *buffers[] = {translator->x,     translator->update, translator->hidden,
                        translator->query, translator->key,    translator->value,
                        translator->attended, translator->logits};
    for (size_t index = 0; index < sizeof buffers / sizeof *buffers; index++) free(buffers[index]);
    for (int layer = 0; layer < MAX_LAYERS; layer++) {
        free(translator->keys[layer]);
        free(translator->values[layer]);
        free(translator->states[layer]);
    }
    close_engine(&translator->engine);
    free(translator);
}

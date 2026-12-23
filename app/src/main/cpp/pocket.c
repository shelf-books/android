#define PASTE(prefix, name) prefix##name
#define VARIANT_NAME(prefix, name) PASTE(prefix, name)
#define pocket_open VARIANT_NAME(VARIANT, pocket_open)
#define pocket_close VARIANT_NAME(VARIANT, pocket_close)
#define pocket_start VARIANT_NAME(VARIANT, pocket_start)
#define pocket_next VARIANT_NAME(VARIANT, pocket_next)

#include "pocket.h"
#include "engine.h"

enum { LATENT = 32, HEAD = 64 };
enum { UPSAMPLE = 16, MIMI_CONTEXT = 250, MIN_FRAMES = 6, MAX_LAYERS = 32, MAX_BLOCKS = 8 };
enum { FADE = 120, SCRATCH = 1 << 18, SPAN = 64, MAX_TOKENS = 512, GROWTH = 256 };

typedef struct {
    Linear in_proj, out_proj, up, down;
    const float *norm1, *norm1_bias, *norm2, *norm2_bias, *scale1, *scale2;
} Layer;

typedef struct {
    Layer layers[MAX_LAYERS];
    int count, width, heads, hidden, context, capacity, length;
    float *keys, *values;
    const Tensor *voice;
} Stack;

typedef struct {
    Linear first, second, modulation;
    const float *norm, *norm_bias;
} Block;

typedef struct {
    int in, out, kernel, stride, dilation, history;
    float *weight, *previous;
    const float *bias;
} Conv;

typedef struct {
    int in, out, kernel, stride;
    float *weight, *partial;
    const float *bias;
} ConvT;

typedef struct {
    Conv first, second;
} Residual;

struct Pocket {
    Engine engine;
    const char *config;
    uint64_t config_length;

    Stack flow;
    const uint8_t *embedding;
    Linear input_linear, out_eos, cond_embed, input_proj, final_modulation, final_linear;
    const float *bos, *mean, *deviation, *out_norm, *out_norm_bias;
    Block blocks[MAX_BLOCKS];
    int block_count;
    float time[512];

    Linear quantizer;
    float *upsample, *upsample_partial;
    Stack mimi;
    Conv head, tail;
    ConvT ups[3];
    Residual residuals[3];

    float latent[LATENT];
    int started, first, step, eos_step, after, max_frames, done, faded;
    uint64_t random;
    float temperature;

    float *x, *normed, *mixed, *attended, *hidden, *buffer, *left, *right, *rotations;
};

static int config_int(const Pocket *pocket, const char *section, const char *key) {
    const char *end = pocket->config + pocket->config_length;
    const char *at = pocket->config;
    size_t section_length = strlen(section), key_length = strlen(key);
    int inside = 0;
    while (at < end) {
        const char *line_end = memchr(at, '\n', (size_t)(end - at));
        if (!line_end) line_end = end;
        int indented = at < line_end && *at == ' ';
        if (!indented) {
            inside = (size_t)(line_end - at) > section_length &&
                     memcmp(at, section, section_length) == 0 && at[section_length] == ':';
        }
        const char *text = at;
        while (text < line_end && *text == ' ') text++;
        int matches = (size_t)(line_end - text) > key_length + 1 &&
                      memcmp(text, key, key_length) == 0 && text[key_length] == ':';
        if (inside && matches) return atoi(text + key_length + 1);
        at = line_end + 1;
    }
    return 0;
}

static float silu(float value) {
    return value / (1.0f + fast_exp(-value));
}

static float gelu(float value) {
    float inner = 0.7978845608f * (value + 0.044715f * value * value * value);
    return value / (1.0f + fast_exp(-2.0f * inner));
}

static float elu(float value) {
    float curve = fast_exp(value) - 1.0f;
    return value > 0 ? value : curve;
}

static void prepare_rotations(float *rotations, int position, int count) {
    for (int pair = 0; pair < HEAD / 2; pair++) {
        float frequency = expf(-logf(10000.0f) * 2.0f * pair / HEAD);
        for (int token = 0; token < count; token++) {
            float angle = (float)(position + token) * frequency;
            rotations[token * HEAD + pair * 2] = cosf(angle);
            rotations[token * HEAD + pair * 2 + 1] = sinf(angle);
        }
    }
}

static void rotate(float *restrict head, const float *restrict rotation) {
    for (int pair = 0; pair < HEAD / 2; pair++) {
        float cosine = rotation[pair * 2], sine = rotation[pair * 2 + 1];
        float real = head[pair * 2], imaginary = head[pair * 2 + 1];
        head[pair * 2] = real * cosine - imaginary * sine;
        head[pair * 2 + 1] = real * sine + imaginary * cosine;
    }
}

typedef struct {
    const Stack *stack;
    int layer, count, start;
    const float *mixed;
    float *output;
} Attention;

static void attend(void *context, int task) {
    const Attention *attention = context;
    const Stack *stack = attention->stack;
    int token = task / stack->heads, head = task % stack->heads;
    int position = attention->start + token;
    int first = stack->context ? position - stack->context + 1 : 0;
    if (first < 0) first = 0;
    const float *query = attention->mixed + (size_t)token * 3 * stack->width + head * HEAD;
    size_t layer = (size_t)attention->layer * stack->capacity * stack->width;
    float scores[4096];
    for (int past = first; past <= position; past++) {
        size_t at = layer + (size_t)(past % stack->capacity) * stack->width + head * HEAD;
        scores[past - first] = dot(query, stack->keys + at, HEAD) * 0.125f;
    }
    float total = softmax(scores, position - first + 1);
    float *output = attention->output + (size_t)token * stack->width + head * HEAD;
    memset(output, 0, HEAD * sizeof(float));
    for (int past = first; past <= position; past++) {
        size_t at = layer + (size_t)(past % stack->capacity) * stack->width + head * HEAD;
        float weight = scores[past - first] / total;
        for (int index = 0; index < HEAD; index++) {
            output[index] += weight * stack->values[at + index];
        }
    }
}

static void add_scaled(float *target, const float *update, const float *scale, int width,
                       int count) {
    for (int token = 0; token < count; token++) {
        for (int index = 0; index < width; index++) {
            float value = update[(size_t)token * width + index];
            target[(size_t)token * width + index] += scale ? scale[index] * value : value;
        }
    }
}

static void store(Stack *stack, int layer, float *mixed, const float *rotations, int count) {
    for (int token = 0; token < count; token++) {
        int position = stack->length + token;
        float *row = mixed + (size_t)token * 3 * stack->width;
        for (int head = 0; head < stack->heads; head++) {
            rotate(row + head * HEAD, rotations + token * HEAD);
            rotate(row + stack->width + head * HEAD, rotations + token * HEAD);
        }
        size_t at = ((size_t)layer * stack->capacity + position % stack->capacity) * stack->width;
        memcpy(stack->keys + at, row + stack->width, stack->width * sizeof(float));
        memcpy(stack->values + at, row + 2 * stack->width, stack->width * sizeof(float));
    }
}

static void forward(Pocket *pocket, Stack *stack, float *x, int count) {
    int width = stack->width;
    prepare_rotations(pocket->rotations, stack->length, count);
    for (int index = 0; index < stack->count; index++) {
        const Layer *layer = &stack->layers[index];
        for (int token = 0; token < count; token++) {
            layer_norm(x + (size_t)token * width, pocket->normed + (size_t)token * width, width,
                       layer->norm1, layer->norm1_bias, 1e-5f);
        }
        apply(&pocket->engine, &layer->in_proj, pocket->normed, count, pocket->mixed);
        store(stack, index, pocket->mixed, pocket->rotations, count);
        Attention attention = {stack, index, count, stack->length, pocket->mixed,
                               pocket->attended};
        parallel(&pocket->engine, count * stack->heads, attend, &attention);
        apply(&pocket->engine, &layer->out_proj, pocket->attended, count, pocket->normed);
        add_scaled(x, pocket->normed, layer->scale1, width, count);
        for (int token = 0; token < count; token++) {
            layer_norm(x + (size_t)token * width, pocket->normed + (size_t)token * width, width,
                       layer->norm2, layer->norm2_bias, 1e-5f);
        }
        apply(&pocket->engine, &layer->up, pocket->normed, count, pocket->hidden);
        size_t hidden = (size_t)count * stack->hidden;
        for (size_t at = 0; at < hidden; at++) pocket->hidden[at] = gelu(pocket->hidden[at]);
        apply(&pocket->engine, &layer->down, pocket->hidden, count, pocket->normed);
        add_scaled(x, pocket->normed, layer->scale2, width, count);
    }
    stack->length += count;
}

static int load_stack(const Pocket *pocket, Stack *stack, const char *prefix, int heads,
                      int context) {
    char format[160];
    stack->heads = heads;
    stack->context = context;
    for (int index = 0; index < MAX_LAYERS; index++) {
        Layer *layer = &stack->layers[index];
        snprintf(format, sizeof format, "%s.layers.%%d.self_attn.in_proj", prefix);
        if (!load_linearf(&pocket->engine, &layer->in_proj, format, index)) break;
        snprintf(format, sizeof format, "%s.layers.%%d.self_attn.out_proj", prefix);
        if (!load_linearf(&pocket->engine, &layer->out_proj, format, index)) return 0;
        snprintf(format, sizeof format, "%s.layers.%%d.linear1", prefix);
        if (!load_linearf(&pocket->engine, &layer->up, format, index)) return 0;
        snprintf(format, sizeof format, "%s.layers.%%d.linear2", prefix);
        if (!load_linearf(&pocket->engine, &layer->down, format, index)) return 0;
        const char *names[] = {"norm1.weight", "norm1.bias", "norm2.weight", "norm2.bias",
                               "layer_scale_1.scale", "layer_scale_2.scale"};
        const float **fields[] = {&layer->norm1, &layer->norm1_bias, &layer->norm2,
                                  &layer->norm2_bias, &layer->scale1, &layer->scale2};
        for (int field = 0; field < 6; field++) {
            snprintf(format, sizeof format, "%s.layers.%%d.%s", prefix, names[field]);
            *fields[field] = vector(&pocket->engine, format, index);
        }
        if (!layer->norm1 || !layer->norm2) return 0;
        stack->count = index + 1;
    }
    if (stack->count == 0) return 0;
    stack->width = stack->layers[0].out_proj.rows;
    stack->hidden = stack->layers[0].up.rows;
    return heads > 0 && stack->width == heads * HEAD;
}

static void reserve(Stack *stack, int capacity) {
    if (capacity <= stack->capacity) return;
    capacity = (capacity + GROWTH - 1) / GROWTH * GROWTH;
    size_t size = (size_t)stack->count * capacity * stack->width * sizeof(float);
    free(stack->keys);
    free(stack->values);
    stack->keys = malloc(size);
    stack->values = malloc(size);
    stack->capacity = capacity;
    stack->voice = NULL;
}

static void reorder_conv(const Tensor *tensor, Conv *conv) {
    float *raw = dense_copy(tensor);
    conv->kernel = (int)tensor->shape[0];
    conv->in = (int)tensor->shape[1];
    conv->out = (int)tensor->shape[2];
    conv->weight = malloc((size_t)conv->out * conv->kernel * conv->in * sizeof(float));
    for (int out = 0; out < conv->out; out++) {
        for (int in = 0; in < conv->in; in++) {
            for (int tap = 0; tap < conv->kernel; tap++) {
                conv->weight[((size_t)out * conv->kernel + tap) * conv->in + in] =
                    raw[((size_t)out * conv->in + in) * conv->kernel + tap];
            }
        }
    }
    free(raw);
}

static int load_conv(const Pocket *pocket, Conv *conv, const char *prefix, int stride,
                     int dilation) {
    char name[160];
    snprintf(name, sizeof name, "%s.conv.weight", prefix);
    const Tensor *weight = find(&pocket->engine, name);
    snprintf(name, sizeof name, "%s.conv.bias", prefix);
    const Tensor *bias = find(&pocket->engine, name);
    if (!weight || !bias) return 0;
    reorder_conv(weight, conv);
    conv->bias = (const float *)bias->data;
    conv->stride = stride;
    conv->dilation = dilation;
    conv->history = (conv->kernel - 1) * dilation + 1 - stride;
    conv->previous = calloc((size_t)(conv->history + 1) * conv->in, sizeof(float));
    return 1;
}

static int load_convt(const Pocket *pocket, ConvT *conv, int index, int stride) {
    const Tensor *weight = findf(&pocket->engine, "mimi.decoder.model.%d.convtr.weight", index);
    const Tensor *bias = findf(&pocket->engine, "mimi.decoder.model.%d.convtr.bias", index);
    if (!weight || !bias) return 0;
    float *raw = dense_copy(weight);
    conv->kernel = (int)weight->shape[0];
    conv->out = (int)weight->shape[1];
    conv->in = (int)weight->shape[2];
    conv->stride = stride;
    conv->bias = (const float *)bias->data;
    conv->weight = malloc((size_t)conv->kernel * conv->out * conv->in * sizeof(float));
    for (int in = 0; in < conv->in; in++) {
        for (int out = 0; out < conv->out; out++) {
            for (int tap = 0; tap < conv->kernel; tap++) {
                conv->weight[((size_t)tap * conv->out + out) * conv->in + in] =
                    raw[((size_t)in * conv->out + out) * conv->kernel + tap];
            }
        }
    }
    free(raw);
    conv->partial = calloc((size_t)(conv->kernel - stride) * conv->out, sizeof(float));
    return 1;
}

static void dot_tile(const float *weights, size_t weight_stride, const float *inputs,
                     size_t input_stride, int size, float (*sums)[LANES]) {
    Lanes totals[LANES][LANES] = {{{0}}};
    for (int index = 0; index + LANES <= size; index += LANES) {
        Lanes values[LANES];
        for (int step = 0; step < LANES; step++) values[step] = load_lanes(inputs + step * input_stride + index);
        for (int out = 0; out < LANES; out++) {
            Lanes weight = load_lanes(weights + out * weight_stride + index);
            for (int step = 0; step < LANES; step++) totals[out][step] += weight * values[step];
        }
    }
    for (int out = 0; out < LANES; out++) {
        for (int step = 0; step < LANES; step++) sums[out][step] += sum_of(totals[out][step]);
    }
}

typedef struct {
    const float *weights, *inputs;
    size_t weight_stride, input_stride;
    int size, outs, steps;
} Patch;

static void add_products(const Patch *patch, float (*sums)[LANES]) {
    if (patch->outs == LANES && patch->steps == LANES && patch->size % LANES == 0) {
        dot_tile(patch->weights, patch->weight_stride, patch->inputs, patch->input_stride,
                 patch->size, sums);
        return;
    }
    for (int out = 0; out < patch->outs; out++) {
        for (int step = 0; step < patch->steps; step++) {
            sums[out][step] += dot(patch->weights + out * patch->weight_stride,
                                   patch->inputs + step * patch->input_stride, patch->size);
        }
    }
}

static int at_most_lanes(int left) {
    return left < LANES ? left : LANES;
}

typedef struct {
    const void *conv;
    const float *input;
    float *output;
    int steps, spans;
} ConvJob;

static void conv_item(void *context, int item) {
    const ConvJob *job = context;
    const Conv *conv = job->conv;
    int first_out = item / job->spans * LANES, first = item % job->spans * SPAN;
    int last = first + SPAN < job->steps ? first + SPAN : job->steps;
    size_t kernel_size = (size_t)conv->kernel * conv->in;
    Patch patch = {.weight_stride = kernel_size, .input_stride = (size_t)conv->stride * conv->in,
                   .size = conv->in, .outs = at_most_lanes(conv->out - first_out)};
    for (int step = first; step < last; step += LANES) {
        float sums[LANES][LANES] = {{0}};
        patch.steps = at_most_lanes(last - step);
        for (int tap = 0; tap < conv->kernel; tap++) {
            patch.weights = conv->weight + first_out * kernel_size + (size_t)tap * conv->in;
            patch.inputs =
                job->input + (size_t)(step * conv->stride + tap * conv->dilation) * conv->in;
            add_products(&patch, sums);
        }
        for (int row = 0; row < patch.steps; row++) {
            float *output = job->output + (size_t)(step + row) * conv->out + first_out;
            const float *bias = conv->bias + first_out;
            for (int out = 0; out < patch.outs; out++) output[out] = sums[out][row] + bias[out];
        }
    }
}

static int conv_forward(Pocket *pocket, Conv *conv, const float *input, int steps,
                        float *output) {
    size_t history = (size_t)conv->history * conv->in;
    memcpy(pocket->buffer, conv->previous, history * sizeof(float));
    memcpy(pocket->buffer + history, input, (size_t)steps * conv->in * sizeof(float));
    int outputs = steps / conv->stride, spans = (outputs + SPAN - 1) / SPAN;
    ConvJob job = {conv, pocket->buffer, output, outputs, spans};
    parallel(&pocket->engine, (conv->out + LANES - 1) / LANES * spans, conv_item, &job);
    memcpy(conv->previous, pocket->buffer + (size_t)steps * conv->in, history * sizeof(float));
    return outputs;
}

static void convt_item(void *context, int item) {
    const ConvJob *job = context;
    const ConvT *conv = job->conv;
    int first_out = item * LANES;
    Patch patch = {.weight_stride = conv->in, .input_stride = conv->in, .size = conv->in,
                   .outs = at_most_lanes(conv->out - first_out)};
    for (int step = 0; step < job->steps; step += LANES) {
        patch.steps = at_most_lanes(job->steps - step);
        patch.inputs = job->input + (size_t)step * conv->in;
        for (int tap = 0; tap < conv->kernel; tap++) {
            float sums[LANES][LANES] = {{0}};
            patch.weights = conv->weight + ((size_t)tap * conv->out + first_out) * conv->in;
            add_products(&patch, sums);
            for (int row = 0; row < patch.steps; row++) {
                size_t at = (size_t)((step + row) * conv->stride + tap) * conv->out + first_out;
                for (int out = 0; out < patch.outs; out++) job->output[at + out] += sums[out][row];
            }
        }
    }
}

static int convt_forward(Pocket *pocket, ConvT *conv, const float *input, int steps,
                         float *output) {
    int length = steps * conv->stride, tail = conv->kernel - conv->stride;
    for (int at = 0; at < length + tail; at++) {
        memcpy(output + (size_t)at * conv->out, conv->bias, conv->out * sizeof(float));
    }
    ConvJob job = {conv, input, output, steps, 1};
    parallel(&pocket->engine, (conv->out + LANES - 1) / LANES, convt_item, &job);
    for (int at = 0; at < tail * conv->out; at++) output[at] += conv->partial[at];
    for (int at = 0; at < tail; at++) {
        for (int out = 0; out < conv->out; out++) {
            conv->partial[at * conv->out + out] =
                output[(size_t)(length + at) * conv->out + out] - conv->bias[out];
        }
    }
    return length;
}

static void elu_all(float *values, size_t count) {
    for (size_t index = 0; index < count; index++) values[index] = elu(values[index]);
}

static int residual_forward(Pocket *pocket, Residual *residual, float *x, int steps) {
    int width = residual->first.in;
    size_t size = (size_t)steps * width;
    float *activated = pocket->hidden;
    memcpy(activated, x, size * sizeof(float));
    elu_all(activated, size);
    conv_forward(pocket, &residual->first, activated, steps, pocket->mixed);
    elu_all(pocket->mixed, (size_t)steps * residual->first.out);
    conv_forward(pocket, &residual->second, pocket->mixed, steps, activated);
    for (size_t index = 0; index < size; index++) x[index] += activated[index];
    return steps;
}

static void decode(Pocket *pocket, const float *latent, float *samples) {
    float scaled[LATENT], embedded[512];
    for (int index = 0; index < LATENT; index++) {
        scaled[index] = latent[index] * pocket->deviation[index] + pocket->mean[index];
    }
    apply(&pocket->engine, &pocket->quantizer, scaled, 1, embedded);
    int width = pocket->quantizer.rows;
    float *x = pocket->left;
    for (int tap = 0; tap < 2 * UPSAMPLE; tap++) {
        for (int channel = 0; channel < width; channel++) {
            float value = embedded[channel] * pocket->upsample[channel * 2 * UPSAMPLE + tap];
            if (tap < UPSAMPLE) x[tap * width + channel] = value +
                                    pocket->upsample_partial[tap * width + channel];
            else pocket->upsample_partial[(tap - UPSAMPLE) * width + channel] = value;
        }
    }
    forward(pocket, &pocket->mimi, x, UPSAMPLE);
    int steps = conv_forward(pocket, &pocket->head, x, UPSAMPLE, pocket->right);
    float *current = pocket->right, *other = pocket->left;
    for (int stage = 0; stage < 3; stage++) {
        elu_all(current, (size_t)steps * pocket->ups[stage].in);
        steps = convt_forward(pocket, &pocket->ups[stage], current, steps, other);
        residual_forward(pocket, &pocket->residuals[stage], other, steps);
        float *swap = current;
        current = other;
        other = swap;
    }
    elu_all(current, (size_t)steps * pocket->tail.in);
    conv_forward(pocket, &pocket->tail, current, steps, samples);
    if (pocket->faded) return;
    for (int index = 0; index < FADE; index++) samples[index] *= (float)index / (FADE - 1);
    pocket->faded = 1;
}

static void time_embedding(Pocket *pocket, int index, float time, float *output) {
    const float *frequencies = vector(&pocket->engine, "flow_lm.flow_net.time_embed.%d.freqs", index);
    const float *alpha = vector(&pocket->engine, "flow_lm.flow_net.time_embed.%d.mlp.3.alpha", index);
    Linear first = {0}, second = {0};
    load_linearf(&pocket->engine, &first, "flow_lm.flow_net.time_embed.%d.mlp.0", index);
    load_linearf(&pocket->engine, &second, "flow_lm.flow_net.time_embed.%d.mlp.2", index);
    float embedding[256], hidden[512];
    for (int at = 0; at < 128; at++) {
        embedding[at] = cosf(time * frequencies[at]);
        embedding[at + 128] = sinf(time * frequencies[at]);
    }
    apply(&pocket->engine, &first, embedding, 1, hidden);
    for (int at = 0; at < 512; at++) hidden[at] = silu(hidden[at]);
    apply(&pocket->engine, &second, hidden, 1, output);
    float mean = 0, variance = 0;
    for (int at = 0; at < 512; at++) mean += output[at];
    mean /= 512;
    for (int at = 0; at < 512; at++) variance += (output[at] - mean) * (output[at] - mean);
    float factor = 1.0f / sqrtf(variance / 511 + 1e-5f);
    for (int at = 0; at < 512; at++) output[at] *= alpha[at] * factor;
    free(first.dense);
    free(second.dense);
}

static int load_flow(Pocket *pocket) {
    int heads = config_int(pocket, "flow_lm", "num_heads");
    if (!load_stack(pocket, &pocket->flow, "flow_lm.transformer", heads, 0)) return 0;
    const Tensor *embedding = find(&pocket->engine, "flow_lm.conditioner.embed.weight");
    if (!embedding || embedding->type != TYPE_Q8_0) return 0;
    if (find(&pocket->engine, "flow_lm.z_proj.weight")) return 0;
    pocket->embedding = embedding->data;
    int loaded = load_linear(&pocket->engine, &pocket->input_linear, "flow_lm.input_linear") &&
                 load_linear(&pocket->engine, &pocket->out_eos, "flow_lm.out_eos") &&
                 load_linear(&pocket->engine, &pocket->cond_embed, "flow_lm.flow_net.cond_embed") &&
                 load_linear(&pocket->engine, &pocket->input_proj, "flow_lm.flow_net.input_proj") &&
                 load_linear(&pocket->engine, &pocket->final_modulation,
                             "flow_lm.flow_net.final_layer.adaLN_modulation.1") &&
                 load_linear(&pocket->engine, &pocket->final_linear, "flow_lm.flow_net.final_layer.linear");
    pocket->bos = vector(&pocket->engine, "flow_lm.bos_emb", 0);
    pocket->mean = vector(&pocket->engine, "flow_lm.emb_mean", 0);
    pocket->deviation = vector(&pocket->engine, "flow_lm.emb_std", 0);
    pocket->out_norm = vector(&pocket->engine, "flow_lm.out_norm.weight", 0);
    pocket->out_norm_bias = vector(&pocket->engine, "flow_lm.out_norm.bias", 0);
    for (int index = 0; index < MAX_BLOCKS; index++) {
        Block *block = &pocket->blocks[index];
        const char *prefix = "flow_lm.flow_net.res_blocks.%d";
        char format[120];
        snprintf(format, sizeof format, "%s.mlp.0", prefix);
        if (!load_linearf(&pocket->engine, &block->first, format, index)) break;
        snprintf(format, sizeof format, "%s.mlp.2", prefix);
        load_linearf(&pocket->engine, &block->second, format, index);
        snprintf(format, sizeof format, "%s.adaLN_modulation.1", prefix);
        load_linearf(&pocket->engine, &block->modulation, format, index);
        block->norm = vector(&pocket->engine, "flow_lm.flow_net.res_blocks.%d.in_ln.weight", index);
        block->norm_bias = vector(&pocket->engine, "flow_lm.flow_net.res_blocks.%d.in_ln.bias", index);
        pocket->block_count = index + 1;
    }
    if (!loaded || !pocket->bos || !pocket->mean || !pocket->deviation || !pocket->out_norm) {
        return 0;
    }
    if (pocket->block_count == 0 || pocket->cond_embed.rows != 512) return 0;
    return 1;
}

static void load_time(Pocket *pocket) {
    float start[512], end[512];
    time_embedding(pocket, 0, 0.0f, start);
    time_embedding(pocket, 1, 1.0f, end);
    for (int at = 0; at < 512; at++) pocket->time[at] = (start[at] + end[at]) / 2;
}

static int load_mimi(Pocket *pocket) {
    int heads = config_int(pocket, "mimi", "num_heads");
    if (!load_stack(pocket, &pocket->mimi, "mimi.decoder_tf", heads, MIMI_CONTEXT)) return 0;
    reserve(&pocket->mimi, MIMI_CONTEXT + UPSAMPLE);
    const Tensor *quantizer = find(&pocket->engine, "mimi.quantizer.output_proj.weight");
    const Tensor *upsample = find(&pocket->engine, "mimi.upsample.convtr.convtr.weight");
    if (!quantizer || !upsample || upsample->shape[0] != 2 * UPSAMPLE) return 0;
    pocket->quantizer.columns = (int)quantizer->shape[1];
    pocket->quantizer.rows = (int)quantizer->shape[2];
    pocket->quantizer.dense = dense_copy(quantizer);
    pocket->upsample = dense_copy(upsample);
    pocket->upsample_partial = calloc((size_t)UPSAMPLE * pocket->quantizer.rows, sizeof(float));
    static const int strides[] = {6, 5, 4};
    int loaded = load_conv(pocket, &pocket->head, "mimi.decoder.model.0", 1, 1) &&
                 load_conv(pocket, &pocket->tail, "mimi.decoder.model.11", 1, 1);
    for (int stage = 0; loaded && stage < 3; stage++) {
        char prefix[80];
        loaded = load_convt(pocket, &pocket->ups[stage], 2 + stage * 3, strides[stage]);
        snprintf(prefix, sizeof prefix, "mimi.decoder.model.%d.block.1", 3 + stage * 3);
        loaded = loaded && load_conv(pocket, &pocket->residuals[stage].first, prefix, 1, 1);
        snprintf(prefix, sizeof prefix, "mimi.decoder.model.%d.block.3", 3 + stage * 3);
        loaded = loaded && load_conv(pocket, &pocket->residuals[stage].second, prefix, 1, 1);
    }
    return loaded && pocket->quantizer.columns == LATENT;
}

static size_t allocate(Pocket *pocket) {
    int width = pocket->flow.width > 1024 ? pocket->flow.width : 1024;
    size_t tokens = MAX_TOKENS;
    pocket->rotations = calloc(tokens * HEAD, sizeof(float));
    pocket->x = calloc(tokens * width, sizeof(float));
    pocket->normed = calloc(tokens * width, sizeof(float));
    pocket->attended = calloc(tokens * width, sizeof(float));
    pocket->mixed = calloc(SCRATCH > tokens * 3 * width ? SCRATCH : tokens * 3 * width, 4);
    pocket->hidden = calloc(SCRATCH > tokens * 4 * width ? SCRATCH : tokens * 4 * width, 4);
    pocket->buffer = calloc(SCRATCH, sizeof(float));
    pocket->left = calloc(SCRATCH, sizeof(float));
    pocket->right = calloc(SCRATCH, sizeof(float));
    return tokens * 4 * width;
}

Pocket *pocket_open(const char *path, int threads) {
    Pocket *pocket = calloc(1, sizeof(Pocket));
    int loaded = open_engine(&pocket->engine, path);
    if (loaded) {
        pocket->config = setting(&pocket->engine, "pocket.config", &pocket->config_length);
    }
    if (!pocket->config || !load_flow(pocket) || !load_mimi(pocket)) {
        pocket_close(pocket);
        return NULL;
    }
    start_engine(&pocket->engine, allocate(pocket), threads);
    load_time(pocket);
    return pocket;
}

static void free_stack(Stack *stack) {
    for (int index = 0; index < stack->count; index++) {
        Layer *layer = &stack->layers[index];
        free(layer->in_proj.dense);
        free(layer->out_proj.dense);
        free(layer->up.dense);
        free(layer->down.dense);
    }
    free(stack->keys);
    free(stack->values);
}

static void free_conv(Conv *conv) {
    free(conv->weight);
    free(conv->previous);
}

void pocket_close(Pocket *pocket) {
    if (!pocket) return;
    free_stack(&pocket->flow);
    free_stack(&pocket->mimi);
    Linear *linears[] = {&pocket->input_linear,    &pocket->out_eos,
                         &pocket->cond_embed,      &pocket->input_proj,
                         &pocket->final_modulation, &pocket->final_linear,
                         &pocket->quantizer};
    for (size_t index = 0; index < sizeof linears / sizeof *linears; index++) {
        free(linears[index]->dense);
    }
    for (int index = 0; index < pocket->block_count; index++) {
        free(pocket->blocks[index].first.dense);
        free(pocket->blocks[index].second.dense);
        free(pocket->blocks[index].modulation.dense);
    }
    free_conv(&pocket->head);
    free_conv(&pocket->tail);
    for (int stage = 0; stage < 3; stage++) {
        free(pocket->ups[stage].weight);
        free(pocket->ups[stage].partial);
        free_conv(&pocket->residuals[stage].first);
        free_conv(&pocket->residuals[stage].second);
    }
    float *buffers[] = {pocket->upsample, pocket->upsample_partial, pocket->x,
                        pocket->normed,   pocket->attended,         pocket->mixed,
                        pocket->hidden,   pocket->buffer,           pocket->left,
                        pocket->right,    pocket->rotations};
    for (size_t index = 0; index < sizeof buffers / sizeof *buffers; index++) free(buffers[index]);
    close_engine(&pocket->engine);
    free(pocket);
}

static int load_voice(Pocket *pocket, const char *voice, int extra) {
    Stack *flow = &pocket->flow;
    char format[160];
    snprintf(format, sizeof format, "voice.%s.%%d.offset", voice);
    const Tensor *offset = findf(&pocket->engine, format, 0);
    if (!offset) return 0;
    int length;
    memcpy(&length, offset->data, 4);
    reserve(flow, length + extra);
    flow->length = length;
    if (flow->voice == offset) return 1;
    flow->voice = NULL;
    for (int layer = 0; layer < flow->count; layer++) {
        snprintf(format, sizeof format, "voice.%s.%%d.cache", voice);
        const Tensor *cache = findf(&pocket->engine, format, layer);
        if (!cache || cache->type != TYPE_F16 || cache->shape[2] < length) return 0;
        size_t plane = (size_t)cache->shape[2] * flow->width;
        size_t at = (size_t)layer * flow->capacity * flow->width;
        for (size_t index = 0; index < (size_t)length * flow->width; index++) {
            flow->keys[at + index] = half(cache->data + index * 2);
            flow->values[at + index] = half(cache->data + (plane + index) * 2);
        }
    }
    flow->voice = offset;
    return 1;
}

static void reset_mimi(Pocket *pocket) {
    pocket->mimi.length = 0;
    memset(pocket->upsample_partial, 0, (size_t)UPSAMPLE * pocket->quantizer.rows * 4);
    Conv *convs[] = {&pocket->head,
                     &pocket->tail,
                     &pocket->residuals[0].first,
                     &pocket->residuals[0].second,
                     &pocket->residuals[1].first,
                     &pocket->residuals[1].second,
                     &pocket->residuals[2].first,
                     &pocket->residuals[2].second};
    for (size_t index = 0; index < sizeof convs / sizeof *convs; index++) {
        memset(convs[index]->previous, 0, (size_t)convs[index]->history * convs[index]->in * 4);
    }
    for (int stage = 0; stage < 3; stage++) {
        ConvT *conv = &pocket->ups[stage];
        memset(conv->partial, 0, (size_t)(conv->kernel - conv->stride) * conv->out * 4);
    }
    pocket->faded = 0;
}

int pocket_start(Pocket *pocket, const char *voice, const int32_t *tokens, int count,
                 int frames_after_eos, float temperature, uint64_t seed) {
    if (count < 1 || count > MAX_TOKENS) return 0;
    int frames = (int)ceilf(((float)count / 3.0f + 2.0f) * 12.5f);
    if (!load_voice(pocket, voice, count + frames + 1)) return 0;
    for (int token = 0; token < count; token++) {
        embed(pocket->embedding, tokens[token], pocket->flow.width,
              pocket->x + (size_t)token * pocket->flow.width);
    }
    forward(pocket, &pocket->flow, pocket->x, count);
    reset_mimi(pocket);
    pocket->first = 1;
    pocket->step = 0;
    pocket->eos_step = -1;
    pocket->after = frames_after_eos;
    pocket->max_frames = frames;
    pocket->done = 0;
    pocket->temperature = temperature;
    pocket->random = seed * 0x9E3779B97F4A7C15ull + 1;
    pocket->started = 1;
    return 1;
}

static float uniform(Pocket *pocket) {
    pocket->random ^= pocket->random >> 12;
    pocket->random ^= pocket->random << 25;
    pocket->random ^= pocket->random >> 27;
    uint64_t value = pocket->random * 0x2545F4914F6CDD1Dull;
    return ((float)(value >> 40) + 0.5f) / 16777216.0f;
}

static float gaussian(Pocket *pocket) {
    float radius = sqrtf(-2.0f * logf(uniform(pocket)));
    return radius * cosf(6.2831853f * uniform(pocket));
}

static void flow_head(Pocket *pocket, const float *condition, const float *noise, float *out) {
    float y[512], activated[512], x[512], normed[512], hidden[512], modulation[1536];
    apply(&pocket->engine, &pocket->cond_embed, condition, 1, y);
    for (int at = 0; at < 512; at++) {
        y[at] += pocket->time[at];
        activated[at] = silu(y[at]);
    }
    apply(&pocket->engine, &pocket->input_proj, noise, 1, x);
    for (int index = 0; index < pocket->block_count; index++) {
        const Block *block = &pocket->blocks[index];
        apply(&pocket->engine, &block->modulation, activated, 1, modulation);
        layer_norm(x, normed, 512, block->norm, block->norm_bias, 1e-6f);
        for (int at = 0; at < 512; at++) {
            normed[at] = normed[at] * (1 + modulation[512 + at]) + modulation[at];
        }
        apply(&pocket->engine, &block->first, normed, 1, hidden);
        for (int at = 0; at < 512; at++) hidden[at] = silu(hidden[at]);
        apply(&pocket->engine, &block->second, hidden, 1, normed);
        for (int at = 0; at < 512; at++) x[at] += modulation[1024 + at] * normed[at];
    }
    apply(&pocket->engine, &pocket->final_modulation, activated, 1, modulation);
    layer_norm(x, normed, 512, NULL, NULL, 1e-6f);
    for (int at = 0; at < 512; at++) {
        normed[at] = normed[at] * (1 + modulation[512 + at]) + modulation[at];
    }
    apply(&pocket->engine, &pocket->final_linear, normed, 1, out);
}

int pocket_next(Pocket *pocket, float *samples) {
    if (!pocket->started || pocket->done || pocket->step >= pocket->max_frames) return 0;
    const float *input = pocket->first ? pocket->bos : pocket->latent;
    float *x = pocket->x, condition[1024], eos, noise[LATENT], flow[LATENT];
    apply(&pocket->engine, &pocket->input_linear, input, 1, x);
    forward(pocket, &pocket->flow, x, 1);
    layer_norm(x, condition, pocket->flow.width, pocket->out_norm, pocket->out_norm_bias, 1e-5f);
    apply(&pocket->engine, &pocket->out_eos, condition, 1, &eos);
    int step = pocket->step;
    if (eos > -4.0f && pocket->eos_step < 0 && step >= MIN_FRAMES) pocket->eos_step = step;
    if (pocket->eos_step >= 0 && step >= pocket->eos_step + pocket->after) {
        pocket->done = 1;
        return 0;
    }
    float deviation = sqrtf(pocket->temperature);
    for (int at = 0; at < LATENT; at++) noise[at] = gaussian(pocket) * deviation;
    flow_head(pocket, condition, noise, flow);
    for (int at = 0; at < LATENT; at++) pocket->latent[at] = noise[at] + flow[at];
    pocket->first = 0;
    pocket->step++;
    decode(pocket, pocket->latent, samples);
    return POCKET_FRAME;
}

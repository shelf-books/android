// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#pragma once

#include "pool.h"

#include <assert.h>
#include <fcntl.h>
#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

enum { TYPE_F32 = 0, TYPE_F16 = 1, TYPE_Q8_0 = 8, TYPE_I8 = 24, TYPE_I32 = 26 };
enum { CHUNKS_PER_THREAD = 8, SMALL_PRODUCT = 1 << 15 };
enum { QBLOCK = 32, Q8_BYTES = 34, LANES = 4, MAX_TENSORS = 4096 };

typedef struct {
    const char *name;
    int name_length;
    int type;
    int64_t shape[4];
    const uint8_t *data;
    float *dense;
} Tensor;

typedef struct {
    float scale;
    int8_t values[QBLOCK];
} Quant;

typedef struct {
    int rows, columns;
    const uint8_t *quantized;
    float *dense;
    const float *bias;
} Linear;

typedef struct {
    uint8_t *file;
    size_t file_size;
    Tensor *tensors;
    int tensor_count;
    Pool pool;
    Quant *quants;
} Engine;

typedef struct {
    const uint8_t *at, *end;
    int broken;
} Reader;

static const uint8_t *take(Reader *reader, uint64_t size) {
    const uint8_t *start = reader->at;
    assert(start <= reader->end);
    if (reader->broken || size > (uint64_t)(reader->end - start)) {
        reader->broken = 1;
        return NULL;
    }
    reader->at += size;
    return start;
}

static uint32_t read_u32(Reader *reader) {
    uint32_t value = 0;
    const uint8_t *bytes = take(reader, 4);
    if (bytes) memcpy(&value, bytes, 4);
    return value;
}

static uint64_t read_u64(Reader *reader) {
    uint64_t value = 0;
    const uint8_t *bytes = take(reader, 8);
    if (bytes) memcpy(&value, bytes, 8);
    return value;
}

static void skip_plain(Reader *reader, uint32_t type) {
    static const int sizes[] = {1, 1, 2, 2, 4, 4, 4, 1, 0, 0, 8, 8, 8};
    if (type >= sizeof sizes / sizeof *sizes || type == 9) reader->broken = 1;
    else take(reader, type == 8 ? read_u64(reader) : (uint64_t)sizes[type]);
}

static void skip_value(Reader *reader, uint32_t type) {
    if (type != 9) return skip_plain(reader, type);
    uint32_t item_type = read_u32(reader);
    uint64_t count = read_u64(reader);
    for (uint64_t index = 0; index < count && !reader->broken; index++) {
        skip_plain(reader, item_type);
    }
}

static int key_is(const char *key, uint64_t length, const char *wanted) {
    return key && length == strlen(wanted) && memcmp(key, wanted, length) == 0;
}

static int64_t elements(const Tensor *tensor) {
    return tensor->shape[0] * tensor->shape[1] * tensor->shape[2] * tensor->shape[3];
}

static uint64_t bytes_of(const Tensor *tensor) {
    uint64_t count = (uint64_t)elements(tensor);
    if (tensor->type == TYPE_Q8_0) return count / QBLOCK * Q8_BYTES;
    if (tensor->type == TYPE_I8) return count;
    return count * (tensor->type == TYPE_F16 ? 2 : 4);
}

static int is_known(const Tensor *tensor) {
    int type = tensor->type;
    if (type == TYPE_Q8_0) return tensor->shape[0] % QBLOCK == 0;
    return type == TYPE_F32 || type == TYPE_F16 || type == TYPE_I8 || type == TYPE_I32;
}

static uint64_t read_tensor(Reader *reader, Tensor *tensor) {
    uint64_t length = read_u64(reader), limit = (uint64_t)(reader->end - reader->at);
    tensor->name = (const char *)take(reader, length);
    tensor->name_length = (int)length;
    uint32_t dimensions = read_u32(reader);
    if (dimensions > 4) reader->broken = 1;
    for (uint32_t dimension = 0; dimension < 4; dimension++) {
        uint64_t size = dimension < dimensions ? read_u64(reader) : 1;
        if (size == 0 || size > limit) reader->broken = 1;
        else limit /= size;
        tensor->shape[dimension] = (int64_t)size;
    }
    tensor->type = (int)read_u32(reader);
    if (!is_known(tensor)) reader->broken = 1;
    return read_u64(reader);
}

static int parse(Engine *engine) {
    Reader reader = {engine->file, engine->file + engine->file_size, 0};
    const uint8_t *magic = take(&reader, 8);
    if (!magic || memcmp(magic, "GGUF", 4) != 0) return 0;
    uint64_t tensor_count = read_u64(&reader);
    uint64_t setting_count = read_u64(&reader);
    uint64_t alignment = 32;
    for (uint64_t index = 0; index < setting_count && !reader.broken; index++) {
        uint64_t length = read_u64(&reader);
        const char *key = (const char *)take(&reader, length);
        uint32_t type = read_u32(&reader);
        if (type == 4 && key_is(key, length, "general.alignment")) {
            alignment = read_u32(&reader);
        } else {
            skip_value(&reader, type);
        }
    }
    if (reader.broken || alignment < 4 || tensor_count > MAX_TENSORS) return 0;
    engine->tensors = calloc(tensor_count, sizeof(Tensor));
    uint64_t offsets[MAX_TENSORS];
    for (uint64_t index = 0; index < tensor_count; index++) {
        offsets[index] = read_tensor(&reader, &engine->tensors[index]);
    }
    uint64_t header = (uint64_t)(reader.at - engine->file);
    uint64_t data = (header + alignment - 1) / alignment * alignment;
    if (reader.broken || data > engine->file_size) return 0;
    uint64_t size = engine->file_size - data;
    for (uint64_t index = 0; index < tensor_count; index++) {
        Tensor *tensor = &engine->tensors[index];
        if (offsets[index] % 4 || offsets[index] > size) return 0;
        if (bytes_of(tensor) > size - offsets[index]) return 0;
        tensor->data = engine->file + data + offsets[index];
        assert(tensor->data + bytes_of(tensor) <= engine->file + engine->file_size);
    }
    engine->tensor_count = (int)tensor_count;
    return 1;
}

static const char *setting(const Engine *engine, const char *wanted, uint64_t *size) {
    Reader reader = {engine->file + 16, engine->file + engine->file_size, 0};
    uint64_t count = read_u64(&reader);
    for (uint64_t index = 0; index < count && !reader.broken; index++) {
        uint64_t length = read_u64(&reader);
        const char *key = (const char *)take(&reader, length);
        uint32_t type = read_u32(&reader);
        if (type == 8 && key_is(key, length, wanted)) {
            *size = read_u64(&reader);
            return (const char *)take(&reader, *size);
        }
        skip_value(&reader, type);
    }
    return NULL;
}

static Tensor *find(const Engine *engine, const char *name) {
    int length = (int)strlen(name);
    for (int index = 0; index < engine->tensor_count; index++) {
        Tensor *tensor = &engine->tensors[index];
        if (tensor->name_length == length && memcmp(tensor->name, name, length) == 0) {
            return tensor;
        }
    }
    return NULL;
}

__attribute__((format(printf, 2, 3)))
static const Tensor *findf(const Engine *engine, const char *format, ...) {
    char name[160];
    va_list arguments;
    va_start(arguments, format);
    vsnprintf(name, sizeof name, format, arguments);
    va_end(arguments);
    return find(engine, name);
}

static float half(const uint8_t *bytes) {
    _Float16 value;
    memcpy(&value, bytes, 2);
    return (float)value;
}

static float *dense_copy(const Tensor *tensor) {
    assert(tensor->type == TYPE_F32 || tensor->type == TYPE_F16);
    int64_t count = elements(tensor);
    float *values = calloc((size_t)count, sizeof(float));
    if (tensor->type == TYPE_F32) memcpy(values, tensor->data, (size_t)count * sizeof(float));
    for (int64_t index = 0; index < count && tensor->type == TYPE_F16; index++) {
        values[index] = half(tensor->data + index * 2);
    }
    return values;
}

static int load_linear(const Engine *engine, Linear *linear, const char *prefix) {
    char name[160];
    snprintf(name, sizeof name, "%s.weight", prefix);
    Tensor *weight = find(engine, name);
    if (!weight || weight->type == TYPE_I8 || weight->type == TYPE_I32) return 0;
    snprintf(name, sizeof name, "%s.bias", prefix);
    const Tensor *bias = find(engine, name);
    linear->columns = (int)weight->shape[0];
    linear->rows = (int)(elements(weight) / weight->shape[0]);
    if (bias && (bias->type != TYPE_F32 || elements(bias) != linear->rows)) return 0;
    linear->bias = bias ? (const float *)bias->data : NULL;
    if (weight->type == TYPE_Q8_0) {
        linear->quantized = weight->data;
        return 1;
    }
    if (!weight->dense) weight->dense = dense_copy(weight);
    linear->dense = weight->dense;
    return 1;
}

__attribute__((format(printf, 3, 4)))
static int load_linearf(const Engine *engine, Linear *linear, const char *format, ...) {
    char prefix[160];
    va_list arguments;
    va_start(arguments, format);
    vsnprintf(prefix, sizeof prefix, format, arguments);
    va_end(arguments);
    return load_linear(engine, linear, prefix);
}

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

static const float *vector(const Tensor *tensor) {
    return tensor && tensor->type == TYPE_F32 ? (const float *)tensor->data : NULL;
}

static float *floats(size_t count) {
    return calloc(count, sizeof(float));
}

static void add_all(float *target, const float *update, size_t count) {
    for (size_t at = 0; at < count; at++) target[at] += update[at];
}

static int32_t likeliest(const float *scores, int32_t from, int32_t until) {
    assert(from >= 0 && from < until);
    int32_t best = from;
    for (int32_t token = from; token < until; token++) {
        if (scores[token] > scores[best]) best = token;
    }
    return best;
}

typedef float Lanes __attribute__((vector_size(16)));

static Lanes load_lanes(const float *values) {
    Lanes lanes;
    memcpy(&lanes, values, sizeof lanes);
    return lanes;
}

static float sum_of(Lanes lanes) {
    return (lanes[0] + lanes[1]) + (lanes[2] + lanes[3]);
}

static float dot(const float *first, const float *second, int size) {
    assert(size > 0);
    Lanes sums[4] = {{0}};
    int index = 0;
    for (; index + 16 <= size; index += 16) {
        for (int part = 0; part < 4; part++) {
            int at = index + part * LANES;
            sums[part] += load_lanes(first + at) * load_lanes(second + at);
        }
    }
    float sum = sum_of(sums[0] + sums[1] + sums[2] + sums[3]);
    for (; index < size; index++) sum += first[index] * second[index];
    return sum;
}

static float fast_exp(float value) {
    const float round = 12582912.0f;
    value = value < -87.0f ? -87.0f : value;
    value = value > 88.0f ? 88.0f : value;
    float whole = (value * 1.44269504f + round) - round;
    float part = value - whole * 0.693145752f - whole * 1.42860677e-6f;
    float tail = 0.041666667f + part * (0.0083333333f + part * 0.0013888889f);
    float result = 1 + part * (1 + part * (0.5f + part * (0.16666667f + part * tail)));
    int32_t bits = ((int32_t)whole + 127) * (1 << 23);
    float power;
    memcpy(&power, &bits, sizeof power);
    return result * power;
}

static float softmax(float *scores, int count) {
#pragma clang fp reassociate(on)
    assert(count > 0);
    float largest = scores[0], total = 0;
    for (int index = 1; index < count; index++) {
        largest = scores[index] > largest ? scores[index] : largest;
    }
    for (int index = 0; index < count; index++) {
        scores[index] = fast_exp(scores[index] - largest);
        total += scores[index];
    }
    return total;
}

#if defined(__aarch64__)
static int32x4_t block_dot(const uint8_t *row, int8x16_t low, int8x16_t high) {
    int8x16_t row_low = vld1q_s8((const int8_t *)row + 2);
    int8x16_t row_high = vld1q_s8((const int8_t *)row + 18);
#if defined(__ARM_FEATURE_DOTPROD)
    return vdotq_s32(vdotq_s32(vdupq_n_s32(0), row_low, low), row_high, high);
#else
    int16x8_t first = vmull_s8(vget_low_s8(row_low), vget_low_s8(low));
    int16x8_t second = vmull_s8(vget_low_s8(row_high), vget_low_s8(high));
    first = vmlal_high_s8(first, row_low, low);
    second = vmlal_high_s8(second, row_high, high);
    return vpadalq_s16(vpaddlq_s16(first), second);
#endif
}

static void rows_q8(const uint8_t *row, size_t stride, const Quant *input, int blocks,
                    float *sums) {
    float32x4_t total = vdupq_n_f32(0);
    for (int block = 0; block < blocks; block++, row += Q8_BYTES) {
        int8x16_t low = vld1q_s8(input[block].values);
        int8x16_t high = vld1q_s8(input[block].values + 16);
        int32x4_t products[LANES];
        uint16_t scales[LANES];
        for (int lane = 0; lane < LANES; lane++) {
            products[lane] = block_dot(row + lane * stride, low, high);
            memcpy(&scales[lane], row + lane * stride, sizeof *scales);
        }
        int32x4_t product = vpaddq_s32(vpaddq_s32(products[0], products[1]),
                                       vpaddq_s32(products[2], products[3]));
        float32x4_t scale = vcvt_f32_f16(vreinterpret_f16_u16(vld1_u16(scales)));
        scale = vmulq_n_f32(scale, input[block].scale);
        total = vfmaq_f32(total, scale, vcvtq_f32_s32(product));
    }
    vst1q_f32(sums, total);
}
#else
static void rows_q8(const uint8_t *row, size_t stride, const Quant *input, int blocks,
                    float *sums) {
    for (int lane = 0; lane < LANES; lane++) {
        const uint8_t *at = row + lane * stride;
        sums[lane] = 0;
        for (int block = 0; block < blocks; block++, at += Q8_BYTES) {
            const int8_t *values = (const int8_t *)at + 2;
            int product = 0;
            for (int index = 0; index < QBLOCK; index++) {
                product += values[index] * input[block].values[index];
            }
            sums[lane] += half(at) * input[block].scale * (float)product;
        }
    }
}
#endif

static void quantize(const float *input, Quant *output, int size) {
    assert(size > 0 && size % QBLOCK == 0);
    for (int block = 0; block < size / QBLOCK; block++, input += QBLOCK) {
        float largest = 0;
        for (int index = 0; index < QBLOCK; index++) largest = fmaxf(largest, fabsf(input[index]));
        float inverse = largest > 0 ? 127.0f / largest : 0;
        output[block].scale = largest / 127.0f;
        for (int index = 0; index < QBLOCK; index++) {
            output[block].values[index] = (int8_t)lrintf(input[index] * inverse);
        }
    }
}

static void embed(const uint8_t *rows, int row, int width, float *output) {
    assert(rows && row >= 0 && width % QBLOCK == 0);
    int blocks = width / QBLOCK;
    const uint8_t *at = rows + (size_t)row * blocks * Q8_BYTES;
    for (int block = 0; block < blocks; block++, at += Q8_BYTES) {
        float scale = half(at);
        for (int index = 0; index < QBLOCK; index++) {
            output[block * QBLOCK + index] = scale * (float)(int8_t)at[2 + index];
        }
    }
}

typedef void (*Body)(void *context, int index);

typedef struct {
    Body body;
    void *context;
    int count, chunk;
    atomic_int next;
} Range;

static void range_part(void *argument, int index) {
    (void)index;
    Range *range = argument;
    for (;;) {
        int begin = atomic_fetch_add(&range->next, range->chunk);
        if (begin >= range->count) return;
        int end = begin + range->chunk < range->count ? begin + range->chunk : range->count;
        for (int item = begin; item < end; item++) range->body(range->context, item);
    }
}

static void parallel(Engine *engine, int count, Body body, void *context) {
    assert(count > 0);
    int chunks = (engine->pool.count + 1) * CHUNKS_PER_THREAD;
    Range range = {body, context, count, (count + chunks - 1) / chunks, 0};
    run(&engine->pool, range_part, &range);
}

typedef struct {
    const Linear *linear;
    const float *input;
    const Quant *quants;
    float *output;
    int count;
} Product;

static void product_dense(const Product *product, int first, int rows, int token) {
    const Linear *linear = product->linear;
    const float *input = product->input + (size_t)token * linear->columns;
    float *output = product->output + (size_t)token * linear->rows;
    for (int row = first; row < first + rows; row++) {
        const float *weights = linear->dense + (size_t)row * linear->columns;
        output[row] = dot(weights, input, linear->columns);
    }
}

static void product_quantized(const Product *product, int first, int rows, int token) {
    const Linear *linear = product->linear;
    int blocks = linear->columns / QBLOCK;
    size_t stride = (size_t)blocks * Q8_BYTES;
    const Quant *input = product->quants + (size_t)token * blocks;
    float *output = product->output + (size_t)token * linear->rows + first;
    assert(rows >= 1 && rows <= LANES && first + rows <= linear->rows);
    const uint8_t *weights = linear->quantized + first * stride;
    if (rows == LANES) return rows_q8(weights, stride, input, blocks, output);
    for (int row = 0; row < rows; row++) {
        float sums[LANES];
        rows_q8(weights + row * stride, 0, input, blocks, sums);
        output[row] = sums[0];
    }
}

static void product_tile(void *context, int tile) {
    const Product *product = context;
    const Linear *linear = product->linear;
    int first = tile * LANES;
    int rows = linear->rows - first < LANES ? linear->rows - first : LANES;
    for (int token = 0; token < product->count; token++) {
        if (linear->quantized) product_quantized(product, first, rows, token);
        else product_dense(product, first, rows, token);
        float *output = product->output + (size_t)token * linear->rows + first;
        for (int row = 0; linear->bias && row < rows; row++) output[row] += linear->bias[first + row];
    }
}

static void apply(Engine *engine, const Linear *linear, const float *input, int count,
                  float *output) {
    assert(count > 0 && linear->rows > 0 && linear->columns > 0);
    assert(!linear->quantized != !linear->dense);
    if (linear->quantized) {
        for (int token = 0; token < count; token++) {
            quantize(input + (size_t)token * linear->columns,
                     engine->quants + (size_t)token * (linear->columns / QBLOCK), linear->columns);
        }
    }
    Product product = {linear, input, engine->quants, output, count};
    int tiles = (linear->rows + LANES - 1) / LANES;
    if ((int64_t)linear->rows * linear->columns * count >= SMALL_PRODUCT) {
        parallel(engine, tiles, product_tile, &product);
        return;
    }
    for (int tile = 0; tile < tiles; tile++) product_tile(&product, tile);
}

static void layer_norm(const float *input, float *output, int size, const float *weight,
                       const float *bias, float epsilon) {
#pragma clang fp reassociate(on)
    assert(size > 0 && !weight == !bias);
    float mean = 0, variance = 0;
    for (int index = 0; index < size; index++) mean += input[index];
    mean /= size;
    for (int index = 0; index < size; index++) {
        variance += (input[index] - mean) * (input[index] - mean);
    }
    float factor = 1.0f / sqrtf(variance / size + epsilon);
    for (int index = 0; index < size; index++) {
        float value = (input[index] - mean) * factor;
        output[index] = weight ? value * weight[index] + bias[index] : value;
    }
}

static int open_engine(Engine *engine, const char *path) {
    int descriptor = open(path, O_RDONLY);
    if (descriptor < 0) return 0;
    struct stat status;
    fstat(descriptor, &status);
    engine->file_size = (size_t)status.st_size;
    engine->file = mmap(NULL, engine->file_size, PROT_READ, MAP_PRIVATE, descriptor, 0);
    close(descriptor);
    return engine->file != MAP_FAILED && parse(engine);
}

static void start_engine(Engine *engine, size_t quants, int threads) {
    assert(engine->file && engine->tensor_count > 0);
    engine->quants = calloc(quants / QBLOCK, sizeof(Quant));
    start_pool(&engine->pool, threads < 1 ? 1 : threads > MAX_THREADS ? MAX_THREADS : threads);
}

static void close_engine(Engine *engine) {
    if (engine->pool.count > 0) stop_pool(&engine->pool);
    free(engine->quants);
    for (int index = 0; index < engine->tensor_count; index++) free(engine->tensors[index].dense);
    free(engine->tensors);
    if (engine->file && engine->file != MAP_FAILED) munmap(engine->file, engine->file_size);
}

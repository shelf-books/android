#pragma once

#include "pool.h"

#include <fcntl.h>
#include <math.h>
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
enum { QBLOCK = 32, Q8_BYTES = 34, CHUNK = 16, MAX_TENSORS = 4096 };

typedef struct {
    const char *name;
    int name_length;
    int type;
    int64_t shape[4];
    const uint8_t *data;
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

static const Tensor *find(const Engine *engine, const char *name) {
    int length = (int)strlen(name);
    for (int index = 0; index < engine->tensor_count; index++) {
        const Tensor *tensor = &engine->tensors[index];
        if (tensor->name_length == length && memcmp(tensor->name, name, length) == 0) {
            return tensor;
        }
    }
    return NULL;
}

static const Tensor *findf(const Engine *engine, const char *format, int number) {
    char name[160];
    snprintf(name, sizeof name, format, number);
    return find(engine, name);
}

static float half(const uint8_t *bytes) {
    _Float16 value;
    memcpy(&value, bytes, 2);
    return (float)value;
}

static float *dense_copy(const Tensor *tensor) {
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
    const Tensor *weight = find(engine, name);
    if (!weight) return 0;
    snprintf(name, sizeof name, "%s.bias", prefix);
    const Tensor *bias = find(engine, name);
    linear->columns = (int)weight->shape[0];
    linear->rows = (int)(elements(weight) / weight->shape[0]);
    if (bias && (bias->type != TYPE_F32 || elements(bias) != linear->rows)) return 0;
    linear->bias = bias ? (const float *)bias->data : NULL;
    if (weight->type == TYPE_Q8_0) linear->quantized = weight->data;
    else linear->dense = dense_copy(weight);
    return 1;
}

static int load_linearf(const Engine *engine, Linear *linear, const char *format, int number) {
    char prefix[160];
    snprintf(prefix, sizeof prefix, format, number);
    return load_linear(engine, linear, prefix);
}

static const float *vector(const Engine *engine, const char *format, int number) {
    const Tensor *tensor = findf(engine, format, number);
    return tensor && tensor->type == TYPE_F32 ? (const float *)tensor->data : NULL;
}

static float dot(const float *first, const float *second, int size) {
    int index = 0;
    float sum = 0;
#if defined(__aarch64__)
    float32x4_t sums[4] = {vdupq_n_f32(0), vdupq_n_f32(0), vdupq_n_f32(0), vdupq_n_f32(0)};
    for (; index + 16 <= size; index += 16) {
        for (int lane = 0; lane < 4; lane++) {
            float32x4_t left = vld1q_f32(first + index + lane * 4);
            sums[lane] = vfmaq_f32(sums[lane], left, vld1q_f32(second + index + lane * 4));
        }
    }
    sum = vaddvq_f32(vaddq_f32(vaddq_f32(sums[0], sums[1]), vaddq_f32(sums[2], sums[3])));
#endif
    for (; index < size; index++) sum += first[index] * second[index];
    return sum;
}

static int dot_q8(const int8_t *first, const int8_t *second) {
#if defined(__ARM_FEATURE_DOTPROD)
    int32x4_t sum = vdotq_s32(vdupq_n_s32(0), vld1q_s8(first), vld1q_s8(second));
    sum = vdotq_s32(sum, vld1q_s8(first + 16), vld1q_s8(second + 16));
    return vaddvq_s32(sum);
#elif defined(__aarch64__)
    int8x16_t low = vld1q_s8(first), high = vld1q_s8(first + 16);
    int8x16_t other_low = vld1q_s8(second), other_high = vld1q_s8(second + 16);
    int16x8_t products = vmull_s8(vget_low_s8(low), vget_low_s8(other_low));
    products = vmlal_high_s8(products, low, other_low);
    int16x8_t more = vmull_s8(vget_low_s8(high), vget_low_s8(other_high));
    more = vmlal_high_s8(more, high, other_high);
    return vaddvq_s32(vpadalq_s16(vpaddlq_s16(products), more));
#else
    int sum = 0;
    for (int index = 0; index < QBLOCK; index++) sum += first[index] * second[index];
    return sum;
#endif
}

static float row_q8(const uint8_t *row, const Quant *input, int blocks) {
    float sum = 0;
    for (int block = 0; block < blocks; block++, row += Q8_BYTES) {
        int product = dot_q8((const int8_t *)(row + 2), input[block].values);
        sum += half(row) * input[block].scale * (float)product;
    }
    return sum;
}

static void quantize(const float *input, Quant *output, int size) {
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
    int count;
    atomic_int next;
} Range;

static void range_part(void *argument, int index, int count) {
    (void)index;
    (void)count;
    Range *range = argument;
    for (;;) {
        int begin = atomic_fetch_add(&range->next, CHUNK);
        if (begin >= range->count) return;
        int end = begin + CHUNK < range->count ? begin + CHUNK : range->count;
        for (int item = begin; item < end; item++) range->body(range->context, item);
    }
}

static void parallel(Engine *engine, int count, Body body, void *context) {
    Range range = {body, context, count, 0};
    run(&engine->pool, range_part, &range);
}

typedef struct {
    const Linear *linear;
    const float *input;
    const Quant *quants;
    float *output;
    int count;
} Product;

static void product_row(void *context, int row) {
    const Product *product = context;
    const Linear *linear = product->linear;
    int blocks = linear->columns / QBLOCK;
    float bias = linear->bias ? linear->bias[row] : 0;
    for (int token = 0; token < product->count; token++) {
        float sum = linear->quantized
            ? row_q8(linear->quantized + (size_t)row * blocks * Q8_BYTES,
                     product->quants + (size_t)token * blocks, blocks)
            : dot(linear->dense + (size_t)row * linear->columns,
                  product->input + (size_t)token * linear->columns, linear->columns);
        product->output[(size_t)token * linear->rows + row] = sum + bias;
    }
}

static void apply(Engine *engine, const Linear *linear, const float *input, int count,
                  float *output) {
    if (linear->quantized) {
        for (int token = 0; token < count; token++) {
            quantize(input + (size_t)token * linear->columns,
                     engine->quants + (size_t)token * (linear->columns / QBLOCK), linear->columns);
        }
    }
    Product product = {linear, input, engine->quants, output, count};
    parallel(engine, linear->rows, product_row, &product);
}

static void layer_norm(const float *input, float *output, int size, const float *weight,
                       const float *bias, float epsilon) {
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
    engine->quants = calloc(quants / QBLOCK, sizeof(Quant));
    start_pool(&engine->pool, threads < 1 ? 1 : threads > MAX_THREADS ? MAX_THREADS : threads);
}

static void close_engine(Engine *engine) {
    if (engine->pool.count > 0) stop_pool(&engine->pool);
    free(engine->quants);
    free(engine->tensors);
    if (engine->file && engine->file != MAP_FAILED) munmap(engine->file, engine->file_size);
}

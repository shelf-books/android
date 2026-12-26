// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "archive.h"
#include "archive_entry.h"
#include "pocket.h"
#include "speaker.h"
#include "translator.h"
#include "whisper.h"

#define FUNCTION(name) Java_dev_tn3w_shelf_data_SpeakerModel_##name

static Speaker *speaker_of(jlong handle) {
    return (Speaker *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL FUNCTION(load)(JNIEnv *env, jclass type, jstring path, jint context,
                                       jint threads) {
    (void)type;
    const char *chars = (*env)->GetStringUTFChars(env, path, NULL);
    if (!chars) return 0;
    Speaker *speaker = speaker_open(chars, context, threads);
    (*env)->ReleaseStringUTFChars(env, path, chars);
    return (jlong)(intptr_t)speaker;
}

JNIEXPORT void JNICALL FUNCTION(release)(JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    speaker_close(speaker_of(handle));
}

JNIEXPORT jboolean JNICALL FUNCTION(feed)(JNIEnv *env, jclass type, jlong handle,
                                          jintArray tokens, jint position) {
    (void)type;
    jsize count = (*env)->GetArrayLength(env, tokens);
    jint *values = (*env)->GetIntArrayElements(env, tokens, NULL);
    if (!values) return JNI_FALSE;
    int done = speaker_evaluate(speaker_of(handle), (const int32_t *)values, count, position);
    (*env)->ReleaseIntArrayElements(env, tokens, values, JNI_ABORT);
    return done ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL FUNCTION(score)(JNIEnv *env, jclass type, jlong handle,
                                              jintArray allowed) {
    (void)type;
    Speaker *speaker = speaker_of(handle);
    jsize count = (*env)->GetArrayLength(env, allowed);
    jint *ids = (*env)->GetIntArrayElements(env, allowed, NULL);
    if (!ids) return NULL;
    const float *logits = speaker_logits(speaker, (const int32_t *)ids, count);
    jfloatArray result = (*env)->NewFloatArray(env, count);
    float *scores = malloc((size_t)(count > 0 ? count : 1) * sizeof(float));
    for (jsize index = 0; result && scores && index < count; index++) {
        scores[index] = logits[ids[index]];
    }
    if (result && scores) (*env)->SetFloatArrayRegion(env, result, 0, count, scores);
    free(scores);
    (*env)->ReleaseIntArrayElements(env, allowed, ids, JNI_ABORT);
    return result;
}

JNIEXPORT jint JNICALL FUNCTION(next)(JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    Speaker *speaker = speaker_of(handle);
    const float *logits = speaker_logits(speaker, NULL, 0);
    int best = 0;
    for (int index = 1; index < speaker_vocabulary(speaker); index++) {
        if (logits[index] > logits[best]) best = index;
    }
    return best;
}

#define POCKET(name) Java_dev_tn3w_shelf_data_PocketModel_##name

static Pocket *pocket_of(jlong handle) {
    return (Pocket *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL POCKET(load)(JNIEnv *env, jclass type, jstring path, jint threads) {
    (void)type;
    const char *chars = (*env)->GetStringUTFChars(env, path, NULL);
    if (!chars) return 0;
    Pocket *pocket = pocket_open(chars, threads);
    (*env)->ReleaseStringUTFChars(env, path, chars);
    return (jlong)(intptr_t)pocket;
}

JNIEXPORT void JNICALL POCKET(release)(JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    pocket_close(pocket_of(handle));
}

JNIEXPORT jboolean JNICALL POCKET(start)(JNIEnv *env, jclass type, jlong handle, jstring voice,
                                          jintArray tokens, jint after, jfloat temperature,
                                          jlong seed) {
    (void)type;
    const char *name = (*env)->GetStringUTFChars(env, voice, NULL);
    if (!name) return JNI_FALSE;
    jsize count = (*env)->GetArrayLength(env, tokens);
    jint *values = (*env)->GetIntArrayElements(env, tokens, NULL);
    int started = values && pocket_start(pocket_of(handle), name, (const int32_t *)values, count,
                                         after, temperature, (uint64_t)seed);
    if (values) (*env)->ReleaseIntArrayElements(env, tokens, values, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, voice, name);
    return started ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL POCKET(next)(JNIEnv *env, jclass type, jlong handle, jfloatArray out) {
    (void)type;
    float samples[POCKET_FRAME];
    int count = pocket_next(pocket_of(handle), samples);
    if (count > 0) (*env)->SetFloatArrayRegion(env, out, 0, count, samples);
    return count;
}

#define LISTENER(name) Java_dev_tn3w_shelf_data_Listener_##name

static Whisper *whisper_of(jlong handle) {
    return (Whisper *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL LISTENER(load)(JNIEnv *env, jclass type, jstring path, jint threads) {
    (void)type;
    const char *chars = (*env)->GetStringUTFChars(env, path, NULL);
    if (!chars) return 0;
    Whisper *whisper = whisper_open(chars, threads);
    (*env)->ReleaseStringUTFChars(env, path, chars);
    return (jlong)(intptr_t)whisper;
}

JNIEXPORT void JNICALL LISTENER(release)(JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    whisper_close(whisper_of(handle));
}

JNIEXPORT jint JNICALL LISTENER(transcribe)(JNIEnv *env, jclass type, jlong handle,
                                            jfloatArray samples, jint count, jintArray prompt,
                                            jintArray tokens, jintArray millis) {
    (void)type;
    jfloat *audio = (*env)->GetFloatArrayElements(env, samples, NULL);
    jint *start = (*env)->GetIntArrayElements(env, prompt, NULL);
    jint found[WHISPER_TOKENS], times[WHISPER_TOKENS];
    int length = 0;
    if (audio && start) {
        length = whisper_transcribe(whisper_of(handle), audio, count, (const int32_t *)start,
                                    (*env)->GetArrayLength(env, prompt), (int32_t *)found,
                                    (int32_t *)times);
        (*env)->SetIntArrayRegion(env, tokens, 0, length, found);
        (*env)->SetIntArrayRegion(env, millis, 0, length, times);
    }
    if (start) (*env)->ReleaseIntArrayElements(env, prompt, start, JNI_ABORT);
    if (audio) (*env)->ReleaseFloatArrayElements(env, samples, audio, JNI_ABORT);
    return length;
}

#define TRANSLATOR(name) Java_dev_tn3w_shelf_data_TranslationModel_##name

static Translator *translator_of(jlong handle) {
    return (Translator *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL TRANSLATOR(load)(JNIEnv *env, jclass type, jstring path,
                                         jint threads) {
    (void)type;
    const char *chars = (*env)->GetStringUTFChars(env, path, NULL);
    if (!chars) return 0;
    Translator *translator = translator_open(chars, threads);
    (*env)->ReleaseStringUTFChars(env, path, chars);
    return (jlong)(intptr_t)translator;
}

JNIEXPORT void JNICALL TRANSLATOR(release)(JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    translator_close(translator_of(handle));
}

JNIEXPORT jintArray JNICALL TRANSLATOR(translate)(JNIEnv *env, jclass type, jlong handle,
                                                  jintArray source) {
    (void)type;
    jint *tokens = (*env)->GetIntArrayElements(env, source, NULL);
    if (!tokens) return NULL;
    jint found[TRANSLATOR_TOKENS];
    int count = translator_translate(translator_of(handle), (const int32_t *)tokens,
                                     (*env)->GetArrayLength(env, source), (int32_t *)found);
    (*env)->ReleaseIntArrayElements(env, source, tokens, JNI_ABORT);
    jintArray result = (*env)->NewIntArray(env, count);
    if (result) (*env)->SetIntArrayRegion(env, result, 0, count, found);
    return result;
}

#define RAR(name) Java_dev_tn3w_shelf_data_RarArchive_##name

static struct archive *archive_of(jlong handle) {
    return (struct archive *)(intptr_t)handle;
}

static void throw_archive_error(JNIEnv *env, const char *message) {
    jclass type = (*env)->FindClass(env, "java/io/IOException");
    if (type) (*env)->ThrowNew(env, type, message ? message : "broken archive");
}

JNIEXPORT jlong JNICALL RAR(open)(JNIEnv *env, jclass type, jstring path) {
    (void)type;
    struct archive *archive = archive_read_new();
    if (!archive) return 0;
    archive_read_support_format_rar(archive);
    archive_read_support_format_rar5(archive);
    const char *chars = (*env)->GetStringUTFChars(env, path, NULL);
    int status = chars ? archive_read_open_filename(archive, chars, 1 << 16) : ARCHIVE_FATAL;
    if (chars) (*env)->ReleaseStringUTFChars(env, path, chars);
    if (status == ARCHIVE_OK) return (jlong)(intptr_t)archive;
    archive_read_free(archive);
    return 0;
}

JNIEXPORT void JNICALL RAR(release)(JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    archive_read_free(archive_of(handle));
}

JNIEXPORT jbyteArray JNICALL RAR(next)(JNIEnv *env, jclass type, jlong handle) {
    (void)type;
    struct archive *archive = archive_of(handle);
    struct archive_entry *entry;
    int status = archive_read_next_header(archive, &entry);
    if (status == ARCHIVE_EOF) return NULL;
    if (status < ARCHIVE_WARN) {
        throw_archive_error(env, archive_error_string(archive));
        return NULL;
    }
    if (archive_entry_is_encrypted(entry)) {
        throw_archive_error(env, "password protected");
        return NULL;
    }
    const char *name = archive_entry_pathname_utf8(entry);
    if (!name) name = archive_entry_pathname(entry);
    if (!name) name = "";
    jsize length = (jsize)strlen(name);
    jbyteArray result = (*env)->NewByteArray(env, length);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, length, (const jbyte *)name);
    return result;
}

JNIEXPORT jint JNICALL RAR(read)(JNIEnv *env, jclass type, jlong handle, jbyteArray out) {
    (void)type;
    struct archive *archive = archive_of(handle);
    jsize capacity = (*env)->GetArrayLength(env, out);
    jbyte *bytes = (*env)->GetByteArrayElements(env, out, NULL);
    if (!bytes) return -1;
    la_ssize_t count = archive_read_data(archive, bytes, (size_t)capacity);
    (*env)->ReleaseByteArrayElements(env, out, bytes, 0);
    if (count < 0) throw_archive_error(env, archive_error_string(archive));
    return (jint)count;
}

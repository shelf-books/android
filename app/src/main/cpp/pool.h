// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

#pragma once

#include <assert.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>

enum { MAX_THREADS = 8, SPINS = 4000 };

typedef void (*Job)(void *argument, int index);

typedef struct Pool Pool;

typedef struct {
    Pool *pool;
    int index;
    pthread_t thread;
    pthread_cond_t wake;
    atomic_int sleeping;
} Worker;

struct Pool {
    Worker workers[MAX_THREADS];
    pthread_mutex_t lock;
    pthread_cond_t done;
    int count;
    Job job;
    void *argument;
    atomic_int generation, open, joined, usable, waiting, stopping;
};

static void relax(void) {
#if defined(__aarch64__) || defined(__arm__)
    __asm__ volatile("yield");
#endif
}

static int has_job(Worker *worker, int seen) {
    Pool *pool = worker->pool;
    if (atomic_load(&pool->stopping)) return 1;
    return atomic_load(&pool->generation) != seen && worker->index <= atomic_load(&pool->usable);
}

static void await_job(Worker *worker, int seen) {
    for (int spin = 0; spin < SPINS; spin++) {
        if (has_job(worker, seen)) return;
        relax();
    }
    pthread_mutex_lock(&worker->pool->lock);
    atomic_store(&worker->sleeping, 1);
    while (!has_job(worker, seen)) pthread_cond_wait(&worker->wake, &worker->pool->lock);
    atomic_store(&worker->sleeping, 0);
    pthread_mutex_unlock(&worker->pool->lock);
}

static void await_joined(Pool *pool) {
    for (int spin = 0; spin < SPINS; spin++) {
        if (!atomic_load(&pool->joined)) return;
        relax();
    }
    pthread_mutex_lock(&pool->lock);
    atomic_store(&pool->waiting, 1);
    while (atomic_load(&pool->joined)) pthread_cond_wait(&pool->done, &pool->lock);
    atomic_store(&pool->waiting, 0);
    pthread_mutex_unlock(&pool->lock);
}

static void notify(Pool *pool, pthread_cond_t *condition) {
    pthread_mutex_lock(&pool->lock);
    pthread_cond_signal(condition);
    pthread_mutex_unlock(&pool->lock);
}

static void *work(void *argument) {
    Worker *worker = argument;
    Pool *pool = worker->pool;
    int seen = 0;
    for (;;) {
        await_job(worker, seen);
        if (atomic_load(&pool->stopping)) return NULL;
        seen = atomic_load(&pool->generation);
        atomic_fetch_add(&pool->joined, 1);
        if (atomic_load(&pool->open)) pool->job(pool->argument, worker->index);
        int last = atomic_fetch_sub(&pool->joined, 1) == 1;
        if (last && atomic_load(&pool->waiting)) notify(pool, &pool->done);
    }
}

static int usable_workers(const Pool *pool) {
    cpu_set_t cores;
    if (sched_getaffinity(0, sizeof cores, &cores) != 0) return pool->count;
    int others = CPU_COUNT(&cores) - 1;
    return others < pool->count ? others : pool->count;
}

static void run(Pool *pool, Job job, void *argument) {
    int usable = usable_workers(pool);
    assert(usable >= 0 && usable < MAX_THREADS);
    assert(!atomic_load(&pool->open));
    pool->job = job;
    pool->argument = argument;
    atomic_store(&pool->usable, usable);
    atomic_store(&pool->open, 1);
    atomic_fetch_add(&pool->generation, 1);
    for (int index = 0; index < usable; index++) {
        Worker *worker = &pool->workers[index];
        if (atomic_load(&worker->sleeping)) notify(pool, &worker->wake);
    }
    job(argument, 0);
    atomic_store(&pool->open, 0);
    await_joined(pool);
}

static void start_pool(Pool *pool, int threads) {
    assert(threads >= 1 && threads <= MAX_THREADS);
    pthread_mutex_init(&pool->lock, NULL);
    pthread_cond_init(&pool->done, NULL);
    pool->count = threads - 1;
    for (int index = 0; index < pool->count; index++) {
        Worker *worker = &pool->workers[index];
        worker->pool = pool;
        worker->index = index + 1;
        pthread_cond_init(&worker->wake, NULL);
        pthread_create(&worker->thread, NULL, work, worker);
    }
}

static void stop_pool(Pool *pool) {
    atomic_store(&pool->stopping, 1);
    for (int index = 0; index < pool->count; index++) notify(pool, &pool->workers[index].wake);
    for (int index = 0; index < pool->count; index++) {
        pthread_join(pool->workers[index].thread, NULL);
    }
}

#define _POSIX_C_SOURCE 200809L
#include "softether_resolver.h"

#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define SE_RESOLVER_WORKERS 2
#define SE_RESOLVER_CANCEL_POLL_MS 40

typedef struct resolver_request {
    pthread_mutex_t mutex;
    pthread_cond_t condition;
    unsigned int references; /* caller + exactly one worker */
    int done;
    int abandoned;
    int gai_status;
    struct addrinfo *result;
    char *node;
    char *service;
    struct addrinfo hints;
    int has_hints;
#ifdef SE_RESOLVER_TESTING
    se_resolver_test_backend_t test_backend;
    void *test_context;
#endif
    struct resolver_request *next;
} resolver_request_t;

static pthread_once_t g_pool_once = PTHREAD_ONCE_INIT;
static pthread_mutex_t g_pool_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_pool_condition = PTHREAD_COND_INITIALIZER;
static resolver_request_t *g_queue_head;
static resolver_request_t *g_queue_tail;
static int g_worker_count;
static int g_outstanding;
static int g_pool_initialized;

#ifdef SE_RESOLVER_TESTING
static se_resolver_test_backend_t g_test_backend;
static void *g_test_context;
#endif

static void resolver_request_release(resolver_request_t *request) {
    int destroy = 0;
    pthread_mutex_lock(&request->mutex);
    if (request->references > 0) {
        request->references--;
        destroy = (request->references == 0);
    }
    pthread_mutex_unlock(&request->mutex);
    if (destroy) {
        if (request->result != NULL) freeaddrinfo(request->result);
        pthread_cond_destroy(&request->condition);
        pthread_mutex_destroy(&request->mutex);
        free(request->node);
        free(request->service);
        free(request);
    }
}

static int resolver_backend_call(resolver_request_t *request,
                                 struct addrinfo **result) {
#ifdef SE_RESOLVER_TESTING
    if (request->test_backend != NULL) {
        return request->test_backend(request->node, request->service,
                                     request->has_hints ? &request->hints : NULL,
                                     result, request->test_context);
    }
#endif
    return getaddrinfo(request->node, request->service,
                       request->has_hints ? &request->hints : NULL, result);
}

static void *resolver_worker(void *unused) {
    (void)unused;
    for (;;) {
        resolver_request_t *request;
        struct addrinfo *resolved = NULL;
        int gai_status;
        int discard;

        pthread_mutex_lock(&g_pool_mutex);
        while (g_queue_head == NULL) {
            pthread_cond_wait(&g_pool_condition, &g_pool_mutex);
        }
        request = g_queue_head;
        g_queue_head = request->next;
        if (g_queue_head == NULL) g_queue_tail = NULL;
        request->next = NULL;
        pthread_mutex_unlock(&g_pool_mutex);

        gai_status = resolver_backend_call(request, &resolved);

        pthread_mutex_lock(&request->mutex);
        discard = request->abandoned;
        if (!discard) {
            request->result = resolved;
            request->gai_status = gai_status;
            request->done = 1;
            pthread_cond_broadcast(&request->condition);
        }
        pthread_mutex_unlock(&request->mutex);

        /* A late result remains worker-owned and is freed exactly once. */
        if (discard && resolved != NULL) freeaddrinfo(resolved);

        pthread_mutex_lock(&g_pool_mutex);
        if (g_outstanding > 0) g_outstanding--;
        pthread_cond_broadcast(&g_pool_condition);
        pthread_mutex_unlock(&g_pool_mutex);

        resolver_request_release(request);
    }
    return NULL;
}

static void resolver_pool_initialize(void) {
    int i;
    pthread_attr_t attributes;
    if (pthread_attr_init(&attributes) != 0) return;
    if (pthread_attr_setdetachstate(&attributes, PTHREAD_CREATE_DETACHED) != 0) {
        pthread_attr_destroy(&attributes);
        return;
    }
    for (i = 0; i < SE_RESOLVER_WORKERS; i++) {
        pthread_t thread;
        if (pthread_create(&thread, &attributes, resolver_worker, NULL) != 0) break;
        g_worker_count++;
    }
    pthread_attr_destroy(&attributes);
    g_pool_initialized = (g_worker_count > 0);
}

static int monotonic_now(struct timespec *value) {
    return clock_gettime(CLOCK_MONOTONIC, value);
}

static struct timespec add_ms(struct timespec value, int milliseconds) {
    value.tv_sec += milliseconds / 1000;
    value.tv_nsec += (long)(milliseconds % 1000) * 1000000L;
    if (value.tv_nsec >= 1000000000L) {
        value.tv_sec++;
        value.tv_nsec -= 1000000000L;
    }
    return value;
}

static int compare_time(const struct timespec *a, const struct timespec *b) {
    if (a->tv_sec != b->tv_sec) return a->tv_sec < b->tv_sec ? -1 : 1;
    if (a->tv_nsec != b->tv_nsec) return a->tv_nsec < b->tv_nsec ? -1 : 1;
    return 0;
}

static int remaining_wait_ms(const struct timespec *now,
                             const struct timespec *deadline) {
    int64_t ns;
    if (compare_time(now, deadline) >= 0) return 0;
    ns = ((int64_t)deadline->tv_sec - (int64_t)now->tv_sec) * 1000000000LL
       + ((int64_t)deadline->tv_nsec - (int64_t)now->tv_nsec);
    ns = (ns + 999999LL) / 1000000LL;
    if (ns > SE_RESOLVER_CANCEL_POLL_MS) ns = SE_RESOLVER_CANCEL_POLL_MS;
    return (int)ns;
}

static resolver_request_t *resolver_request_create(const char *node,
                                                   const char *service,
                                                   const struct addrinfo *hints) {
    resolver_request_t *request = (resolver_request_t *)calloc(1, sizeof(*request));
    pthread_condattr_t attr;
    int attr_ready = 0;
    if (request == NULL) return NULL;
    request->node = node ? strdup(node) : NULL;
    request->service = service ? strdup(service) : NULL;
    if ((node && !request->node) || (service && !request->service)) goto fail;
    if (hints != NULL) {
        request->hints = *hints;
        /* addrinfo output fields are ignored by getaddrinfo hints. Clear them
         * so no caller-owned pointer can outlive the submitting stack frame. */
        request->hints.ai_addr = NULL;
        request->hints.ai_canonname = NULL;
        request->hints.ai_next = NULL;
        request->hints.ai_addrlen = 0;
        request->has_hints = 1;
    }
    if (pthread_mutex_init(&request->mutex, NULL) != 0) goto fail;
    if (pthread_condattr_init(&attr) != 0) {
        pthread_mutex_destroy(&request->mutex);
        goto fail;
    }
    attr_ready = 1;
    if (pthread_condattr_setclock(&attr, CLOCK_MONOTONIC) != 0 ||
        pthread_cond_init(&request->condition, &attr) != 0) {
        pthread_condattr_destroy(&attr);
        pthread_mutex_destroy(&request->mutex);
        goto fail;
    }
    if (attr_ready) pthread_condattr_destroy(&attr);
    request->references = 1; /* caller reference; worker reference on enqueue */
    return request;

fail:
    free(request->node);
    free(request->service);
    free(request);
    return NULL;
}

int se_resolve_addrinfo(const char *node, const char *service,
                        const struct addrinfo *hints, int timeout_ms,
                        const volatile int *cancel_flag,
                        struct addrinfo **result) {
    resolver_request_t *request;
    struct timespec now, deadline;
    int outcome = SE_RESOLVE_ERROR;

    if (result == NULL || (node == NULL && service == NULL) || timeout_ms <= 0)
        return SE_RESOLVE_ERROR;
    *result = NULL;
    if (pthread_once(&g_pool_once, resolver_pool_initialize) != 0 ||
        !g_pool_initialized) return SE_RESOLVE_ERROR;
    if (monotonic_now(&now) != 0) return SE_RESOLVE_ERROR;
    deadline = add_ms(now, timeout_ms);

    request = resolver_request_create(node, service, hints);
    if (request == NULL) return SE_RESOLVE_ERROR;

    pthread_mutex_lock(&g_pool_mutex);
    if (g_outstanding >= g_worker_count) {
        pthread_mutex_unlock(&g_pool_mutex);
        resolver_request_release(request);
        return SE_RESOLVE_BUSY;
    }
#ifdef SE_RESOLVER_TESTING
    request->test_backend = g_test_backend;
    request->test_context = g_test_context;
#endif
    pthread_mutex_lock(&request->mutex);
    request->references++; /* worker reference, published with queue entry */
    pthread_mutex_unlock(&request->mutex);
    if (g_queue_tail != NULL) g_queue_tail->next = request;
    else g_queue_head = request;
    g_queue_tail = request;
    g_outstanding++;
    pthread_cond_signal(&g_pool_condition);
    pthread_mutex_unlock(&g_pool_mutex);

    for (;;) {
        struct timespec wake_at;
        int wait_ms;
        pthread_mutex_lock(&request->mutex);
        if (request->done) {
            if (request->gai_status == 0 && request->result != NULL) {
                *result = request->result;
                request->result = NULL; /* transfer ownership exactly once */
                outcome = SE_RESOLVE_OK;
            } else {
                outcome = SE_RESOLVE_ERROR;
            }
            pthread_mutex_unlock(&request->mutex);
            break;
        }

        if (cancel_flag != NULL &&
            __atomic_load_n(cancel_flag, __ATOMIC_ACQUIRE) != 0) {
            request->abandoned = 1;
            outcome = SE_RESOLVE_CANCELLED;
            pthread_mutex_unlock(&request->mutex);
            break;
        }
        if (monotonic_now(&now) != 0 || compare_time(&now, &deadline) >= 0) {
            request->abandoned = 1;
            outcome = SE_RESOLVE_TIMEOUT;
            pthread_mutex_unlock(&request->mutex);
            break;
        }
        wait_ms = remaining_wait_ms(&now, &deadline);
        wake_at = add_ms(now, wait_ms);
        (void)pthread_cond_timedwait(&request->condition, &request->mutex, &wake_at);
        pthread_mutex_unlock(&request->mutex);
    }

    resolver_request_release(request); /* caller reference */
    return outcome;
}

#ifdef SE_RESOLVER_TESTING
int se_resolver_test_set_backend(se_resolver_test_backend_t backend, void *context) {
    int status = 0;
    if (pthread_once(&g_pool_once, resolver_pool_initialize) != 0 ||
        !g_pool_initialized) return -1;
    pthread_mutex_lock(&g_pool_mutex);
    if (g_outstanding != 0) status = -1;
    else {
        g_test_backend = backend;
        g_test_context = context;
    }
    pthread_mutex_unlock(&g_pool_mutex);
    return status;
}

int se_resolver_test_outstanding(void) {
    int count;
    pthread_mutex_lock(&g_pool_mutex);
    count = g_outstanding;
    pthread_mutex_unlock(&g_pool_mutex);
    return count;
}

int se_resolver_test_worker_capacity(void) {
    if (pthread_once(&g_pool_once, resolver_pool_initialize) != 0) return 0;
    return g_worker_count;
}
#endif

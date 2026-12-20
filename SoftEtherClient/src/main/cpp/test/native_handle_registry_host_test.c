#include "native_handle_registry.h"
#include <assert.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

struct fake_connection { int value; };
typedef struct {
    se_handle_token_t token;
    pthread_mutex_t lock;
    pthread_cond_t cond;
    int interrupt_called;
    int destroy_called;
    int allow_interrupt_return;
    int close_done;
    se_handle_status_t close_status;
} test_context_t;

static void interrupt_fake(void *ptr, void *opaque) {
    test_context_t *ctx = (test_context_t *)opaque;
    assert(ptr != NULL);
    pthread_mutex_lock(&ctx->lock);
    ctx->interrupt_called++;
    pthread_cond_broadcast(&ctx->cond);
    while (!ctx->allow_interrupt_return) pthread_cond_wait(&ctx->cond, &ctx->lock);
    pthread_mutex_unlock(&ctx->lock);
}

static void destroy_fake(void *ptr, void *opaque) {
    test_context_t *ctx = (test_context_t *)opaque;
    assert(ptr != NULL);
    pthread_mutex_lock(&ctx->lock);
    ctx->destroy_called++;
    pthread_cond_broadcast(&ctx->cond);
    pthread_mutex_unlock(&ctx->lock);
    free(ptr);
}

static void destroy_free_only(void *ptr, void *opaque) {
    (void)opaque;
    free(ptr);
}

static void *close_thread(void *opaque) {
    test_context_t *ctx = (test_context_t *)opaque;
    ctx->close_status = se_handle_close(ctx->token, interrupt_fake, destroy_fake, ctx);
    pthread_mutex_lock(&ctx->lock);
    ctx->close_done = 1;
    pthread_cond_broadcast(&ctx->cond);
    pthread_mutex_unlock(&ctx->lock);
    return NULL;
}

static void wait_for_flag(test_context_t *ctx, int *flag) {
    pthread_mutex_lock(&ctx->lock);
    while (*flag == 0) pthread_cond_wait(&ctx->cond, &ctx->lock);
    pthread_mutex_unlock(&ctx->lock);
}

static void wait_until_draining(se_handle_token_t token) {
    struct timespec pause = {0, 1000000};
    for (int attempt = 0; attempt < 2000; ++attempt) {
        se_handle_lease_t probe;
        se_handle_status_t status = se_handle_acquire(token, SE_HANDLE_ACCESS_INTERRUPT, &probe);
        if (status == SE_HANDLE_NOT_LIVE) return;
        assert(status == SE_HANDLE_OK);
        assert(se_handle_release(&probe) == SE_HANDLE_OK);
        nanosleep(&pause, NULL);
    }
    assert(!"close did not reach DRAINING within 2 seconds");
}

static void test_stale_generation_and_reuse(void) {
    struct fake_connection *a = calloc(1, sizeof(*a));
    se_handle_token_t old_token = 0;
    assert(se_handle_register(a, &old_token) == SE_HANDLE_OK);
    assert(se_handle_close(old_token, NULL, destroy_free_only, NULL) == SE_HANDLE_OK);

    struct fake_connection *b = calloc(1, sizeof(*b));
    se_handle_token_t new_token = 0;
    assert(se_handle_register(b, &new_token) == SE_HANDLE_OK);
    assert(old_token != new_token);
    se_handle_lease_t lease;
    assert(se_handle_acquire(old_token, SE_HANDLE_ACCESS_NORMAL, &lease) == SE_HANDLE_INVALID_TOKEN);
    assert(se_handle_close(new_token, NULL, destroy_free_only, NULL) == SE_HANDLE_OK);
}

static void test_close_drains_active_call(void) {
    test_context_t ctx = {0};
    pthread_mutex_init(&ctx.lock, NULL);
    pthread_cond_init(&ctx.cond, NULL);
    struct fake_connection *conn = calloc(1, sizeof(*conn));
    assert(se_handle_register(conn, &ctx.token) == SE_HANDLE_OK);

    se_handle_lease_t lease;
    assert(se_handle_acquire(ctx.token, SE_HANDLE_ACCESS_NORMAL, &lease) == SE_HANDLE_OK);

    pthread_t thread;
    assert(pthread_create(&thread, NULL, close_thread, &ctx) == 0);
    wait_for_flag(&ctx, &ctx.interrupt_called);

    se_handle_lease_t denied;
    assert(se_handle_acquire(ctx.token, SE_HANDLE_ACCESS_NORMAL, &denied) == SE_HANDLE_NOT_LIVE);
    assert(se_handle_acquire(ctx.token, SE_HANDLE_ACCESS_INTERRUPT, &denied) == SE_HANDLE_OK);
    assert(se_handle_release(&denied) == SE_HANDLE_OK);

    pthread_mutex_lock(&ctx.lock);
    ctx.allow_interrupt_return = 1;
    pthread_cond_broadcast(&ctx.cond);
    pthread_mutex_unlock(&ctx.lock);

    /* Observe the admission gate close: this proves the slot reached DRAINING. */
    wait_until_draining(ctx.token);
    assert(se_handle_acquire(ctx.token, SE_HANDLE_ACCESS_INTERRUPT, &denied) == SE_HANDLE_NOT_LIVE);

    /* Destroy must still be waiting for the original active operation. */
    pthread_mutex_lock(&ctx.lock);
    assert(ctx.destroy_called == 0);
    pthread_mutex_unlock(&ctx.lock);

    assert(se_handle_release(&lease) == SE_HANDLE_OK);
    assert(pthread_join(thread, NULL) == 0);
    assert(ctx.close_status == SE_HANDLE_OK);
    assert(ctx.destroy_called == 1);
    assert(ctx.close_done == 1);

    assert(se_handle_acquire(ctx.token, SE_HANDLE_ACCESS_NORMAL, &denied) == SE_HANDLE_INVALID_TOKEN);
    pthread_cond_destroy(&ctx.cond);
    pthread_mutex_destroy(&ctx.lock);
}

static void test_duplicate_close_has_one_owner(void) {
    test_context_t ctx = {0};
    pthread_mutex_init(&ctx.lock, NULL);
    pthread_cond_init(&ctx.cond, NULL);
    struct fake_connection *conn = calloc(1, sizeof(*conn));
    assert(se_handle_register(conn, &ctx.token) == SE_HANDLE_OK);

    se_handle_lease_t lease;
    assert(se_handle_acquire(ctx.token, SE_HANDLE_ACCESS_NORMAL, &lease) == SE_HANDLE_OK);
    pthread_t thread;
    assert(pthread_create(&thread, NULL, close_thread, &ctx) == 0);
    wait_for_flag(&ctx, &ctx.interrupt_called);

    assert(se_handle_close(ctx.token, interrupt_fake, destroy_fake, &ctx) == SE_HANDLE_ALREADY_CLOSING);
    pthread_mutex_lock(&ctx.lock);
    ctx.allow_interrupt_return = 1;
    pthread_cond_broadcast(&ctx.cond);
    pthread_mutex_unlock(&ctx.lock);
    assert(se_handle_release(&lease) == SE_HANDLE_OK);
    assert(pthread_join(thread, NULL) == 0);
    assert(ctx.destroy_called == 1);
    pthread_cond_destroy(&ctx.cond);
    pthread_mutex_destroy(&ctx.lock);
}

static void test_invalid_tokens_and_capacity(void) {
    se_handle_lease_t lease;
    assert(se_handle_acquire(0, SE_HANDLE_ACCESS_NORMAL, &lease) == SE_HANDLE_INVALID_TOKEN);
    assert(se_handle_acquire(UINT64_C(0x0000000100000101), SE_HANDLE_ACCESS_NORMAL, &lease) == SE_HANDLE_INVALID_TOKEN);

    se_handle_token_t tokens[256] = {0};
    for (int i = 0; i < 256; ++i) {
        void *connection = calloc(1, sizeof(struct fake_connection));
        assert(connection != NULL);
        assert(se_handle_register(connection, &tokens[i]) == SE_HANDLE_OK);
        assert(tokens[i] != 0);
    }
    void *overflow = calloc(1, sizeof(struct fake_connection));
    assert(overflow != NULL);
    se_handle_token_t ignored = 0;
    assert(se_handle_register(overflow, &ignored) == SE_HANDLE_TABLE_FULL);
    assert(ignored == 0);
    free(overflow);
    for (int i = 0; i < 256; ++i) {
        assert(se_handle_close(tokens[i], NULL, destroy_free_only, NULL) == SE_HANDLE_OK);
    }
}


static void test_ten_thousand_lifecycle_cycles(void) {
    for (int i = 0; i < 10000; ++i) {
        void *connection = calloc(1, sizeof(struct fake_connection));
        assert(connection != NULL);
        se_handle_token_t token = 0;
        assert(se_handle_register(connection, &token) == SE_HANDLE_OK);
        se_handle_lease_t lease;
        assert(se_handle_acquire(token, SE_HANDLE_ACCESS_NORMAL, &lease) == SE_HANDLE_OK);
        assert(se_handle_release(&lease) == SE_HANDLE_OK);
        assert(se_handle_close(token, NULL, destroy_free_only, NULL) == SE_HANDLE_OK);
    }
}

int main(void) {
    test_stale_generation_and_reuse();
    test_close_drains_active_call();
    test_duplicate_close_has_one_owner();
    test_invalid_tokens_and_capacity();
    test_ten_thousand_lifecycle_cycles();
    puts("native_handle_registry: PASS (5 tests; 10000 lifecycle cycles)");
    return 0;
}

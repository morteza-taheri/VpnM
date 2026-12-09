#define _POSIX_C_SOURCE 200809L
#include "../android/vpnm_socket_protector.h"

#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <time.h>

typedef struct TestContext
{
    pthread_mutex_t lock;
    pthread_cond_t entered_cond;
    pthread_cond_t release_cond;
    int entered;
    int release;
    int calls;
    int result;
} TestContext;

static int test_callback(void *opaque, int fd)
{
    TestContext *ctx = (TestContext *)opaque;
    assert(fd >= 0);

    (void)pthread_mutex_lock(&ctx->lock);
    ++ctx->calls;
    ctx->entered = 1;
    (void)pthread_cond_broadcast(&ctx->entered_cond);
    while (!ctx->release)
    {
        (void)pthread_cond_wait(&ctx->release_cond, &ctx->lock);
    }
    int result = ctx->result;
    (void)pthread_mutex_unlock(&ctx->lock);
    return result;
}

static void *protect_thread(void *opaque)
{
    int *result = (int *)opaque;
    *result = VpnMProtectOutboundSocket(41);
    return NULL;
}

static atomic_int clear_started = 0;
static atomic_int clear_finished = 0;

static void *clear_thread(void *unused)
{
    (void)unused;
    atomic_store(&clear_started, 1);
    assert(VpnMClearSocketProtectCallback() == 0);
    atomic_store(&clear_finished, 1);
    return NULL;
}

static void wait_for_entered(TestContext *ctx)
{
    (void)pthread_mutex_lock(&ctx->lock);
    while (!ctx->entered)
    {
        (void)pthread_cond_wait(&ctx->entered_cond, &ctx->lock);
    }
    (void)pthread_mutex_unlock(&ctx->lock);
}

static void allow_callback_to_return(TestContext *ctx)
{
    (void)pthread_mutex_lock(&ctx->lock);
    ctx->release = 1;
    (void)pthread_cond_broadcast(&ctx->release_cond);
    (void)pthread_mutex_unlock(&ctx->lock);
}

int main(void)
{
    TestContext ctx = {
        PTHREAD_MUTEX_INITIALIZER,
        PTHREAD_COND_INITIALIZER,
        PTHREAD_COND_INITIALIZER,
        0, 0, 0, 0
    };
    pthread_t worker;
    pthread_t clearer;
    int protect_result = 123;

    /* Missing callback, invalid fd and fail-closed behavior. */
    assert(VpnMProtectOutboundSocket(10) == -1);
    assert(VpnMProtectOutboundSocket(-1) == -1);

    /* Reject null callback and duplicate installation. */
    assert(VpnMInstallSocketProtectCallback(NULL, &ctx) == -1);
    assert(VpnMInstallSocketProtectCallback(test_callback, &ctx) == 0);
    assert(VpnMInstallSocketProtectCallback(test_callback, &ctx) == -1);

    /* A callback failure must remain a failure to the native caller. */
    ctx.result = 7;
    ctx.release = 1;
    assert(VpnMProtectOutboundSocket(11) == -1);
    assert(ctx.calls == 1);

    /* Reinstall is permitted after a complete clear. */
    VpnMClearSocketProtectCallback();
    ctx.entered = 0;
    ctx.release = 0;
    ctx.result = 0;
    assert(VpnMInstallSocketProtectCallback(test_callback, &ctx) == 0);

    /* Start a callback and prove clear waits for its completion. */
    assert(pthread_create(&worker, NULL, protect_thread, &protect_result) == 0);
    wait_for_entered(&ctx);
    atomic_store(&clear_started, 0);
    atomic_store(&clear_finished, 0);
    assert(pthread_create(&clearer, NULL, clear_thread, NULL) == 0);
    while (!atomic_load(&clear_started)) { }

    /* Clear must still be blocked while the callback owns an in-flight lease. */
    struct timespec pause = {0, 30 * 1000 * 1000};
    (void)nanosleep(&pause, NULL);
    assert(atomic_load(&clear_finished) == 0);

    allow_callback_to_return(&ctx);
    assert(pthread_join(worker, NULL) == 0);
    assert(pthread_join(clearer, NULL) == 0);
    assert(atomic_load(&clear_finished) == 1);
    assert(protect_result == 0);

    /* After clear returns, the callback/context are no longer reachable. */
    assert(VpnMProtectOutboundSocket(13) == -1);
    assert(VpnMInstallSocketProtectCallback(test_callback, &ctx) == 0);
    VpnMClearSocketProtectCallback();

    (void)pthread_cond_destroy(&ctx.release_cond);
    (void)pthread_cond_destroy(&ctx.entered_cond);
    (void)pthread_mutex_destroy(&ctx.lock);

    puts("socket protector lifecycle tests: PASS");
    return 0;
}

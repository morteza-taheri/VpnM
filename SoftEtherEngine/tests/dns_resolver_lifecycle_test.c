#define _POSIX_C_SOURCE 200809L
#include "../android/vpnm_dns_resolver.h"

#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>

typedef struct TestContext
{
    pthread_mutex_t lock;
    pthread_cond_t entered_cond;
    pthread_cond_t release_cond;
    int entered;
    int release;
    int result;
    int calls;
} TestContext;

static int resolve_callback(void *opaque, const char *hostname,
                            VpnMDnsAddress *addresses, unsigned int capacity,
                            unsigned int *count)
{
    TestContext *ctx = (TestContext *)opaque;
    assert(strcmp(hostname, "vpn.example.test") == 0);
    assert(capacity >= 1);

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

    if (result == 0)
    {
        addresses[0].family = AF_INET;
        addresses[0].bytes[0] = 203;
        addresses[0].bytes[1] = 0;
        addresses[0].bytes[2] = 113;
        addresses[0].bytes[3] = 7;
        *count = 1;
    }
    return result;
}

static int resolve_over_capacity(void *opaque, const char *hostname,
                                 VpnMDnsAddress *addresses, unsigned int capacity,
                                 unsigned int *count)
{
    (void)opaque; (void)hostname; (void)addresses;
    *count = capacity + 1;
    return 0;
}

static int resolve_invalid_family(void *opaque, const char *hostname,
                                  VpnMDnsAddress *addresses, unsigned int capacity,
                                  unsigned int *count)
{
    (void)opaque; (void)hostname;
    assert(capacity >= 1);
    addresses[0].family = 0;
    *count = 1;
    return 0;
}

static void *resolve_thread(void *opaque)
{
    int *result = (int *)opaque;
    VpnMDnsAddress addresses[4];
    unsigned int count = 0;
    *result = VpnMResolveHostName("vpn.example.test", addresses, 4, &count);
    if (*result == 0)
    {
        assert(count == 1);
        assert(addresses[0].family == AF_INET);
        assert(addresses[0].bytes[3] == 7);
    }
    return NULL;
}

static atomic_int clear_started = 0;
static atomic_int clear_finished = 0;
static void *clear_thread(void *unused)
{
    (void)unused;
    atomic_store(&clear_started, 1);
    assert(VpnMClearDnsResolveCallback() == 0);
    atomic_store(&clear_finished, 1);
    return NULL;
}

int main(void)
{
    TestContext ctx = {
        PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER,
        PTHREAD_COND_INITIALIZER, 0, 0, 0, 0
    };
    VpnMDnsAddress addresses[4];
    unsigned int count = 0;
    pthread_t worker, clearer;
    int resolve_result = 123;

    assert(VpnMResolveHostName("vpn.example.test", addresses, 4, &count) == -1);
    assert(VpnMInstallDnsResolveCallback(NULL, &ctx) == -1);
    assert(VpnMInstallDnsResolveCallback(resolve_callback, &ctx) == 0);
    assert(VpnMInstallDnsResolveCallback(resolve_callback, &ctx) == -1);

    /* Invalid arguments and callback failure remain fail-closed. */
    assert(VpnMResolveHostName("", addresses, 4, &count) == -1);
    ctx.result = 9;
    ctx.release = 1;
    assert(VpnMResolveHostName("vpn.example.test", addresses, 4, &count) == -1);

    assert(VpnMClearDnsResolveCallback() == 0);

    /* A callback must not smuggle an over-capacity or invalid-family answer. */
    count = 99;
    assert(VpnMInstallDnsResolveCallback(resolve_over_capacity, NULL) == 0);
    assert(VpnMResolveHostName("vpn.example.test", addresses, 4, &count) == -1);
    assert(count == 0);
    assert(VpnMClearDnsResolveCallback() == 0);

    count = 99;
    assert(VpnMInstallDnsResolveCallback(resolve_invalid_family, NULL) == 0);
    assert(VpnMResolveHostName("vpn.example.test", addresses, 4, &count) == -1);
    assert(count == 0);
    assert(VpnMClearDnsResolveCallback() == 0);

    ctx.entered = 0;
    ctx.release = 0;
    ctx.result = 0;
    assert(VpnMInstallDnsResolveCallback(resolve_callback, &ctx) == 0);

    assert(pthread_create(&worker, NULL, resolve_thread, &resolve_result) == 0);
    (void)pthread_mutex_lock(&ctx.lock);
    while (!ctx.entered)
    {
        (void)pthread_cond_wait(&ctx.entered_cond, &ctx.lock);
    }
    (void)pthread_mutex_unlock(&ctx.lock);

    atomic_store(&clear_started, 0);
    atomic_store(&clear_finished, 0);
    assert(pthread_create(&clearer, NULL, clear_thread, NULL) == 0);
    while (!atomic_load(&clear_started)) { }
    struct timespec pause = {0, 30 * 1000 * 1000};
    (void)nanosleep(&pause, NULL);
    assert(atomic_load(&clear_finished) == 0);

    (void)pthread_mutex_lock(&ctx.lock);
    ctx.release = 1;
    (void)pthread_cond_broadcast(&ctx.release_cond);
    (void)pthread_mutex_unlock(&ctx.lock);

    assert(pthread_join(worker, NULL) == 0);
    assert(pthread_join(clearer, NULL) == 0);
    assert(resolve_result == 0);
    assert(atomic_load(&clear_finished) == 1);
    assert(VpnMResolveHostName("vpn.example.test", addresses, 4, &count) == -1);

    (void)pthread_cond_destroy(&ctx.release_cond);
    (void)pthread_cond_destroy(&ctx.entered_cond);
    (void)pthread_mutex_destroy(&ctx.lock);
    puts("DNS resolver lifecycle tests: PASS");
    return 0;
}

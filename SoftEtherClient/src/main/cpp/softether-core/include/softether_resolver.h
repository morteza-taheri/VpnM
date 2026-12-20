#ifndef SOFTETHER_RESOLVER_H
#define SOFTETHER_RESOLVER_H

#include <netdb.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Bounded asynchronous wrapper around the platform's blocking getaddrinfo().
 * A timed-out/cancelled caller may return while its isolated worker finishes.
 * The worker owns copied input and never observes caller/connection state.
 */
/* These are DSO-internal APIs. Hidden visibility prevents the test DSO's
 * resolver entry point from being interposed by libsoftether.so, which is
 * loaded first by the instrumentation process. */
#if defined(__GNUC__)
#define SE_RESOLVER_INTERNAL __attribute__((visibility("hidden")))
#else
#define SE_RESOLVER_INTERNAL
#endif

enum {
    SE_RESOLVE_OK = 0,
    SE_RESOLVE_ERROR = -1,
    SE_RESOLVE_CANCELLED = -2,
    SE_RESOLVE_TIMEOUT = -3,
    SE_RESOLVE_BUSY = -4
};

SE_RESOLVER_INTERNAL int se_resolve_addrinfo(const char *node, const char *service,
                        const struct addrinfo *hints, int timeout_ms,
                        const volatile int *cancel_flag,
                        struct addrinfo **result);

#ifdef SE_RESOLVER_TESTING
typedef int (*se_resolver_test_backend_t)(const char *node, const char *service,
                                          const struct addrinfo *hints,
                                          struct addrinfo **result, void *context);
SE_RESOLVER_INTERNAL int se_resolver_test_set_backend(se_resolver_test_backend_t backend, void *context);
int se_resolver_test_outstanding(void);
int se_resolver_test_worker_capacity(void);
#endif

#ifdef __cplusplus
}
#endif

#endif

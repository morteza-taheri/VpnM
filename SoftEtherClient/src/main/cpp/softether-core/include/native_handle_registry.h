#ifndef SOFTETHER_NATIVE_HANDLE_REGISTRY_H
#define SOFTETHER_NATIVE_HANDLE_REGISTRY_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Opaque 64-bit token: generation in high 32 bits, slot index + 1 in low 32. */
typedef uint64_t se_handle_token_t;

typedef enum {
    SE_HANDLE_ACCESS_NORMAL = 0,
    SE_HANDLE_ACCESS_INTERRUPT = 1
} se_handle_access_t;

typedef enum {
    SE_HANDLE_OK = 0,
    SE_HANDLE_INVALID_ARGUMENT = -1,
    SE_HANDLE_INVALID_TOKEN = -2,
    SE_HANDLE_TABLE_FULL = -3,
    SE_HANDLE_NOT_LIVE = -4,
    SE_HANDLE_ALREADY_CLOSING = -5,
    SE_HANDLE_INTERNAL_ERROR = -6
} se_handle_status_t;

typedef struct {
    se_handle_token_t token;
    void *connection;
    int active;
} se_handle_lease_t;

typedef void (*se_handle_interrupt_fn)(void *connection, void *context);
typedef void (*se_handle_destroy_fn)(void *connection, void *context);

/*
 * On success, ownership transfers to the registry. On failure, the caller
 * retains ownership and must destroy the object itself.
 */
se_handle_status_t se_handle_register(void *connection, se_handle_token_t *out_token);

/* Pin a connection. NORMAL is accepted only in LIVE; INTERRUPT in LIVE/CLOSING. */
se_handle_status_t se_handle_acquire(se_handle_token_t token,
                                     se_handle_access_t access,
                                     se_handle_lease_t *out_lease);

/* Release exactly one successful acquire. Do not copy or release a lease twice. */
se_handle_status_t se_handle_release(se_handle_lease_t *lease);

/*
 * Synchronous, single-owner close. The interrupt callback runs while the registry
 * still owns the object. New NORMAL calls are rejected before it runs. The registry
 * then rejects all new calls, waits for all admitted calls to release their leases,
 * invokes destroy exactly once, and retires the token generation.
 *
 * There is intentionally no timeout: a reporting timeout must never free an object
 * while a call is still using it. A blocked close remains blocked until calls drain.
 */
se_handle_status_t se_handle_close(se_handle_token_t token,
                                   se_handle_interrupt_fn interrupt_fn,
                                   se_handle_destroy_fn destroy_fn,
                                   void *context);

#ifdef __cplusplus
}
#endif
#endif

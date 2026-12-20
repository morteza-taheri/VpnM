#include "native_handle_registry.h"

#include <pthread.h>
#include <stddef.h>
#include <string.h>

#define SE_HANDLE_SLOT_COUNT 256u
#define SE_HANDLE_INDEX_MASK UINT64_C(0xffffffff)

typedef enum {
    SLOT_FREE = 0,
    SLOT_LIVE,
    SLOT_CLOSING,
    SLOT_DRAINING
} slot_state_t;

typedef struct {
    void *connection;
    uint32_t generation;
    uint32_t active_calls;
    slot_state_t state;
} handle_slot_t;

static handle_slot_t g_slots[SE_HANDLE_SLOT_COUNT];
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_drained = PTHREAD_COND_INITIALIZER;

static uint32_t next_generation(uint32_t generation) {
    generation++;
    return generation == 0 ? 1 : generation;
}

static se_handle_token_t make_token(uint32_t index, uint32_t generation) {
    return ((uint64_t)generation << 32) | ((uint64_t)index + 1u);
}

static int decode_token(se_handle_token_t token, uint32_t *index, uint32_t *generation) {
    uint32_t encoded_index = (uint32_t)(token & SE_HANDLE_INDEX_MASK);
    uint32_t encoded_generation = (uint32_t)(token >> 32);
    if (encoded_index == 0 || encoded_generation == 0) return 0;
    *index = encoded_index - 1u;
    *generation = encoded_generation;
    return *index < SE_HANDLE_SLOT_COUNT;
}

static handle_slot_t *find_slot_locked(se_handle_token_t token) {
    uint32_t index, generation;
    if (!decode_token(token, &index, &generation)) return NULL;
    handle_slot_t *slot = &g_slots[index];
    if (slot->generation != generation || slot->state == SLOT_FREE ||
        slot->connection == NULL) return NULL;
    return slot;
}

se_handle_status_t se_handle_register(void *connection, se_handle_token_t *out_token) {
    if (connection == NULL || out_token == NULL) return SE_HANDLE_INVALID_ARGUMENT;
    *out_token = 0;
    if (pthread_mutex_lock(&g_lock) != 0) return SE_HANDLE_INTERNAL_ERROR;

    for (uint32_t i = 0; i < SE_HANDLE_SLOT_COUNT; ++i) {
        handle_slot_t *slot = &g_slots[i];
        if (slot->state != SLOT_FREE) continue;
        if (slot->generation == 0) slot->generation = 1;
        slot->connection = connection;
        slot->active_calls = 0;
        slot->state = SLOT_LIVE;
        *out_token = make_token(i, slot->generation);
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_OK;
    }

    pthread_mutex_unlock(&g_lock);
    return SE_HANDLE_TABLE_FULL;
}

se_handle_status_t se_handle_acquire(se_handle_token_t token,
                                     se_handle_access_t access,
                                     se_handle_lease_t *out_lease) {
    if (out_lease == NULL || (access != SE_HANDLE_ACCESS_NORMAL &&
                              access != SE_HANDLE_ACCESS_INTERRUPT)) {
        return SE_HANDLE_INVALID_ARGUMENT;
    }
    memset(out_lease, 0, sizeof(*out_lease));
    if (pthread_mutex_lock(&g_lock) != 0) return SE_HANDLE_INTERNAL_ERROR;

    handle_slot_t *slot = find_slot_locked(token);
    if (slot == NULL) {
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_INVALID_TOKEN;
    }
    const int allowed = slot->state == SLOT_LIVE ||
        (access == SE_HANDLE_ACCESS_INTERRUPT && slot->state == SLOT_CLOSING);
    if (!allowed) {
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_NOT_LIVE;
    }
    if (slot->active_calls == UINT32_MAX) {
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_INTERNAL_ERROR;
    }

    slot->active_calls++;
    out_lease->token = token;
    out_lease->connection = slot->connection;
    out_lease->active = 1;
    pthread_mutex_unlock(&g_lock);
    return SE_HANDLE_OK;
}

se_handle_status_t se_handle_release(se_handle_lease_t *lease) {
    if (lease == NULL || !lease->active || lease->connection == NULL || lease->token == 0) {
        return SE_HANDLE_INVALID_ARGUMENT;
    }
    if (pthread_mutex_lock(&g_lock) != 0) return SE_HANDLE_INTERNAL_ERROR;

    handle_slot_t *slot = find_slot_locked(lease->token);
    if (slot == NULL || slot->connection != lease->connection || slot->active_calls == 0) {
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_INVALID_TOKEN;
    }

    slot->active_calls--;
    lease->active = 0;
    lease->connection = NULL;
    lease->token = 0;
    if (slot->state == SLOT_DRAINING && slot->active_calls == 0) {
        pthread_cond_broadcast(&g_drained);
    }
    pthread_mutex_unlock(&g_lock);
    return SE_HANDLE_OK;
}

se_handle_status_t se_handle_close(se_handle_token_t token,
                                   se_handle_interrupt_fn interrupt_fn,
                                   se_handle_destroy_fn destroy_fn,
                                   void *context) {
    if (token == 0 || destroy_fn == NULL) return SE_HANDLE_INVALID_ARGUMENT;
    if (pthread_mutex_lock(&g_lock) != 0) return SE_HANDLE_INTERNAL_ERROR;

    handle_slot_t *slot = find_slot_locked(token);
    if (slot == NULL) {
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_INVALID_TOKEN;
    }
    if (slot->state != SLOT_LIVE) {
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_ALREADY_CLOSING;
    }

    /* Claim sole close ownership before exposing the pointer to the callback. */
    slot->state = SLOT_CLOSING;
    void *connection = slot->connection;
    pthread_mutex_unlock(&g_lock);

    if (interrupt_fn != NULL) interrupt_fn(connection, context);

    if (pthread_mutex_lock(&g_lock) != 0) return SE_HANDLE_INTERNAL_ERROR;
    slot = find_slot_locked(token);
    if (slot == NULL || slot->state != SLOT_CLOSING || slot->connection != connection) {
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_INTERNAL_ERROR;
    }
    slot->state = SLOT_DRAINING;
    while (slot->active_calls != 0) {
        if (pthread_cond_wait(&g_drained, &g_lock) != 0) {
            /* Keep DRAINING and ownership: never free on a failed wait. */
            pthread_mutex_unlock(&g_lock);
            return SE_HANDLE_INTERNAL_ERROR;
        }
    }
    pthread_mutex_unlock(&g_lock);

    /* No admitted call can hold or newly acquire this pointer now. */
    destroy_fn(connection, context);

    if (pthread_mutex_lock(&g_lock) != 0) return SE_HANDLE_INTERNAL_ERROR;
    slot = find_slot_locked(token);
    if (slot == NULL || slot->state != SLOT_DRAINING ||
        slot->connection != connection || slot->active_calls != 0) {
        pthread_mutex_unlock(&g_lock);
        return SE_HANDLE_INTERNAL_ERROR;
    }
    slot->connection = NULL;
    slot->state = SLOT_FREE;
    slot->generation = next_generation(slot->generation);
    pthread_mutex_unlock(&g_lock);
    return SE_HANDLE_OK;
}

#include "vpnm_socket_protector.h"

#include <pthread.h>
#include <stddef.h>

static pthread_mutex_t g_gate_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_gate_idle = PTHREAD_COND_INITIALIZER;

static VpnMSocketProtectCallback g_callback = NULL;
static void *g_context = NULL;
static unsigned int g_in_flight = 0;
static int g_closing = 0;

int VpnMInstallSocketProtectCallback(VpnMSocketProtectCallback callback,
                                     void *context)
{
    if (callback == NULL)
    {
        return -1;
    }

    if (pthread_mutex_lock(&g_gate_lock) != 0)
    {
        return -1;
    }

    if (g_callback != NULL || g_closing || g_in_flight != 0)
    {
        (void)pthread_mutex_unlock(&g_gate_lock);
        return -1;
    }

    g_context = context;
    g_callback = callback;

    (void)pthread_mutex_unlock(&g_gate_lock);
    return 0;
}

int VpnMClearSocketProtectCallback(void)
{
    if (pthread_mutex_lock(&g_gate_lock) != 0)
    {
        return -1;
    }

    if (g_callback == NULL && g_in_flight == 0)
    {
        g_context = NULL;
        g_closing = 0;
        (void)pthread_mutex_unlock(&g_gate_lock);
        return 0;
    }

    /* Close admission first; callbacks already admitted retain a stable copy. */
    g_closing = 1;

    while (g_in_flight != 0)
    {
        if (pthread_cond_wait(&g_gate_idle, &g_gate_lock) != 0)
        {
            /*
             * A condition-variable failure is not recoverable safely: do not
             * release callback/context ownership while a callback may use it.
             * Leave the gate closed and retain the registration.
             */
            (void)pthread_mutex_unlock(&g_gate_lock);
            return -1;
        }
    }

    g_callback = NULL;
    g_context = NULL;
    g_closing = 0;

    (void)pthread_mutex_unlock(&g_gate_lock);
    return 0;
}

int VpnMProtectOutboundSocket(int socket_fd)
{
    VpnMSocketProtectCallback callback;
    void *context;
    int callback_result;

    if (socket_fd < 0)
    {
        return -1;
    }

    if (pthread_mutex_lock(&g_gate_lock) != 0)
    {
        return -1;
    }

    if (g_callback == NULL || g_closing)
    {
        (void)pthread_mutex_unlock(&g_gate_lock);
        return -1;
    }

    callback = g_callback;
    context = g_context;
    ++g_in_flight;

    (void)pthread_mutex_unlock(&g_gate_lock);

    /* Never hold the gate lock while calling into JNI/Kotlin. */
    callback_result = callback(context, socket_fd);

    if (pthread_mutex_lock(&g_gate_lock) != 0)
    {
        /*
         * A mutex failure here is unrecoverable; fail closed. The in-flight
         * count cannot be safely repaired, so teardown will remain blocked
         * rather than freeing a potentially referenced context.
         */
        return -1;
    }

    if (g_in_flight > 0)
    {
        --g_in_flight;
    }

    if (g_in_flight == 0)
    {
        (void)pthread_cond_broadcast(&g_gate_idle);
    }

    (void)pthread_mutex_unlock(&g_gate_lock);
    return callback_result == 0 ? 0 : -1;
}

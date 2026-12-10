#include "vpnm_dns_resolver.h"

#include <pthread.h>
#include <stddef.h>
#include <string.h>
#include <sys/socket.h>

static pthread_mutex_t g_dns_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_dns_idle = PTHREAD_COND_INITIALIZER;
static VpnMDnsResolveCallback g_dns_callback = NULL;
static void *g_dns_context = NULL;
static unsigned int g_dns_in_flight = 0;
static int g_dns_closing = 0;

int VpnMInstallDnsResolveCallback(VpnMDnsResolveCallback callback, void *context)
{
    if (callback == NULL || pthread_mutex_lock(&g_dns_lock) != 0)
    {
        return -1;
    }

    if (g_dns_callback != NULL || g_dns_closing || g_dns_in_flight != 0)
    {
        (void)pthread_mutex_unlock(&g_dns_lock);
        return -1;
    }

    g_dns_context = context;
    g_dns_callback = callback;
    (void)pthread_mutex_unlock(&g_dns_lock);
    return 0;
}

int VpnMClearDnsResolveCallback(void)
{
    if (pthread_mutex_lock(&g_dns_lock) != 0)
    {
        return -1;
    }

    if (g_dns_callback == NULL && g_dns_in_flight == 0)
    {
        g_dns_context = NULL;
        g_dns_closing = 0;
        (void)pthread_mutex_unlock(&g_dns_lock);
        return 0;
    }

    g_dns_closing = 1;
    while (g_dns_in_flight != 0)
    {
        if (pthread_cond_wait(&g_dns_idle, &g_dns_lock) != 0)
        {
            /* Retain the callback/context if the lifetime barrier is uncertain. */
            (void)pthread_mutex_unlock(&g_dns_lock);
            return -1;
        }
    }

    g_dns_callback = NULL;
    g_dns_context = NULL;
    g_dns_closing = 0;
    (void)pthread_mutex_unlock(&g_dns_lock);
    return 0;
}

int VpnMResolveHostName(
    const char *hostname,
    VpnMDnsAddress *addresses,
    unsigned int capacity,
    unsigned int *address_count)
{
    VpnMDnsResolveCallback callback;
    void *context;
    unsigned int count = 0;
    unsigned int i;
    int callback_result;

    if (address_count != NULL)
    {
        *address_count = 0;
    }
    if (hostname == NULL || hostname[0] == '\0' || addresses == NULL ||
        address_count == NULL || capacity == 0 || capacity > VPNM_DNS_MAX_ADDRESSES)
    {
        return -1;
    }

    if (pthread_mutex_lock(&g_dns_lock) != 0)
    {
        return -1;
    }
    if (g_dns_callback == NULL || g_dns_closing)
    {
        (void)pthread_mutex_unlock(&g_dns_lock);
        return -1;
    }

    callback = g_dns_callback;
    context = g_dns_context;
    ++g_dns_in_flight;
    (void)pthread_mutex_unlock(&g_dns_lock);

    callback_result = callback(context, hostname, addresses, capacity, &count);

    if (pthread_mutex_lock(&g_dns_lock) != 0)
    {
        /* Leave in-flight ownership outstanding rather than risk freeing context. */
        return -1;
    }
    if (g_dns_in_flight > 0)
    {
        --g_dns_in_flight;
    }
    if (g_dns_in_flight == 0)
    {
        (void)pthread_cond_broadcast(&g_dns_idle);
    }
    (void)pthread_mutex_unlock(&g_dns_lock);

    if (callback_result != 0 || count == 0 || count > capacity)
    {
        return -1;
    }

    for (i = 0; i < count; ++i)
    {
        if (addresses[i].family != AF_INET && addresses[i].family != AF_INET6)
        {
            return -1;
        }
    }

    *address_count = count;
    return 0;
}

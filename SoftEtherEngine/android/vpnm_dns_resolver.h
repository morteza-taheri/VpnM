#ifndef VPNM_DNS_RESOLVER_H
#define VPNM_DNS_RESOLVER_H

#ifdef __cplusplus
extern "C" {
#endif

#define VPNM_DNS_MAX_ADDRESSES 32
#define VPNM_DNS_ADDRESS_BYTES 16

typedef struct VpnMDnsAddress
{
    int family; /* AF_INET or AF_INET6 */
    unsigned char bytes[VPNM_DNS_ADDRESS_BYTES];
} VpnMDnsAddress;

typedef int (*VpnMDnsResolveCallback)(
    void *context,
    const char *hostname,
    VpnMDnsAddress *addresses,
    unsigned int capacity,
    unsigned int *address_count);

/* Install once before native DNS worker admission; duplicate installs fail. */
int VpnMInstallDnsResolveCallback(VpnMDnsResolveCallback callback, void *context);

/* Close admission and wait for all in-flight callbacks before freeing context. */
/* Never call clear from inside the DNS callback itself; it would wait on itself. */
int VpnMClearDnsResolveCallback(void);

/* Fail-closed. Returns zero only with at least one valid IPv4/IPv6 result. */
int VpnMResolveHostName(
    const char *hostname,
    VpnMDnsAddress *addresses,
    unsigned int capacity,
    unsigned int *address_count);

#ifdef __cplusplus
}
#endif

#endif

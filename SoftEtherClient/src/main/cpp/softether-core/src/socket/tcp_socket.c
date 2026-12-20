#include "softether_socket.h"
#include "softether_resolver.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <netdb.h>
#include <arpa/inet.h>
#include <poll.h>
#include <sys/time.h>
#include <time.h>
#include <netinet/tcp.h>
#include <android/log.h>

#define TAG "SoftEtherSocket"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

softether_socket_t* socket_create(int type) {
    softether_socket_t* sock = (softether_socket_t*)calloc(1, sizeof(softether_socket_t));
    if (sock == NULL) {
        LOGE("Failed to allocate socket structure");
        return NULL;
    }
    
    int socket_type = (type == SOCKET_TYPE_UDP) ? SOCK_DGRAM : SOCK_STREAM;
    sock->fd = socket(AF_INET, socket_type, 0);
    if (sock->fd < 0) {
        LOGE("Failed to create socket: %s", strerror(errno));
        free(sock);
        return NULL;
    }
    
    sock->type = type;
    sock->family = AF_INET;
    sock->connected = 0;
    sock->timeout_ms = SOCKET_TIMEOUT_MS;
    
    // Set non-blocking mode initially
    int flags = fcntl(sock->fd, F_GETFL, 0);
    fcntl(sock->fd, F_SETFL, flags | O_NONBLOCK);
    
    LOGD("Socket created: fd=%d, type=%d", sock->fd, type);
    return sock;
}

void socket_destroy(softether_socket_t* sock) {
    if (sock == NULL) {
        return;
    }
    
    if (sock->fd >= 0) {
        close(sock->fd);
        LOGD("Socket closed: fd=%d", sock->fd);
    }
    
    free(sock);
}

static uint64_t socket_monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
}

static int socket_remaining_ms(uint64_t deadline_ms) {
    uint64_t now = socket_monotonic_ms();
    if (now == 0 || now >= deadline_ms) return 0;
    uint64_t remaining = deadline_ms - now;
    return remaining > 2147483647ULL ? 2147483647 : (int)remaining;
}

int resolve_hostname_family_cancel(const char* hostname, int family,
                                   char* ip_buffer, size_t buffer_size,
                                   int timeout_ms, const volatile int* cancel_flag) {
    if (hostname == NULL || ip_buffer == NULL || buffer_size == 0 ||
        (family != AF_UNSPEC && family != AF_INET && family != AF_INET6) ||
        timeout_ms <= 0) return -1;

    struct in_addr in4;
    struct in6_addr in6;
    if ((family == AF_UNSPEC || family == AF_INET) &&
        inet_pton(AF_INET, hostname, &in4) == 1) {
        strncpy(ip_buffer, hostname, buffer_size - 1);
        ip_buffer[buffer_size - 1] = '\\0';
        return 0;
    }
    if ((family == AF_UNSPEC || family == AF_INET6) &&
        inet_pton(AF_INET6, hostname, &in6) == 1) {
        strncpy(ip_buffer, hostname, buffer_size - 1);
        ip_buffer[buffer_size - 1] = '\\0';
        return 0;
    }

    struct addrinfo hints;
    struct addrinfo* res = NULL;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = family;
    hints.ai_socktype = SOCK_STREAM;

    int rc = se_resolve_addrinfo(hostname, NULL, &hints, timeout_ms,
                                 cancel_flag, &res);
    if (rc != SE_RESOLVE_OK || res == NULL) {
        LOGD("Hostname resolution failed: %s (resolver=%d)", hostname, rc);
        return -1;
    }

    struct addrinfo* best = res;
    const void* src = NULL;
    if (best->ai_family == AF_INET)
        src = &((struct sockaddr_in*)best->ai_addr)->sin_addr;
    else if (best->ai_family == AF_INET6)
        src = &((struct sockaddr_in6*)best->ai_addr)->sin6_addr;

    int result = (src != NULL &&
        inet_ntop(best->ai_family, src, ip_buffer, buffer_size) != NULL) ? 0 : -1;
    freeaddrinfo(res);
    return result;
}

int resolve_hostname(const char* hostname, char* ip_buffer, size_t buffer_size) {
    return resolve_hostname_family_cancel(hostname, AF_UNSPEC, ip_buffer,
                                          buffer_size, SOCKET_TIMEOUT_MS, NULL);
}

int resolve_hostname_family(const char* hostname, int family,
                            char* ip_buffer, size_t buffer_size) {
    return resolve_hostname_family_cancel(hostname, family, ip_buffer,
                                          buffer_size, SOCKET_TIMEOUT_MS, NULL);
}

// Close and re-create sock->fd for the given address family, re-applying
// non-blocking mode and socket timeouts. No-op if the family already matches.
static int socket_recreate_for_family(softether_socket_t* sock, int family) {
    if (sock == NULL || (family != AF_INET && family != AF_INET6)) {
        return -1;
    }
    if (sock->fd >= 0 && sock->family == family) {
        return 0;
    }

    if (sock->fd >= 0) {
        close(sock->fd);
        sock->fd = -1;
    }

    int socket_type = (sock->type == SOCKET_TYPE_UDP) ? SOCK_DGRAM : SOCK_STREAM;
    sock->fd = socket(family, socket_type, 0);
    if (sock->fd < 0) {
        sock->family = AF_UNSPEC;
        LOGE("Failed to create socket family=%d: %s", family, strerror(errno));
        return -1;
    }
    sock->family = family;

    int flags = fcntl(sock->fd, F_GETFL, 0);
    fcntl(sock->fd, F_SETFL, flags | O_NONBLOCK);

    if (sock->timeout_ms > 0) {
        struct timeval tv;
        tv.tv_sec = sock->timeout_ms / 1000;
        tv.tv_usec = (sock->timeout_ms % 1000) * 1000;
        setsockopt(sock->fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        setsockopt(sock->fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    }

    LOGD("Socket recreated for family=%d: fd=%d", family, sock->fd);
    return 0;
}

// Attempt a non-blocking connect to a single resolved address.
// On success, sock->addr holds the connected peer address and 0 is returned.
// cancel_flag (may be NULL) is polled in 200 ms slices so a pending user cancel
// aborts the wait instead of running the full timeout.
static int try_connect_addr(softether_socket_t* sock, struct addrinfo* ai,
                            int timeout_ms, char* log_ip, size_t log_ip_size,
                            const volatile int* cancel_flag) {
    if (socket_recreate_for_family(sock, ai->ai_family) != 0) {
        return -1;
    }

    memset(&sock->addr, 0, sizeof(sock->addr));
    memcpy(&sock->addr, ai->ai_addr, ai->ai_addrlen);
    sock->addr_len = ai->ai_addrlen;

    if (log_ip && log_ip_size > 0) {
        const void* src = NULL;
        if (ai->ai_family == AF_INET) {
            src = &((struct sockaddr_in*)ai->ai_addr)->sin_addr;
        } else if (ai->ai_family == AF_INET6) {
            src = &((struct sockaddr_in6*)ai->ai_addr)->sin6_addr;
        }
        if (src != NULL) {
            inet_ntop(ai->ai_family, src, log_ip, log_ip_size);
        }
    }

    int result = connect(sock->fd, (struct sockaddr*)&sock->addr, sock->addr_len);

    if (result < 0 && errno == EINPROGRESS) {
        struct pollfd pfd;
        uint64_t connect_started_ms = socket_monotonic_ms();
        if (connect_started_ms == 0 ||
            UINT64_MAX - connect_started_ms < (uint64_t)timeout_ms) {
            errno = EIO;
            return -1;
        }
        const uint64_t connect_deadline_ms = connect_started_ms + (uint64_t)timeout_ms;
        pfd.fd = sock->fd;
        pfd.events = POLLOUT;

        // Use an absolute monotonic deadline. Counting requested poll slices
        // loses elapsed time when poll() is interrupted repeatedly by signals.
        // Recomputing the remaining budget after EINTR keeps this phase bounded.
        for (;;) {
            if (cancel_flag != NULL &&
                __atomic_load_n(cancel_flag, __ATOMIC_ACQUIRE)) {
                LOGE("Connection aborted by cancel flag");
                errno = ECANCELED;
                return -1;
            }

            int remaining = socket_remaining_ms(connect_deadline_ms);
            if (remaining <= 0) {
                result = 0;
                break;
            }
            int slice = (cancel_flag != NULL && remaining > 200) ? 200 : remaining;
            pfd.revents = 0;
            result = poll(&pfd, 1, slice);
            if (result < 0 && errno == EINTR) {
                continue;
            }
            if (result != 0) {
                break;
            }
        }

        if (cancel_flag != NULL &&
            __atomic_load_n(cancel_flag, __ATOMIC_ACQUIRE)) {
            LOGE("Connection aborted by cancel flag");
            errno = ECANCELED;
            return -1;
        }
        if (result < 0) {
            LOGE("Poll failed: %s", strerror(errno));
            return -1;
        } else if (result == 0) {
            LOGE("Connection timeout");
            return -1;
        }

        // Check if connection succeeded
        int so_error = 0;
        socklen_t len = sizeof(so_error);
        if (getsockopt(sock->fd, SOL_SOCKET, SO_ERROR, &so_error, &len) != 0) {
            LOGE("getsockopt(SO_ERROR) failed: %s", strerror(errno));
            return -1;
        }
        if (so_error != 0) {
            LOGE("Connection failed: %s", strerror(so_error));
            errno = so_error;
            return -1;
        }
    } else if (result < 0) {
        LOGE("Connect failed: %s", strerror(errno));
        return -1;
    }

    return 0;
}

int socket_connect_timeout_cancel(softether_socket_t* sock, const char* host, int port,
                                  int timeout_ms, const volatile int* cancel_flag) {
    if (sock == NULL || host == NULL || port <= 0 || port > 65535 || timeout_ms <= 0) {
        LOGE("Invalid socket connect arguments");
        return -1;
    }
    if (cancel_flag != NULL && __atomic_load_n(cancel_flag, __ATOMIC_ACQUIRE)) {
        errno = ECANCELED;
        return -1;
    }

    uint64_t started_ms = socket_monotonic_ms();
    if (started_ms == 0) return -1;
    uint64_t deadline_ms = started_ms + (uint64_t)timeout_ms;

    struct addrinfo hints;
    struct addrinfo* res = NULL;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;

    struct in_addr in4;
    struct in6_addr in6;
    if (inet_pton(AF_INET, host, &in4) == 1) hints.ai_family = AF_INET;
    else if (inet_pton(AF_INET6, host, &in6) == 1) hints.ai_family = AF_INET6;

    char port_str[16];
    snprintf(port_str, sizeof(port_str), "%d", port);
    int dns_budget = socket_remaining_ms(deadline_ms);
    if (dns_budget <= 0) { errno = ETIMEDOUT; return -1; }

    int rc = se_resolve_addrinfo(host, port_str, &hints, dns_budget,
                                 cancel_flag, &res);
    if (rc != SE_RESOLVE_OK || res == NULL) {
        if (rc == SE_RESOLVE_CANCELLED) errno = ECANCELED;
        else if (rc == SE_RESOLVE_TIMEOUT) errno = ETIMEDOUT;
        LOGE("Failed to resolve %s:%d (resolver=%d)", host, port, rc);
        return -1;
    }

    char last_ip[INET6_ADDRSTRLEN] = "";
    int attempts = 0;
    int first_family = (res->ai_family == AF_INET) ? AF_INET : AF_INET6;
    int second_family = (first_family == AF_INET) ? AF_INET6 : AF_INET;
    int connected = 0;

    for (int pass = 0; pass < 2 && !connected; ++pass) {
        int family = pass == 0 ? first_family : second_family;
        for (struct addrinfo* ai = res; ai != NULL; ai = ai->ai_next) {
            if (ai->ai_family != family) continue;
            if (cancel_flag != NULL &&
                __atomic_load_n(cancel_flag, __ATOMIC_ACQUIRE)) {
                errno = ECANCELED;
                goto connect_done;
            }
            int remaining = socket_remaining_ms(deadline_ms);
            if (remaining <= 0) { errno = ETIMEDOUT; goto connect_done; }
            attempts++;
            if (try_connect_addr(sock, ai, remaining, last_ip, sizeof(last_ip),
                                 cancel_flag) == 0) {
                connected = 1;
                break;
            }
            if (cancel_flag != NULL &&
                __atomic_load_n(cancel_flag, __ATOMIC_ACQUIRE)) {
                errno = ECANCELED;
                goto connect_done;
            }
        }
    }

connect_done:
    freeaddrinfo(res);
    if (!connected) {
        LOGE("Connect failed for %s:%d (%d attempts)", host, port, attempts);
        return -1;
    }

    int flags = fcntl(sock->fd, F_GETFL, 0);
    if (flags >= 0) (void)fcntl(sock->fd, F_SETFL, flags & ~O_NONBLOCK);
    sock->connected = 1;
    sock->timeout_ms = timeout_ms;
    LOGD("Connected to %s:%d", last_ip[0] ? last_ip : host, port);
    return 0;
}

int socket_connect_timeout(softether_socket_t* sock, const char* host, int port, int timeout_ms) {
    return socket_connect_timeout_cancel(sock, host, port, timeout_ms, NULL);
}

int socket_connect(softether_socket_t* sock, const char* host, int port) {
    return socket_connect_timeout(sock, host, port, SOCKET_TIMEOUT_MS);
}

int socket_disconnect(softether_socket_t* sock) {
    if (sock == NULL) {
        return -1;
    }
    
    if (sock->fd >= 0) {
        shutdown(sock->fd, SHUT_RDWR);
        close(sock->fd);
        sock->fd = -1;
    }
    
    sock->connected = 0;
    LOGD("Socket disconnected");
    return 0;
}

int socket_send_all(softether_socket_t* sock, const uint8_t* data, size_t len, int timeout_ms) {
    if (sock == NULL || !sock->connected) {
        LOGE("Socket not connected");
        return -1;
    }
    
    size_t total_sent = 0;
    
    while (total_sent < len) {
        struct pollfd pfd;
        pfd.fd = sock->fd;
        pfd.events = POLLOUT;

        int result = poll(&pfd, 1, timeout_ms);
        if (result < 0) {
            LOGE("Poll failed: %s", strerror(errno));
            return -1;
        } else if (result == 0) {
            LOGE("Send timeout");
            return -1;
        }
        
        ssize_t sent = send(sock->fd, data + total_sent, len - total_sent, MSG_NOSIGNAL);
        if (sent < 0) {
            if (errno == EINTR) {
                continue;
            }
            LOGE("Send failed: %s", strerror(errno));
            return -1;
        }
        
        total_sent += sent;
    }
    
    return (int)total_sent;
}

int socket_send(softether_socket_t* sock, const uint8_t* data, size_t len) {
    return socket_send_all(sock, data, len, sock->timeout_ms);
}

int socket_recv_all(softether_socket_t* sock, uint8_t* buffer, size_t len, int timeout_ms) {
    if (sock == NULL || !sock->connected) {
        LOGE("Socket not connected");
        return -1;
    }
    
    size_t total_received = 0;
    
    while (total_received < len) {
        struct pollfd pfd;
        pfd.fd = sock->fd;
        pfd.events = POLLIN;

        int result = poll(&pfd, 1, timeout_ms);
        if (result < 0) {
            LOGE("Poll failed: %s", strerror(errno));
            return -1;
        } else if (result == 0) {
            LOGE("Receive timeout");
            return -1;
        }
        
        ssize_t received = recv(sock->fd, buffer + total_received, len - total_received, 0);
        if (received < 0) {
            if (errno == EINTR) {
                continue;
            }
            LOGE("Receive failed: %s", strerror(errno));
            return -1;
        } else if (received == 0) {
            LOGE("Connection closed by peer");
            return -1;
        }
        
        total_received += received;
    }
    
    return (int)total_received;
}

int socket_recv(softether_socket_t* sock, uint8_t* buffer, size_t max_len) {
    return socket_recv_all(sock, buffer, max_len, sock->timeout_ms);
}

// Apply SO_RCVTIMEO / SO_SNDTIMEO to a raw socket fd.
//
// NATIVE-FIX-HANDSHAKE-TIMEOUT (P1): socket_connect_timeout() deliberately
// switches a freshly connected fd back to BLOCKING mode. On a blocking socket
// the ONLY thing that can interrupt a stalled recv()/send() is
// SO_RCVTIMEO / SO_SNDTIMEO; with the kernel default (0 = no timeout) a
// blocking recv() waits forever. That is the single root cause identified by
// AUDIT_AUTOCONNECT_LOGIC.md §1.2 and §5: the TLS handshake runs on such a
// socket, so SSL_do_handshake() could block indefinitely while holding
// g_openssl_lock + g_tls_use_lock.
//
// This is the single implementation of "give this fd the connect timeout".
// socket_set_timeout() (which takes a softether_socket_t*) delegates to it, and
// the connect paths in softether_protocol.c call it directly because they hold
// only the raw fd — the socket struct has already been destroyed by then.
//
// With a timeout applied, a stalled recv()/send() returns EAGAIN, which OpenSSL
// surfaces as SSL_ERROR_WANT_READ / WANT_WRITE. That is exactly the condition
// the existing retry loop in aes_wrapper.c (ssl_connect, max_attempts) already
// handles, so this helper makes that loop effective without modifying it.
//
// timeout_ms <= 0 is a deliberate no-op: the caller asked for no bound, and the
// kernel default is left in place.
//
// @return 0 on success (including the no-op case), -1 if fd < 0 or either
//   setsockopt failed.
int socket_apply_timeout(int fd, int timeout_ms) {
    if (fd < 0) {
        return -1;
    }
    if (timeout_ms <= 0) {
        return 0;
    }

    struct timeval tv;
    tv.tv_sec = timeout_ms / 1000;
    tv.tv_usec = (timeout_ms % 1000) * 1000;

    int rc_recv = setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    int rc_send = setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    if (rc_recv != 0 || rc_send != 0) {
        LOGE("Failed to apply socket timeout %d ms to fd=%d: %s",
             timeout_ms, fd, strerror(errno));
        return -1;
    }

    LOGD("Applied socket timeout %d ms to fd=%d (SO_RCVTIMEO+SO_SNDTIMEO)",
         timeout_ms, fd);
    return 0;
}

int socket_set_timeout(softether_socket_t* sock, int timeout_ms) {
    if (sock == NULL) {
        return -1;
    }
    
    sock->timeout_ms = timeout_ms;
    
    // Single implementation lives in socket_apply_timeout().
    return socket_apply_timeout(sock->fd, timeout_ms);
}

int socket_set_nodelay(softether_socket_t* sock, int enable) {
    if (sock == NULL) {
        return -1;
    }
    
    return setsockopt(sock->fd, IPPROTO_TCP, TCP_NODELAY, &enable, sizeof(enable));
}

int socket_set_keepalive(softether_socket_t* sock, int enable) {
    if (sock == NULL) {
        return -1;
    }
    
    return setsockopt(sock->fd, SOL_SOCKET, SO_KEEPALIVE, &enable, sizeof(enable));
}

int socket_is_connected(softether_socket_t* sock) {
    if (sock == NULL) {
        return 0;
    }
    return sock->connected;
}

int socket_get_error(softether_socket_t* sock) {
    if (sock == NULL || sock->fd < 0) {
        return EBADF;
    }
    
    int so_error;
    socklen_t len = sizeof(so_error);
    getsockopt(sock->fd, SOL_SOCKET, SO_ERROR, &so_error, &len);
    return so_error;
}

const char* socket_error_string(int error) {
    return strerror(error);
}

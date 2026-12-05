#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <netdb.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

/**
 * In-process DNS fallback for glibc getaddrinfo() on unrooted Android
 * where /etc/resolv.conf does not exist on the Android root filesystem.
 *
 * Queries 1.1.1.1:53 (fallback 8.8.8.8:53) for an IPv4 A record, then delegates
 * struct addrinfo allocation to real glibc getaddrinfo(ip_str, service, AI_NUMERICHOST)
 * so freeaddrinfo() and service/port resolution stay 100% native & ABI-safe.
 */

static int encode_qname(const char* host, uint8_t* out, size_t max_len) {
    size_t pos = 0;
    const char* p = host;
    while (*p) {
        const char* dot = strchr(p, '.');
        size_t len = dot ? (size_t)(dot - p) : strlen(p);
        if (len == 0) {
            if (dot) { p = dot + 1; continue; }
            break;
        }
        if (len > 63 || pos + 1 + len + 1 >= max_len) return -1;
        out[pos++] = (uint8_t)len;
        memcpy(out + pos, p, len);
        pos += len;
        if (!dot) break;
        p = dot + 1;
    }
    if (pos + 1 >= max_len) return -1;
    out[pos++] = 0;
    return (int)pos;
}

static int skip_dns_name(const uint8_t* buf, size_t len, size_t offset) {
    size_t pos = offset;
    int jumps = 0;
    while (pos < len) {
        uint8_t c = buf[pos];
        if (c == 0) return (int)(pos + 1);
        if ((c & 0xC0) == 0xC0) {
            if (pos + 2 > len) return -1;
            return (int)(pos + 2);
        }
        pos += 1 + c;
        if (++jumps > 64) return -1;
    }
    return -1;
}

static int query_udp_dns_a(const char* dns_ip, const char* host, char* ip_out, size_t ip_out_sz) {
    uint8_t query[512];
    memset(query, 0, sizeof(query));

    uint16_t txid = (uint16_t)((getpid() ^ (uintptr_t)host) & 0xFFFFu);
    query[0] = (uint8_t)(txid >> 8);
    query[1] = (uint8_t)(txid & 0xFF);
    query[2] = 0x01;  // RD = 1 (recursion desired)
    query[3] = 0x00;
    query[4] = 0x00;
    query[5] = 0x01;  // QDCOUNT = 1

    int qlen = encode_qname(host, query + 12, sizeof(query) - 16);
    if (qlen < 0) return 0;

    size_t off = 12 + (size_t)qlen;
    query[off++] = 0x00; query[off++] = 0x01;  // QTYPE = A (1)
    query[off++] = 0x00; query[off++] = 0x01;  // QCLASS = IN (1)

    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 0;

    struct timeval tv;
    tv.tv_sec = 2;
    tv.tv_usec = 500000;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct sockaddr_in dst;
    memset(&dst, 0, sizeof(dst));
    dst.sin_family = AF_INET;
    dst.sin_port = htons(53);
    if (inet_pton(AF_INET, dns_ip, &dst.sin_addr) != 1) {
        close(fd);
        return 0;
    }

    if (sendto(fd, query, off, 0, (struct sockaddr*)&dst, sizeof(dst)) != (ssize_t)off) {
        close(fd);
        return 0;
    }

    uint8_t resp[512];
    ssize_t rlen = recv(fd, resp, sizeof(resp), 0);
    close(fd);
    if (rlen < 12) return 0;

    if (resp[0] != query[0] || resp[1] != query[1]) return 0;
    if ((resp[3] & 0x0F) != 0) return 0;  // RCODE != NOERROR

    uint16_t qdcount = (uint16_t)((resp[4] << 8) | resp[5]);
    uint16_t ancount = (uint16_t)((resp[6] << 8) | resp[7]);
    if (ancount == 0) return 0;

    size_t pos = 12;
    for (uint16_t i = 0; i < qdcount; ++i) {
        int next = skip_dns_name(resp, (size_t)rlen, pos);
        if (next < 0 || (size_t)next + 4 > (size_t)rlen) return 0;
        pos = (size_t)next + 4;
    }

    for (uint16_t i = 0; i < ancount; ++i) {
        int next = skip_dns_name(resp, (size_t)rlen, pos);
        if (next < 0 || (size_t)next + 10 > (size_t)rlen) return 0;
        pos = (size_t)next;

        uint16_t rtype = (uint16_t)((resp[pos] << 8) | resp[pos + 1]);
        uint16_t rclass = (uint16_t)((resp[pos + 2] << 8) | resp[pos + 3]);
        uint16_t rdlen = (uint16_t)((resp[pos + 8] << 8) | resp[pos + 9]);
        pos += 10;

        if (pos + rdlen > (size_t)rlen) return 0;
        if (rtype == 1 && rclass == 1 && rdlen == 4) {
            snprintf(ip_out, ip_out_sz, "%u.%u.%u.%u",
                     resp[pos], resp[pos + 1], resp[pos + 2], resp[pos + 3]);
            return 1;
        }
        pos += rdlen;
    }
    return 0;
}

int getaddrinfo(const char* node, const char* service,
                const struct addrinfo* hints, struct addrinfo** res) {
    static int (*real_getaddrinfo)(const char*, const char*,
                                   const struct addrinfo*, struct addrinfo**) = NULL;
    if (!real_getaddrinfo) {
        real_getaddrinfo = dlsym(RTLD_NEXT, "getaddrinfo");
    }

    int rc = real_getaddrinfo(node, service, hints, res);
    if (rc == 0 || !node || node[0] == '\0') {
        return rc;
    }
    if (hints && (hints->ai_flags & AI_NUMERICHOST)) {
        return rc;
    }

    char ip_str[64];
    int resolved = 0;
    if (strcmp(node, "localhost") == 0) {
        strcpy(ip_str, "127.0.0.1");
        resolved = 1;
    } else if (query_udp_dns_a("1.1.1.1", node, ip_str, sizeof(ip_str)) ||
               query_udp_dns_a("8.8.8.8", node, ip_str, sizeof(ip_str))) {
        resolved = 1;
    }

    if (!resolved) {
        return rc;
    }

    struct addrinfo num_hints;
    if (hints) {
        num_hints = *hints;
    } else {
        memset(&num_hints, 0, sizeof(num_hints));
    }
    num_hints.ai_flags |= AI_NUMERICHOST;
    num_hints.ai_flags &= ~AI_CANONNAME;
    if (num_hints.ai_family == AF_INET6) {
        return rc;
    }
    num_hints.ai_family = AF_INET;
    return real_getaddrinfo(ip_str, service, &num_hints, res);
}

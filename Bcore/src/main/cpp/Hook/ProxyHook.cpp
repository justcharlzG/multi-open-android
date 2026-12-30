#include "ProxyHook.h"

#include "Dobby/dobby.h"
#include "Log.h"
#include "xdl.h"

#include <arpa/inet.h>
#include <atomic>
#include <cerrno>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <netdb.h>
#include <netinet/in.h>
#include <string>
#include <sys/socket.h>
#include <sys/types.h>
#include <unistd.h>
#include <unordered_map>

// ---------------------------------------------------------------------------
// Configuration / originals
// ---------------------------------------------------------------------------

using GetaddrinfoFunction = int (*)(const char *node, const char *service,
                                    const struct addrinfo *hints,
                                    struct addrinfo **res);
using ConnectFunction = int (*)(int sockfd, const struct sockaddr *addr,
                                socklen_t addrlen);
using SendtoFunction = ssize_t (*)(int sockfd, const void *buf, size_t len,
                                   int flags, const struct sockaddr *destAddr,
                                   socklen_t addrlen);
using SendmsgFunction = ssize_t (*)(int sockfd, const struct msghdr *msg,
                                    int flags);

static GetaddrinfoFunction orig_getaddrinfo = nullptr;
static ConnectFunction orig_connect = nullptr;
static SendtoFunction orig_sendto = nullptr;
static SendmsgFunction orig_sendmsg = nullptr;

static std::atomic<bool> gEnabled{false};
static std::atomic<int> gSocksPort{0};
static std::atomic<bool> gBlockUdp{true};
static std::mutex gInitMutex;
static bool gHooksInstalled = false;  // guarded by gInitMutex

// Reentrancy guard: while a hook body runs on this thread, nested calls into
// any hooked function (e.g. the real resolver inside orig_getaddrinfo using
// sendto for mDNS, or our own handshake helpers) pass straight through.
static thread_local bool tInHook = false;

struct HookGuard {
    bool entered;
    HookGuard() : entered(!tInHook) { tInHook = true; }
    ~HookGuard() {
        if (entered) tInHook = false;
    }
};

// ---------------------------------------------------------------------------
// Fake-IP pool: 198.18.0.0/15 (RFC 2544 benchmarking range), .0.1 upwards.
// ---------------------------------------------------------------------------

static constexpr uint32_t kFakeBase = (198u << 24) | (18u << 16);  // 198.18.0.0
static constexpr uint32_t kFakeMask = 0xFFFE0000u;                 // /15
static constexpr uint32_t kFakePoolSize = 1u << 17;                // 131072

static std::mutex gMapMutex;
static std::unordered_map<std::string, uint32_t> gDomainToFake;  // -> host order
static std::unordered_map<uint32_t, std::string> gFakeToDomain;  // host order ->
static uint32_t gNextOffset = 1;  // guarded by gMapMutex; 0 is never handed out

static bool isFakeIp(uint32_t hostOrderIp) {
    return (hostOrderIp & kFakeMask) == kFakeBase;
}

// Stable mapping for a domain; on pool wrap-around the oldest slot is reused
// and its previous domain mapping is dropped (a stale fake IP still held by
// the app would then resolve to the new domain -- unavoidable with a finite
// pool, and only after ~131k distinct domains in one process).
static uint32_t fakeIpForDomain(const std::string &domain) {
    std::lock_guard<std::mutex> lock(gMapMutex);
    auto it = gDomainToFake.find(domain);
    if (it != gDomainToFake.end()) return it->second;

    uint32_t ip = kFakeBase + gNextOffset;
    gNextOffset++;
    if (gNextOffset >= kFakePoolSize) gNextOffset = 1;

    auto old = gFakeToDomain.find(ip);
    if (old != gFakeToDomain.end()) {
        gDomainToFake.erase(old->second);
        gFakeToDomain.erase(old);
    }
    gDomainToFake[domain] = ip;
    gFakeToDomain[ip] = domain;
    return ip;
}

static bool domainForFakeIp(uint32_t hostOrderIp, std::string *out) {
    std::lock_guard<std::mutex> lock(gMapMutex);
    auto it = gFakeToDomain.find(hostOrderIp);
    if (it == gFakeToDomain.end()) return false;
    *out = it->second;
    return true;
}

// ---------------------------------------------------------------------------
// Address classification
// ---------------------------------------------------------------------------

// Ranges that always connect/send directly: loopback, RFC1918, link-local,
// plus 0.0.0.0/8 ("this host", treated as loopback by Linux connect()).
static bool isDirectIpv4(uint32_t ip) {  // host order
    uint32_t a = ip >> 24;
    uint32_t b = (ip >> 16) & 0xFF;
    if (a == 0 || a == 10 || a == 127) return true;
    if (a == 172 && b >= 16 && b <= 31) return true;
    if (a == 192 && b == 168) return true;
    if (a == 169 && b == 254) return true;
    return false;
}

static bool isDirectIpv6(const struct in6_addr *addr) {
    if (IN6_IS_ADDR_LOOPBACK(addr) || IN6_IS_ADDR_UNSPECIFIED(addr)) return true;
    if (IN6_IS_ADDR_LINKLOCAL(addr)) return true;        // fe80::/10
    if ((addr->s6_addr[0] & 0xFE) == 0xFC) return true;  // fc00::/7 unique-local
    return false;
}

// ::ffff:a.b.c.d -- a classic way to smuggle an IPv4 target past v6 checks.
static bool ipv4Mapped(const struct in6_addr *addr, uint32_t *outHostOrder) {
    static const uint8_t prefix[12] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF};
    if (memcmp(addr->s6_addr, prefix, sizeof(prefix)) != 0) return false;
    memcpy(outHostOrder, addr->s6_addr + 12, 4);
    *outHostOrder = ntohl(*outHostOrder);
    return true;
}

static std::string toLower(const char *s) {
    std::string out(s);
    for (char &c : out) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return out;
}

static bool endsWith(const std::string &s, const char *suffix) {
    size_t n = strlen(suffix);
    return s.size() >= n && s.compare(s.size() - n, n, suffix) == 0;
}

// localhost / *.localhost / *.local are resolved locally (hosts file / mDNS)
// and must keep working without the proxy.
static bool isLocalName(const std::string &lowerName) {
    return lowerName == "localhost" || endsWith(lowerName, ".localhost") ||
           endsWith(lowerName, ".local");
}

static bool isIpLiteral(const char *node) {
    struct in_addr v4;
    struct in6_addr v6;
    return inet_pton(AF_INET, node, &v4) == 1 ||
           inet_pton(AF_INET6, node, &v6) == 1;
}

// ---------------------------------------------------------------------------
// SOCKS5 handshake (no-auth, CONNECT). Uses ::send/::recv, which are not
// hooked; orig_connect bypasses the connect hook via the Dobby trampoline.
// ---------------------------------------------------------------------------

static bool sendAll(int fd, const uint8_t *buf, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = ::send(fd, buf + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

// Reads exactly len bytes -- never more, so proxied payload that arrives in
// the same segment as the SOCKS reply stays in the kernel buffer for the app.
static bool recvAll(int fd, uint8_t *buf, size_t len) {
    size_t got = 0;
    while (got < len) {
        ssize_t n = ::recv(fd, buf + got, len - got, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;  // proxy closed
        got += static_cast<size_t>(n);
    }
    return true;
}

// Exactly one of domain / ipv4NetOrder is used, selected by useDomain.
static bool socks5Connect(int fd, bool useDomain, const std::string &domain,
                          uint32_t ipv4NetOrder, uint16_t portNetOrder) {
    const uint8_t greeting[3] = {0x05, 0x01, 0x00};  // VER, 1 method, NO-AUTH
    if (!sendAll(fd, greeting, sizeof(greeting))) return false;
    uint8_t methodReply[2];
    if (!recvAll(fd, methodReply, sizeof(methodReply))) return false;
    if (methodReply[0] != 0x05 || methodReply[1] != 0x00) return false;

    uint8_t request[4 + 1 + 255 + 2];
    size_t pos = 0;
    request[pos++] = 0x05;  // VER
    request[pos++] = 0x01;  // CMD = CONNECT
    request[pos++] = 0x00;  // RSV
    if (useDomain) {
        if (domain.empty() || domain.size() > 255) return false;
        request[pos++] = 0x03;  // ATYP = domain name
        request[pos++] = static_cast<uint8_t>(domain.size());
        memcpy(request + pos, domain.data(), domain.size());
        pos += domain.size();
    } else {
        request[pos++] = 0x01;  // ATYP = IPv4
        memcpy(request + pos, &ipv4NetOrder, 4);
        pos += 4;
    }
    memcpy(request + pos, &portNetOrder, 2);
    pos += 2;
    if (!sendAll(fd, request, pos)) return false;

    uint8_t replyHead[4];
    if (!recvAll(fd, replyHead, sizeof(replyHead))) return false;
    if (replyHead[0] != 0x05 || replyHead[1] != 0x00) return false;  // REP
    size_t tailLen;
    switch (replyHead[3]) {  // ATYP of BND.ADDR
        case 0x01: tailLen = 4 + 2; break;
        case 0x04: tailLen = 16 + 2; break;
        case 0x03: {
            uint8_t lenByte;
            if (!recvAll(fd, &lenByte, 1)) return false;
            tailLen = lenByte + 2;
            break;
        }
        default: return false;
    }
    uint8_t tail[16 + 2];
    // tailLen for ATYP=3 can be up to 257; drain in chunks.
    size_t remaining = tailLen;
    while (remaining > 0) {
        size_t chunk = remaining < sizeof(tail) ? remaining : sizeof(tail);
        if (!recvAll(fd, tail, chunk)) return false;
        remaining -= chunk;
    }
    return true;
}

// Redirects an already-classified external TCP connect through the local
// SOCKS5 server. On failure the socket is closed and -1/ECONNREFUSED is
// returned: the fd is already connected to the proxy at that point, so
// leaving it open would let the app talk raw bytes to the proxy or retry
// into EISCONN. Trade-off: an app that also close()es after a failed
// connect risks closing a reused fd -- accepted, matching proxychains-style
// behaviour, and preferable to leaking traffic outside the proxy.
static int connectViaSocks(int fd, bool useDomain, const std::string &domain,
                           uint32_t ipv4NetOrder, uint16_t portNetOrder) {
    // Non-blocking semantics: a real non-blocking connect returns
    // -1/EINPROGRESS and the app polls for writability + SO_ERROR. We cannot
    // hand the app a half-finished SOCKS handshake, so the handshake is done
    // synchronously: temporarily clear O_NONBLOCK, bound it with 5s
    // send/recv timeouts, then restore flags and timeouts. The app therefore
    // sees either immediate success (0 -- legal even for O_NONBLOCK sockets)
    // or immediate ECONNREFUSED, never EINPROGRESS, at the cost of blocking
    // the calling thread for the duration of the local handshake.
    int flags = fcntl(fd, F_GETFL, 0);
    bool wasNonBlock = flags >= 0 && (flags & O_NONBLOCK) != 0;
    if (wasNonBlock) fcntl(fd, F_SETFL, flags & ~O_NONBLOCK);

    struct timeval oldRcv {};
    struct timeval oldSnd {};
    socklen_t tvLen = sizeof(oldRcv);
    getsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &oldRcv, &tvLen);
    tvLen = sizeof(oldSnd);
    getsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &oldSnd, &tvLen);
    struct timeval timeout {};
    timeout.tv_sec = 5;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));

    struct sockaddr_in proxyAddr {};
    proxyAddr.sin_family = AF_INET;
    proxyAddr.sin_port = htons(static_cast<uint16_t>(gSocksPort.load()));
    proxyAddr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);  // 127.0.0.1

    bool ok = orig_connect(fd, reinterpret_cast<struct sockaddr *>(&proxyAddr),
                           sizeof(proxyAddr)) == 0 &&
              socks5Connect(fd, useDomain, domain, ipv4NetOrder, portNetOrder);

    if (!ok) {
        ALOGE("ProxyHook: SOCKS5 connect failed (target=%s port=%u)",
              useDomain ? domain.c_str() : "(ipv4 literal)",
              static_cast<unsigned>(ntohs(portNetOrder)));
        ::close(fd);
        errno = ECONNREFUSED;
        return -1;
    }

    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &oldRcv, sizeof(oldRcv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &oldSnd, sizeof(oldSnd));
    if (wasNonBlock) fcntl(fd, F_SETFL, flags);
    return 0;
}

static int socketType(int fd) {
    int type = -1;
    socklen_t len = sizeof(type);
    if (getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &len) != 0) return -1;
    return type;
}

// ---------------------------------------------------------------------------
// getaddrinfo hook
// ---------------------------------------------------------------------------

static int parseServicePort(const char *service, uint16_t *outPortHostOrder) {
    if (service == nullptr) {
        *outPortHostOrder = 0;
        return 0;
    }
    char *end = nullptr;
    long value = strtol(service, &end, 10);
    if (end != service && *end == '\0' && value >= 0 && value <= 65535) {
        *outPortHostOrder = static_cast<uint16_t>(value);
        return 0;
    }
    // Service name ("https"): local /etc/services lookup, no network.
    struct servent *se = getservbyname(service, nullptr);
    if (se == nullptr) return -1;
    *outPortHostOrder = ntohs(static_cast<uint16_t>(se->s_port));
    return 0;
}

static int new_getaddrinfo(const char *node, const char *service,
                           const struct addrinfo *hints,
                           struct addrinfo **res) {
    HookGuard guard;
    if (!guard.entered || !gEnabled.load() || orig_getaddrinfo == nullptr) {
        if (orig_getaddrinfo == nullptr) return EAI_SYSTEM;
        return orig_getaddrinfo(node, service, hints, res);
    }
    // No node (AI_PASSIVE wildcard), IP literals and local names keep their
    // real answers; none of these need DNS for a public name.
    if (node == nullptr || node[0] == '\0' || isIpLiteral(node)) {
        return orig_getaddrinfo(node, service, hints, res);
    }
    std::string name = toLower(node);
    if (!name.empty() && name.back() == '.') name.pop_back();  // trailing dot
    if (isLocalName(name)) {
        return orig_getaddrinfo(node, service, hints, res);
    }
    if (hints != nullptr) {
        // Caller demanded numeric-only or a bind (passive) address: faking
        // either would change semantics / break bind(). Let libc answer.
        if ((hints->ai_flags & AI_NUMERICHOST) != 0 ||
            (hints->ai_flags & AI_PASSIVE) != 0) {
            return orig_getaddrinfo(node, service, hints, res);
        }
        if (hints->ai_family == AF_INET6) {
            // Force fallback to IPv4 (where the fake IP applies) instead of
            // letting libc resolve a real AAAA record that would bypass the
            // proxy. Well-behaved dual-stack code retries with AF_UNSPEC.
            return EAI_NONAME;
        }
        if (hints->ai_family != AF_UNSPEC && hints->ai_family != AF_INET) {
            return orig_getaddrinfo(node, service, hints, res);
        }
    }
    if (name.size() > 255) {  // cannot be carried in a SOCKS5 domain field
        ALOGE("ProxyHook: hostname too long, refusing resolution: %.64s...", node);
        return EAI_NONAME;
    }
    uint16_t port = 0;
    if (parseServicePort(service, &port) != 0) {
        // Unknown service: let libc produce its usual error. (It fails on
        // the service before any DNS lookup, so nothing leaks.)
        return orig_getaddrinfo(node, service, hints, res);
    }

    uint32_t fakeIp = fakeIpForDomain(name);

    // Allocated exactly the way bionic's getaddrinfo does (separate mallocs
    // for the node, ai_addr and ai_canonname) so the app's freeaddrinfo()
    // releases it correctly.
    struct addrinfo *ai =
            static_cast<struct addrinfo *>(calloc(1, sizeof(struct addrinfo)));
    struct sockaddr_in *sin = static_cast<struct sockaddr_in *>(
            calloc(1, sizeof(struct sockaddr_in)));
    if (ai == nullptr || sin == nullptr) {
        free(ai);
        free(sin);
        return EAI_MEMORY;
    }
    sin->sin_family = AF_INET;
    sin->sin_port = htons(port);
    sin->sin_addr.s_addr = htonl(fakeIp);

    int socktype = hints != nullptr ? hints->ai_socktype : 0;
    int protocol = hints != nullptr ? hints->ai_protocol : 0;
    if (socktype == 0) socktype = SOCK_STREAM;
    if (protocol == 0) {
        protocol = socktype == SOCK_DGRAM ? IPPROTO_UDP : IPPROTO_TCP;
    }
    ai->ai_flags = 0;
    ai->ai_family = AF_INET;
    ai->ai_socktype = socktype;
    ai->ai_protocol = protocol;
    ai->ai_addrlen = sizeof(struct sockaddr_in);
    ai->ai_addr = reinterpret_cast<struct sockaddr *>(sin);
    ai->ai_canonname = nullptr;
    if (hints != nullptr && (hints->ai_flags & AI_CANONNAME) != 0) {
        ai->ai_canonname = strdup(name.c_str());
    }
    ai->ai_next = nullptr;
    *res = ai;
    ALOGD("ProxyHook: getaddrinfo %s -> fake %u.%u.%u.%u:%u", name.c_str(),
          (fakeIp >> 24) & 0xFF, (fakeIp >> 16) & 0xFF, (fakeIp >> 8) & 0xFF,
          fakeIp & 0xFF, static_cast<unsigned>(port));
    return 0;
}

// ---------------------------------------------------------------------------
// connect hook
// ---------------------------------------------------------------------------

// Classifies an IPv4 target. Returns: 1 = handled (result in *out),
// 0 = connect directly with the original address.
static int handleIpv4Target(int fd, uint32_t ipHostOrder,
                            uint16_t portNetOrder, int *out) {
    if (isFakeIp(ipHostOrder)) {
        std::string domain;
        if (!domainForFakeIp(ipHostOrder, &domain)) {
            // Stale fake IP (mapping evicted on pool wrap, or fabricated by
            // the app): never let it out directly.
            ALOGE("ProxyHook: connect to unmapped fake IP %u.%u.%u.%u blocked",
                  (ipHostOrder >> 24) & 0xFF, (ipHostOrder >> 16) & 0xFF,
                  (ipHostOrder >> 8) & 0xFF, ipHostOrder & 0xFF);
            errno = ECONNREFUSED;
            *out = -1;
            return 1;
        }
        *out = connectViaSocks(fd, true, domain, 0, portNetOrder);
        return 1;
    }
    if (isDirectIpv4(ipHostOrder)) return 0;
    // Public IP literal: forward by address so hard-coded IPs cannot bypass
    // the proxy just by skipping DNS.
    *out = connectViaSocks(fd, false, std::string(), htonl(ipHostOrder),
                           portNetOrder);
    return 1;
}

static int new_connect(int fd, const struct sockaddr *addr, socklen_t addrlen) {
    HookGuard guard;
    if (!guard.entered || !gEnabled.load() || orig_connect == nullptr ||
        addr == nullptr || addrlen < sizeof(sa_family_t)) {
        if (orig_connect == nullptr) {
            errno = ENOSYS;
            return -1;
        }
        return orig_connect(fd, addr, addrlen);
    }

    int type = socketType(fd);
    if (type < 0) return orig_connect(fd, addr, addrlen);  // let libc report EBADF etc.

    if (addr->sa_family == AF_INET && addrlen >= sizeof(struct sockaddr_in)) {
        const auto *sin = reinterpret_cast<const struct sockaddr_in *>(addr);
        uint32_t ip = ntohl(sin->sin_addr.s_addr);
        if (type == SOCK_DGRAM) {
            // Connected UDP would use send(), which is not hooked; refuse
            // the connect itself when UDP is blocked (local targets exempt).
            if (gBlockUdp.load() && !isDirectIpv4(ip)) {
                errno = ECONNREFUSED;
                return -1;
            }
            return orig_connect(fd, addr, addrlen);
        }
        if (type != SOCK_STREAM) return orig_connect(fd, addr, addrlen);
        int result = 0;
        if (handleIpv4Target(fd, ip, sin->sin_port, &result)) return result;
        return orig_connect(fd, addr, addrlen);
    }

    if (addr->sa_family == AF_INET6 &&
        addrlen >= sizeof(struct sockaddr_in6)) {
        const auto *sin6 = reinterpret_cast<const struct sockaddr_in6 *>(addr);
        uint32_t mapped = 0;
        if (ipv4Mapped(&sin6->sin6_addr, &mapped)) {
            if (type == SOCK_DGRAM) {
                if (gBlockUdp.load() && !isDirectIpv4(mapped)) {
                    errno = ECONNREFUSED;
                    return -1;
                }
                return orig_connect(fd, addr, addrlen);
            }
            if (type != SOCK_STREAM) return orig_connect(fd, addr, addrlen);
            int result = 0;
            if (handleIpv4Target(fd, mapped, sin6->sin6_port, &result)) {
                return result;
            }
            return orig_connect(fd, addr, addrlen);
        }
        if (isDirectIpv6(&sin6->sin6_addr)) {
            return orig_connect(fd, addr, addrlen);
        }
        if (type == SOCK_DGRAM) {
            if (gBlockUdp.load()) {
                errno = ECONNREFUSED;
                return -1;
            }
            return orig_connect(fd, addr, addrlen);
        }
        if (type != SOCK_STREAM) return orig_connect(fd, addr, addrlen);
        // Public IPv6: we never hand out fake AAAA records, so there is no
        // domain to give the proxy. Block rather than leak around it.
        ALOGD("ProxyHook: public IPv6 connect blocked");
        errno = ECONNREFUSED;
        return -1;
    }

    // AF_UNIX, AF_NETLINK, AF_UNSPEC (UDP disconnect), ... : untouched.
    return orig_connect(fd, addr, addrlen);
}

// ---------------------------------------------------------------------------
// sendto / sendmsg hooks (UDP egress block)
// ---------------------------------------------------------------------------

// true if this destination must be blocked when blockUdp is on. All public
// UDP is blocked, including port 53: DNS is supposed to go through the
// getaddrinfo fake-IP path, so a raw DNS packet is a bypass attempt (and
// would leak the real resolver traffic / return real IPs).
static bool udpDestBlocked(const struct sockaddr *addr, socklen_t addrlen) {
    if (addr == nullptr || addrlen < sizeof(sa_family_t)) return false;
    if (addr->sa_family == AF_INET && addrlen >= sizeof(struct sockaddr_in)) {
        const auto *sin = reinterpret_cast<const struct sockaddr_in *>(addr);
        return !isDirectIpv4(ntohl(sin->sin_addr.s_addr));
    }
    if (addr->sa_family == AF_INET6 &&
        addrlen >= sizeof(struct sockaddr_in6)) {
        const auto *sin6 = reinterpret_cast<const struct sockaddr_in6 *>(addr);
        uint32_t mapped = 0;
        if (ipv4Mapped(&sin6->sin6_addr, &mapped)) return !isDirectIpv4(mapped);
        return !isDirectIpv6(&sin6->sin6_addr);
    }
    return false;  // AF_UNIX etc.
}

// For sendto/sendmsg with no explicit destination on a connected socket,
// inspect the peer instead.
static bool udpPeerBlocked(int fd) {
    struct sockaddr_storage peer {};
    socklen_t len = sizeof(peer);
    if (getpeername(fd, reinterpret_cast<struct sockaddr *>(&peer), &len) != 0) {
        return false;  // not connected: orig call will report the error
    }
    return udpDestBlocked(reinterpret_cast<struct sockaddr *>(&peer), len);
}

static bool shouldBlockUdp(int fd, const struct sockaddr *dest,
                           socklen_t addrlen) {
    if (!gBlockUdp.load()) return false;
    if (socketType(fd) != SOCK_DGRAM) return false;
    if (dest != nullptr) return udpDestBlocked(dest, addrlen);
    return udpPeerBlocked(fd);
}

static ssize_t new_sendto(int fd, const void *buf, size_t len, int flags,
                          const struct sockaddr *destAddr, socklen_t addrlen) {
    HookGuard guard;
    if (!guard.entered || !gEnabled.load() || orig_sendto == nullptr) {
        if (orig_sendto == nullptr) {
            errno = ENOSYS;
            return -1;
        }
        return orig_sendto(fd, buf, len, flags, destAddr, addrlen);
    }
    if (shouldBlockUdp(fd, destAddr, addrlen)) {
        errno = ECONNREFUSED;
        return -1;
    }
    return orig_sendto(fd, buf, len, flags, destAddr, addrlen);
}

static ssize_t new_sendmsg(int fd, const struct msghdr *msg, int flags) {
    HookGuard guard;
    if (!guard.entered || !gEnabled.load() || orig_sendmsg == nullptr) {
        if (orig_sendmsg == nullptr) {
            errno = ENOSYS;
            return -1;
        }
        return orig_sendmsg(fd, msg, flags);
    }
    const struct sockaddr *dest = nullptr;
    socklen_t addrlen = 0;
    if (msg != nullptr && msg->msg_name != nullptr) {
        dest = static_cast<const struct sockaddr *>(msg->msg_name);
        addrlen = msg->msg_namelen;
    }
    if (shouldBlockUdp(fd, dest, addrlen)) {
        errno = ECONNREFUSED;
        return -1;
    }
    return orig_sendmsg(fd, msg, flags);
}

// ---------------------------------------------------------------------------
// Installation
// ---------------------------------------------------------------------------

template<typename Function>
static bool installHook(void *target, void *replacement, Function *original,
                        const char *symbolName) {
    void *trampoline = nullptr;
    int result = DobbyHook(target, replacement, &trampoline);
    if (result != 0) {
        // Assume the target was not patched: calling it directly is the
        // original behaviour, which keeps pass-through safe.
        *original = reinterpret_cast<Function>(target);
        ALOGE("ProxyHook: could not hook libc %s (result=%d)", symbolName, result);
        return false;
    }
    if (trampoline == nullptr) {
        // Patched but no way back: leave original null so hooks fail closed
        // (ENOSYS/EAI_SYSTEM) instead of recursing into themselves.
        *original = nullptr;
        ALOGE("ProxyHook: hooked libc %s but got no trampoline", symbolName);
        return false;
    }
    *original = reinterpret_cast<Function>(trampoline);
    ALOGD("ProxyHook: hooked libc %s", symbolName);
    return true;
}

bool ProxyHook::init(int socksPort, bool blockUdp) {
    std::lock_guard<std::mutex> lock(gInitMutex);
    if (socksPort <= 0 || socksPort > 65535) {
        ALOGE("ProxyHook: invalid SOCKS port %d", socksPort);
        return false;
    }
    // Record configuration first so a repeat call can reconfigure a running
    // installation; hooks stay disabled until every hook is in place.
    gSocksPort.store(socksPort);
    gBlockUdp.store(blockUdp);
    if (gHooksInstalled) {
        gEnabled.store(true);
        ALOGD("ProxyHook: reconfigured (port=%d blockUdp=%d)", socksPort,
              blockUdp ? 1 : 0);
        return true;
    }

    void *handle = xdl_open("libc.so", XDL_DEFAULT);
    if (handle == nullptr) {
        ALOGE("ProxyHook: failed to open libc.so");
        return false;
    }
    void *getaddrinfoAddr = xdl_sym(handle, "getaddrinfo", nullptr);
    void *connectAddr = xdl_sym(handle, "connect", nullptr);
    void *sendtoAddr = xdl_sym(handle, "sendto", nullptr);
    void *sendmsgAddr = xdl_sym(handle, "sendmsg", nullptr);
    xdl_close(handle);

    if (getaddrinfoAddr == nullptr || connectAddr == nullptr ||
        sendtoAddr == nullptr || sendmsgAddr == nullptr) {
        ALOGE("ProxyHook: missing libc symbol (getaddrinfo=%p connect=%p "
              "sendto=%p sendmsg=%p), not installing",
              getaddrinfoAddr, connectAddr, sendtoAddr, sendmsgAddr);
        return false;
    }

    // Install all four before enabling: if any fails, gEnabled stays false
    // and whichever hooks did land simply pass through to their originals.
    bool ok = true;
    ok = installHook(getaddrinfoAddr, reinterpret_cast<void *>(new_getaddrinfo),
                     &orig_getaddrinfo, "getaddrinfo") && ok;
    ok = installHook(connectAddr, reinterpret_cast<void *>(new_connect),
                     &orig_connect, "connect") && ok;
    ok = installHook(sendtoAddr, reinterpret_cast<void *>(new_sendto),
                     &orig_sendto, "sendto") && ok;
    ok = installHook(sendmsgAddr, reinterpret_cast<void *>(new_sendmsg),
                     &orig_sendmsg, "sendmsg") && ok;
    if (!ok) {
        ALOGE("ProxyHook: installation incomplete, forwarding stays disabled");
        return false;
    }

    gHooksInstalled = true;
    gEnabled.store(true);
    ALOGD("ProxyHook: enabled (127.0.0.1:%d blockUdp=%d)", socksPort,
          blockUdp ? 1 : 0);
    return true;
}

bool ProxyHook::isEnabled() {
    return gEnabled.load();
}

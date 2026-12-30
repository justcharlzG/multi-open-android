#ifndef VIRTUALM_PROXYHOOK_H
#define VIRTUALM_PROXYHOOK_H

// In-process proxy forwarding for cloned apps.
//
// When enabled, libc getaddrinfo() answers public hostnames with fake IPs
// from the 198.18.0.0/15 benchmarking pool instead of doing real DNS, and
// libc connect() to a fake IP (or to any public IPv4 literal) is redirected
// to a local SOCKS5 server at 127.0.0.1:<socksPort>, which performs the real
// connection (by domain name for fake IPs, so DNS resolution happens at the
// proxy exit). Optionally all outbound UDP to public addresses is blocked,
// since SOCKS5 CONNECT here only carries TCP.
//
// This only intercepts code that goes through libc getaddrinfo/connect/
// sendto/sendmsg in this process. It is not a system-wide VPN: raw syscalls,
// io_uring, or a statically linked resolver would bypass it.
class ProxyHook {
public:
    // Installs the hooks (first call) and records the configuration.
    // Idempotent: later calls only update socksPort/blockUdp and return true,
    // they never hook twice. Returns false (and leaves forwarding disabled,
    // hooks pass through to the originals) if the port is invalid or any
    // libc symbol cannot be resolved/hooked. Never crashes on failure.
    static bool init(int socksPort, bool blockUdp);

    static bool isEnabled();
};

#endif // VIRTUALM_PROXYHOOK_H

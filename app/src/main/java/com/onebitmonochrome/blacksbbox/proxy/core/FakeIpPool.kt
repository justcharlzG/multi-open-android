package com.onebitmonochrome.blacksbbox.proxy.core

/**
 * Fake IP 池：198.18.0.0/15（RFC 2544 基准测试网段，sing-box fakeip 默认网段）。
 *
 * 用途：克隆进程 hook 层拦截 DNS 时，给域名分配一个 fake IP 返回；
 * 之后连接这个 fake IP 时，hook 层反查出原域名，再把域名交给本地 socks inbound
 * （socks5 域名地址类型），由 sing-box 在代理出口侧解析，避免本地 DNS 泄漏。
 *
 * 本文件是与 native 实现同算法的纯 Kotlin 版，供单元测试与文档对照：
 * - 顺序分配：从 198.18.0.1 起逐个递增（跳过网段首地址 198.18.0.0 与末地址 198.19.255.255）；
 * - 同域名稳定：域名规范化（小写、去尾部点）后查表，命中返回同一 IP 并刷新 LRU；
 * - 池满 LRU 淘汰：淘汰最久未用的域名，并复用它占的 IP 给新域名。
 *
 * 注意：Kotlin 版与 native 版是两份独立状态，不能混用同一进程的分配结果；
 * 运行时以 hook 层 native 分配为准，本版只用于验证算法与对照行为。
 */
object FakeIpPool {

    /** 网段起始地址。 */
    const val NETWORK: String = "198.18.0.0"

    /** 网段前缀长度。 */
    const val PREFIX_LENGTH: Int = 15

    /** 第一个可分配地址。 */
    const val FIRST_IP: String = "198.18.0.1"

    /** 最后一个可分配地址。 */
    const val LAST_IP: String = "198.19.255.254"

    /** 可分配地址总数：2^17 - 2（去掉首尾两个地址）。 */
    const val CAPACITY: Int = (1 shl 17) - 2

    // 198.18.0.0 的 32 位整数表示。
    private const val BASE: Long = (198L shl 24) or (18L shl 16)

    internal fun ipOfIndex(index: Int): String {
        val value = BASE + index
        return "${(value shr 24) and 0xFF}.${(value shr 16) and 0xFF}." +
            "${(value shr 8) and 0xFF}.${value and 0xFF}"
    }

    /**
     * Fake IP 分配器。线程安全。
     *
     * @param capacity 池容量，默认用满整个 /15；测试时可传小值验证 LRU 淘汰。
     */
    class FakeIpAllocator(
        private val capacity: Int = CAPACITY,
    ) {
        init {
            require(capacity in 1..CAPACITY) { "Fake IP 池容量必须在 1..$CAPACITY 之间，实际为 $capacity" }
        }

        // accessOrder = true：get 命中即刷新为最近使用，迭代首项即最久未用。
        private val domainToIp = LinkedHashMap<String, String>(64, 0.75f, true)
        private val ipToDomain = HashMap<String, String>()
        private var nextIndex = 1 // 下一个顺序分配的下标，1 对应 198.18.0.1

        /** 当前已分配的域名数。 */
        val size: Int
            @Synchronized get() = domainToIp.size

        /**
         * 为域名分配（或返回已分配的）fake IP。同域名多次调用返回同一 IP。
         * 池满时淘汰最久未用的域名并复用其 IP。
         */
        @Synchronized
        fun allocate(domain: String): String {
            val key = normalize(domain)
            domainToIp[key]?.let { return it }

            val ip: String
            if (domainToIp.size < capacity) {
                ip = ipOfIndex(nextIndex)
                nextIndex++
            } else {
                // 池满：淘汰 LRU 域名，复用它的 IP，保证 IP 始终落在池内。
                val eldest = domainToIp.entries.first()
                ip = eldest.value
                ipToDomain.remove(ip)
                domainToIp.remove(eldest.key)
            }
            domainToIp[key] = ip
            ipToDomain[ip] = key
            return ip
        }

        /**
         * 反查 fake IP 对应的域名；未分配或已被淘汰返回 null。
         * 命中视为一次使用，刷新该域名的 LRU 位置。
         */
        @Synchronized
        fun lookup(ip: String): String? {
            val domain = ipToDomain[ip.trim()] ?: return null
            domainToIp[domain] // 刷新 LRU
            return domain
        }

        private fun normalize(domain: String): String {
            val normalized = domain.trim().lowercase().trimEnd('.')
            require(normalized.isNotEmpty()) { "域名不能为空" }
            return normalized
        }
    }
}

/** 顶层别名，方便直接 `FakeIpAllocator()` 使用，与 [FakeIpPool.FakeIpAllocator] 是同一类。 */
typealias FakeIpAllocator = FakeIpPool.FakeIpAllocator

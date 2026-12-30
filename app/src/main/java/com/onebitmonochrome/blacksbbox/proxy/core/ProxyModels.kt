package com.onebitmonochrome.blacksbbox.proxy.core

/**
 * 一个克隆实例的唯一标识：BlackBox 的 userId + 目标包名。
 * 同一包名在不同 userId 下是互相独立的克隆，代理分配也互不影响。
 */
data class CloneKey(
    val userId: Int,
    val packageName: String,
)

/**
 * 一个克隆实例的代理分配。
 *
 * @property nodeId 订阅节点 id；null 表示不走代理（直连），该克隆不会出现在 sing-box 配置里。
 * @property localPort 本地 socks inbound 端口（127.0.0.1）；0 表示尚未分配。
 *   nodeId 非空时必须先用 PortAllocator 分配端口再启动 sing-box。
 * @property blockUdp 是否在克隆进程 hook 层拦截 UDP（默认拦截，避免 UDP 绕过 socks 代理直连泄漏）。
 *   注意：此字段不进 sing-box 配置，由 hook 层读取执行。
 */
data class ProxyAssignment(
    val userId: Int,
    val packageName: String,
    val nodeId: String?,
    val localPort: Int,
    val blockUdp: Boolean = true,
) {
    val cloneKey: CloneKey
        get() = CloneKey(userId, packageName)

    /** 是否走代理（nodeId 非空）。 */
    val isProxied: Boolean
        get() = nodeId != null
}

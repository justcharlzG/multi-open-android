package com.onebitmonochrome.blacksbbox.proxy.subscription

/**
 * 一个可用的代理节点。
 *
 * [type] 为 sing-box outbound 类型（如 shadowsocks、vmess、vless、trojan、
 * hysteria2、tuic、socks、http）。[outboundJson] 为 sing-box outbound 对象
 * 的 JSON 字符串，其中 tag 字段恒等于 [id]。
 */
data class ProxyNode(
    val id: String,
    val name: String,
    val type: String,
    val server: String,
    val serverPort: Int,
    val outboundJson: String
)

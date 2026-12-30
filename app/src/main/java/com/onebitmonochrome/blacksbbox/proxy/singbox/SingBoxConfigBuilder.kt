package com.onebitmonochrome.blacksbbox.proxy.singbox

import com.onebitmonochrome.blacksbbox.proxy.core.MiniJson
import com.onebitmonochrome.blacksbbox.proxy.core.ProxyAssignment
import com.onebitmonochrome.blacksbbox.proxy.subscription.ProxyNode

/**
 * 生成完整的 sing-box 配置 JSON。
 *
 * 结构：
 * - log：level=warn；
 * - dns：只用 local 服务器。域名解析不在 sing-box 里做——克隆进程 hook 层用 fake IP
 *   把域名原样交给 socks inbound，由代理出口侧解析；这里的 local 仅作兜底，
 *   避免 sing-box 因缺 DNS 配置报错或走默认远程 DNS 泄漏；
 * - inbounds：每个走代理的克隆一个 socks inbound，监听 127.0.0.1:localPort，
 *   tag 为 "in-<userId>-<包名清洗后>"（非字母数字下划线连字符的字符替换为 '-'）；
 * - outbounds：实际用到的订阅节点（outboundJson 原样嵌入，其 tag 必须等于节点 id）+ direct；
 * - route：每条规则把一个 inbound 绑定到对应节点 outbound，final 为 direct。
 *
 * nodeId 为 null 的克隆（直连）不进配置。校验失败抛 IllegalArgumentException（中文原因）：
 * 节点缺失、端口未分配/冲突、outboundJson 非法或 tag 与节点 id 不一致等。
 */
object SingBoxConfigBuilder {

    private const val DIRECT_TAG = "direct"

    private class Inbound(val tag: String, val port: Int, val nodeId: String)

    fun build(assignments: List<ProxyAssignment>, nodes: List<ProxyNode>): String {
        val nodesById = LinkedHashMap<String, ProxyNode>()
        for (node in nodes) {
            if (nodesById.put(node.id, node) != null) {
                throw IllegalArgumentException("订阅节点 id 重复：${node.id}")
            }
        }

        val proxied = assignments.filter { it.nodeId != null }

        // 逐条校验并收集 inbound 信息。
        val inbounds = ArrayList<Inbound>()
        val usedPorts = HashMap<Int, ProxyAssignment>()
        val usedTags = HashSet<String>()
        val usedNodeIds = LinkedHashSet<String>()
        val seenClones = HashSet<Pair<Int, String>>()

        for (assignment in proxied) {
            val nodeId = assignment.nodeId!! // 已过滤非空
            if (!seenClones.add(assignment.userId to assignment.packageName)) {
                throw IllegalArgumentException(
                    "克隆重复分配代理：userId=${assignment.userId}，包名=${assignment.packageName}",
                )
            }
            val node = nodesById[nodeId]
                ?: throw IllegalArgumentException(
                    "克隆 ${assignment.packageName}（userId=${assignment.userId}）" +
                        "绑定的节点不存在：$nodeId（订阅可能已更新，请重新选择节点）",
                )
            if (assignment.localPort == 0) {
                throw IllegalArgumentException(
                    "克隆 ${assignment.packageName}（userId=${assignment.userId}）" +
                        "尚未分配本地端口，请先用 PortAllocator 分配",
                )
            }
            if (assignment.localPort !in 1..65535) {
                throw IllegalArgumentException(
                    "克隆 ${assignment.packageName}（userId=${assignment.userId}）" +
                        "的本地端口非法：${assignment.localPort}",
                )
            }
            val conflict = usedPorts.put(assignment.localPort, assignment)
            if (conflict != null) {
                throw IllegalArgumentException(
                    "本地端口冲突：${assignment.localPort} 同时分配给了 " +
                        "${conflict.packageName}（userId=${conflict.userId}）和 " +
                        "${assignment.packageName}（userId=${assignment.userId}）",
                )
            }
            val tag = inboundTag(assignment.userId, assignment.packageName)
            if (!usedTags.add(tag)) {
                throw IllegalArgumentException(
                    "inbound tag 冲突：$tag（包名清洗后重名，请检查克隆列表）",
                )
            }
            validateOutboundJson(node)
            usedNodeIds.add(nodeId)
            inbounds.add(Inbound(tag, assignment.localPort, nodeId))
        }

        val sb = StringBuilder()
        sb.append('{')
        sb.append("\"log\":{\"level\":\"warn\"},")
        sb.append("\"dns\":{\"servers\":[{\"type\":\"local\",\"tag\":\"local\"}],\"final\":\"local\"},")

        sb.append("\"inbounds\":[")
        inbounds.forEachIndexed { index, inbound ->
            if (index > 0) sb.append(',')
            sb.append("{\"type\":\"socks\",\"tag\":").append(MiniJson.quote(inbound.tag))
            sb.append(",\"listen\":\"127.0.0.1\",\"listen_port\":").append(inbound.port)
            sb.append('}')
        }
        sb.append("],")

        sb.append("\"outbounds\":[")
        var firstOutbound = true
        for (nodeId in usedNodeIds) {
            if (!firstOutbound) sb.append(',')
            firstOutbound = false
            // outboundJson 原样嵌入（已校验是合法 JSON 对象且 tag == 节点 id）。
            sb.append(nodesById.getValue(nodeId).outboundJson.trim())
        }
        if (!firstOutbound) sb.append(',')
        sb.append("{\"type\":\"direct\",\"tag\":\"").append(DIRECT_TAG).append("\"}")
        sb.append("],")

        sb.append("\"route\":{\"rules\":[")
        inbounds.forEachIndexed { index, inbound ->
            if (index > 0) sb.append(',')
            sb.append("{\"inbound\":[").append(MiniJson.quote(inbound.tag)).append(']')
            sb.append(",\"outbound\":").append(MiniJson.quote(inbound.nodeId))
            sb.append('}')
        }
        sb.append("],\"final\":\"").append(DIRECT_TAG).append("\"}")

        sb.append('}')
        return sb.toString()
    }

    /** inbound tag："in-<userId>-<清洗后的包名>"，清洗把 [^A-Za-z0-9_-] 替换为 '-'。 */
    fun inboundTag(userId: Int, packageName: String): String {
        val sanitized = buildString(packageName.length) {
            for (ch in packageName) {
                append(
                    if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-') {
                        ch
                    } else {
                        '-'
                    },
                )
            }
        }
        return "in-$userId-$sanitized"
    }

    /**
     * 校验节点的 outboundJson：必须是 JSON 对象，且 tag 字段等于节点 id
     * （route 规则按 nodeId 引用 outbound，tag 对不上 sing-box 会启动失败）。
     */
    private fun validateOutboundJson(node: ProxyNode) {
        val parsed = try {
            MiniJson.parse(node.outboundJson)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("节点 ${node.id} 的 outboundJson 不是合法 JSON：${e.message}")
        }
        val obj = parsed as? Map<*, *>
            ?: throw IllegalArgumentException("节点 ${node.id} 的 outboundJson 必须是 JSON 对象")
        val tag = obj["tag"] as? String
            ?: throw IllegalArgumentException("节点 ${node.id} 的 outboundJson 缺少 tag 字段")
        if (tag != node.id) {
            throw IllegalArgumentException(
                "节点 ${node.id} 的 outboundJson 中 tag 为 $tag，与节点 id 不一致",
            )
        }
        if (obj["type"] !is String) {
            throw IllegalArgumentException("节点 ${node.id} 的 outboundJson 缺少 type 字段")
        }
    }
}

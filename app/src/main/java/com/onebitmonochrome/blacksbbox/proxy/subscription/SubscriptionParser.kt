package com.onebitmonochrome.blacksbbox.proxy.subscription

import java.security.MessageDigest

/**
 * 订阅内容解析：自动识别 Clash YAML、base64/明文 URI 列表、sing-box JSON
 * 三种格式，统一转成 [ProxyNode]（outboundJson 为 sing-box outbound 对象，
 * tag 恒等于节点 id）。解析失败抛 [IllegalArgumentException] 并带中文原因。
 *
 * 纯 JVM 实现：不依赖 org.json / android.util.Base64，单元测试可直接跑。
 * 单个不支持的协议或损坏的条目会被跳过；全部条目都不可用时才抛异常。
 */
object SubscriptionParser {

    private val CLASH_PROXIES_LINE = Regex("""(?m)^(proxies|Proxy)\s*:""")
    private val FILTERED_TYPES = setOf("direct", "block", "dns", "selector", "urltest")

    fun parse(content: String): List<ProxyNode> {
        val trimmed = content.trim().trimStart('\uFEFF').trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("订阅内容为空")
        return parseInternal(trimmed, depth = 0)
    }

    private fun parseInternal(text: String, depth: Int): List<ProxyNode> {
        if (depth > 2) throw IllegalArgumentException("订阅内容嵌套编码层数过多，无法识别")
        return when {
            text.startsWith("{") || text.startsWith("[") -> parseSingBoxJson(text)
            CLASH_PROXIES_LINE.containsMatchIn(text) -> parseClash(text)
            text.contains("://") -> parseUriList(text)
            else -> {
                // 尝试整体 base64 解码（URI 列表 / Clash YAML / sing-box JSON 都可能被编码）
                val decoded = tryDecodeBase64Text(text)
                    ?: throw IllegalArgumentException(
                        "无法识别的订阅格式：既不是 Clash YAML、sing-box JSON、URI 列表，也不是 base64 编码内容"
                    )
                val inner = decoded.trim().trimStart('\uFEFF').trim()
                if (inner.isEmpty() ||
                    !(inner.startsWith("{") || inner.startsWith("[") ||
                        CLASH_PROXIES_LINE.containsMatchIn(inner) || inner.contains("://"))
                ) {
                    throw IllegalArgumentException("base64 解码后仍无法识别订阅格式")
                }
                parseInternal(inner, depth + 1)
            }
        }
    }

    // ------------------------------------------------------------------
    // 节点组装
    // ------------------------------------------------------------------

    /** outbound 中 tag 先占位，finalize 时回填真实 id。 */
    private class RawNode(
        val name: String,
        val type: String,
        val server: String,
        val port: Int,
        val outbound: LinkedHashMap<String, Any?>,
        val preferredId: String? = null
    )

    private fun finalize(raws: List<RawNode>, emptyMessage: String): List<ProxyNode> {
        if (raws.isEmpty()) throw IllegalArgumentException(emptyMessage)
        val used = HashSet<String>()
        return raws.map { raw ->
            var id = raw.preferredId?.takeIf { it.isNotBlank() }
                ?: stableId(raw.type, raw.server, raw.port, raw.name)
            if (id in used) {
                var suffix = 2
                while ("$id-$suffix" in used) suffix++
                id = "$id-$suffix"
            }
            used.add(id)
            raw.outbound["tag"] = id
            ProxyNode(
                id = id,
                name = raw.name,
                type = raw.type,
                server = raw.server,
                serverPort = raw.port,
                outboundJson = JsonMini.stringify(raw.outbound)
            )
        }
    }

    /** type+server+port+name 哈希生成的稳定短 id（纯字母数字）。 */
    private fun stableId(type: String, server: String, port: Int, name: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$type|$server|$port|$name".toByteArray(Charsets.UTF_8))
        val hex = StringBuilder()
        for (i in 0 until 6) hex.append("%02x".format(digest[i].toInt() and 0xFF))
        return "n$hex"
    }

    private fun newOutbound(type: String, server: String, port: Int): LinkedHashMap<String, Any?> =
        linkedMapOf<String, Any?>(
            "type" to type, "tag" to "", "server" to server, "server_port" to port
        )

    private class TlsOpts(
        var enabled: Boolean = false,
        var serverName: String? = null,
        var insecure: Boolean = false,
        var alpn: List<String> = emptyList(),
        var realityPublicKey: String? = null,
        var realityShortId: String? = null,
        var fingerprint: String? = null,
        var disableSni: Boolean = false
    ) {
        fun toMap(): Map<String, Any?>? {
            if (!enabled && realityPublicKey.isNullOrBlank()) return null
            val m = LinkedHashMap<String, Any?>()
            m["enabled"] = true
            if (!serverName.isNullOrBlank()) m["server_name"] = serverName
            if (insecure) m["insecure"] = true
            if (disableSni) m["disable_sni"] = true
            if (alpn.isNotEmpty()) m["alpn"] = alpn
            if (!realityPublicKey.isNullOrBlank()) {
                val reality = LinkedHashMap<String, Any?>()
                reality["enabled"] = true
                reality["public_key"] = realityPublicKey
                if (!realityShortId.isNullOrBlank()) reality["short_id"] = realityShortId
                m["reality"] = reality
            }
            if (!fingerprint.isNullOrBlank()) {
                m["utls"] = linkedMapOf<String, Any?>(
                    "enabled" to true,
                    "fingerprint" to fingerprint
                )
            }
            return m
        }
    }

    private fun transportMap(
        network: String?,
        path: String?,
        hostHeader: String?,
        serviceName: String? = null
    ): Map<String, Any?>? = when (network?.lowercase()) {
        "ws", "websocket" -> {
            val m = LinkedHashMap<String, Any?>()
            m["type"] = "ws"
            m["path"] = path?.takeIf { it.isNotBlank() } ?: "/"
            if (!hostHeader.isNullOrBlank()) {
                m["headers"] = linkedMapOf<String, Any?>("Host" to hostHeader)
            }
            m
        }
        "grpc" -> linkedMapOf<String, Any?>(
            "type" to "grpc",
            "service_name" to (serviceName?.takeIf { it.isNotBlank() }
                ?: path?.takeIf { it.isNotBlank() } ?: "")
        )
        "http", "h2" -> {
            val m = LinkedHashMap<String, Any?>()
            m["type"] = "http"
            if (!hostHeader.isNullOrBlank()) m["host"] = listOf(hostHeader)
            if (!path.isNullOrBlank()) m["path"] = path
            m
        }
        else -> null // tcp / none / 未知传输层不写 transport
    }

    // ------------------------------------------------------------------
    // Clash YAML
    // ------------------------------------------------------------------

    private fun parseClash(text: String): List<ProxyNode> {
        val proxies = YamlMini.extractProxies(text)
            ?: throw IllegalArgumentException("Clash 配置中未找到 proxies 段")
        val raws = ArrayList<RawNode>()
        for (item in proxies) {
            val map = item as? Map<*, *> ?: continue
            @Suppress("UNCHECKED_CAST")
            clashToRaw(map as Map<String, Any?>)?.let { raws.add(it) }
        }
        return finalize(raws, "Clash proxies 段中没有可用的节点（协议不支持或缺少 server/port）")
    }

    private fun clashToRaw(m: Map<String, Any?>): RawNode? {
        val rawType = m.str("type")?.lowercase() ?: return null
        val server = m.str("server")?.takeIf { it.isNotBlank() } ?: return null
        val port = m.int("port")?.takeIf { it in 1..65535 } ?: return null
        val name = m.str("name")?.takeIf { it.isNotBlank() } ?: "$server:$port"

        val wsOpts = m.map("ws-opts")
        val wsHeaders = wsOpts?.map("headers")
        val grpcOpts = m.map("grpc-opts")
        val realityOpts = m.map("reality-opts")
        val network = m.str("network")

        fun tls(defaultEnabled: Boolean): TlsOpts = TlsOpts(
            enabled = m.bool("tls") ?: defaultEnabled,
            serverName = m.str("servername") ?: m.str("sni"),
            insecure = m.bool("skip-cert-verify") ?: false,
            alpn = m.strList("alpn"),
            realityPublicKey = realityOpts?.str("public-key"),
            realityShortId = realityOpts?.str("short-id"),
            fingerprint = m.str("client-fingerprint")
        )

        fun transport(): Map<String, Any?>? = transportMap(
            network = network,
            path = wsOpts?.str("path"),
            hostHeader = wsHeaders?.str("Host") ?: wsHeaders?.str("host"),
            serviceName = grpcOpts?.str("grpc-service-name")
        )

        return when (rawType) {
            "ss", "shadowsocks" -> {
                val out = newOutbound("shadowsocks", server, port)
                out["method"] = m.str("cipher") ?: "aes-256-gcm"
                out["password"] = m.str("password") ?: ""
                RawNode(name, "shadowsocks", server, port, out)
            }
            "vmess" -> {
                val out = newOutbound("vmess", server, port)
                out["uuid"] = m.str("uuid") ?: return null
                out["security"] = m.str("cipher")?.takeIf { it.isNotBlank() } ?: "auto"
                out["alter_id"] = m.int("alterId") ?: m.int("alter-id") ?: 0
                tls(defaultEnabled = false).toMap()?.let { out["tls"] = it }
                transport()?.let { out["transport"] = it }
                RawNode(name, "vmess", server, port, out)
            }
            "vless" -> {
                val out = newOutbound("vless", server, port)
                out["uuid"] = m.str("uuid") ?: return null
                m.str("flow")?.takeIf { it.isNotBlank() }?.let { out["flow"] = it }
                tls(defaultEnabled = false).toMap()?.let { out["tls"] = it }
                transport()?.let { out["transport"] = it }
                RawNode(name, "vless", server, port, out)
            }
            "trojan" -> {
                val out = newOutbound("trojan", server, port)
                out["password"] = m.str("password") ?: ""
                tls(defaultEnabled = true).apply { enabled = true }.toMap()?.let { out["tls"] = it }
                transport()?.let { out["transport"] = it }
                RawNode(name, "trojan", server, port, out)
            }
            "hysteria2", "hy2" -> {
                val out = newOutbound("hysteria2", server, port)
                out["password"] = m.str("password") ?: m.str("auth") ?: ""
                val obfs = m.str("obfs")
                if (!obfs.isNullOrBlank()) {
                    out["obfs"] = linkedMapOf<String, Any?>(
                        "type" to obfs,
                        "password" to (m.str("obfs-password") ?: "")
                    )
                }
                tls(defaultEnabled = true).apply { enabled = true }.toMap()?.let { out["tls"] = it }
                RawNode(name, "hysteria2", server, port, out)
            }
            "tuic" -> {
                val out = newOutbound("tuic", server, port)
                out["uuid"] = m.str("uuid") ?: return null
                out["password"] = m.str("password") ?: ""
                (m.str("congestion-controller") ?: m.str("congestion_control"))
                    ?.takeIf { it.isNotBlank() }?.let { out["congestion_control"] = it }
                tls(defaultEnabled = true).apply {
                    enabled = true
                    disableSni = m.bool("disable-sni") ?: false
                }.toMap()?.let { out["tls"] = it }
                RawNode(name, "tuic", server, port, out)
            }
            "socks5", "socks" -> {
                val out = newOutbound("socks", server, port)
                out["version"] = "5"
                m.str("username")?.takeIf { it.isNotEmpty() }?.let { out["username"] = it }
                m.str("password")?.takeIf { it.isNotEmpty() }?.let { out["password"] = it }
                RawNode(name, "socks", server, port, out)
            }
            "http", "https" -> {
                val out = newOutbound("http", server, port)
                m.str("username")?.takeIf { it.isNotEmpty() }?.let { out["username"] = it }
                m.str("password")?.takeIf { it.isNotEmpty() }?.let { out["password"] = it }
                val t = tls(defaultEnabled = rawType == "https")
                if (rawType == "https") t.enabled = true
                t.toMap()?.let { out["tls"] = it }
                RawNode(name, "http", server, port, out)
            }
            else -> null // 不支持的协议跳过
        }
    }

    // ------------------------------------------------------------------
    // sing-box JSON
    // ------------------------------------------------------------------

    private fun parseSingBoxJson(text: String): List<ProxyNode> {
        val root = try {
            JsonMini.parse(text)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("sing-box JSON 解析失败：${e.message}")
        }
        val outbounds: List<*> = when (root) {
            is Map<*, *> -> root["outbounds"] as? List<*>
                ?: throw IllegalArgumentException("sing-box JSON 缺少 outbounds 数组")
            is List<*> -> root
            else -> throw IllegalArgumentException("sing-box JSON 顶层必须是对象或数组")
        }
        val raws = ArrayList<RawNode>()
        for (item in outbounds) {
            val map = item as? Map<*, *> ?: continue
            @Suppress("UNCHECKED_CAST")
            val m = map as Map<String, Any?>
            val type = m.str("type")?.lowercase() ?: continue
            if (type in FILTERED_TYPES) continue
            val server = m.str("server")?.takeIf { it.isNotBlank() } ?: continue
            val port = m.int("server_port")?.takeIf { it in 1..65535 } ?: continue
            val tag = m.str("tag")?.takeIf { it.isNotBlank() }
            val name = tag ?: "$server:$port"
            // 原样保留其余字段，仅把 tag 统一为节点 id（tag 作 name/id）
            val out = LinkedHashMap<String, Any?>()
            out["type"] = m["type"]
            out["tag"] = tag ?: ""
            for ((k, v) in m) {
                if (k != "type" && k != "tag") out[k] = v
            }
            raws.add(RawNode(name, type, server, port, out, preferredId = tag))
        }
        return finalize(raws, "sing-box JSON 的 outbounds 中没有可用的代理节点")
    }

    // ------------------------------------------------------------------
    // URI 列表
    // ------------------------------------------------------------------

    private fun parseUriList(text: String): List<ProxyNode> {
        val raws = ArrayList<RawNode>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            if (!line.contains("://")) continue
            uriToRaw(line)?.let { raws.add(it) }
        }
        return finalize(raws, "URI 列表中没有可用的节点（协议不支持或链接损坏）")
    }

    private fun uriToRaw(line: String): RawNode? {
        val schemeEnd = line.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = line.substring(0, schemeEnd).lowercase()
        var rest = line.substring(schemeEnd + 3)
        var fragmentName: String? = null
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            fragmentName = pctDecode(rest.substring(hashIdx + 1), plusAsSpace = false)
                .takeIf { it.isNotBlank() }
            rest = rest.substring(0, hashIdx)
        }
        return try {
            when (scheme) {
                "vmess" -> vmessUri(rest, fragmentName)
                "ss" -> ssUri(rest, fragmentName)
                "vless", "trojan", "hy2", "hysteria2", "tuic",
                "socks", "socks5", "http", "https" -> genericUri(scheme, rest, fragmentName)
                else -> null
            }
        } catch (e: Exception) {
            null // 单条损坏链接跳过，不拖垮整份订阅
        }
    }

    private class Authority(
        val userInfo: String?,
        val host: String,
        val port: Int,
        val query: Map<String, String>
    )

    private fun splitAuthority(rest: String): Authority? {
        val qIdx = rest.indexOf('?')
        val authorityPart = if (qIdx >= 0) rest.substring(0, qIdx) else rest
        val query = if (qIdx >= 0) parseQuery(rest.substring(qIdx + 1)) else emptyMap()
        val atIdx = authorityPart.lastIndexOf('@')
        val userInfo = if (atIdx >= 0) authorityPart.substring(0, atIdx) else null
        // host:port 后可能跟 /path；userinfo 里的 base64 可能含 '/'，故只在 host 段截断
        val hostPort = (if (atIdx >= 0) authorityPart.substring(atIdx + 1) else authorityPart)
            .substringBefore('/')
        val (host, port) = splitHostPort(hostPort) ?: return null
        return Authority(userInfo, host, port, query)
    }

    private fun splitHostPort(hostPort: String): Pair<String, Int>? {
        val host: String
        val portStr: String
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            host = hostPort.substring(1, close)
            val tail = hostPort.substring(close + 1)
            if (!tail.startsWith(":")) return null
            portStr = tail.substring(1)
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon <= 0) return null
            host = hostPort.substring(0, colon)
            portStr = hostPort.substring(colon + 1)
        }
        val port = portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (host.isBlank()) return null
        return pctDecode(host, plusAsSpace = false) to port
    }

    private fun parseQuery(q: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (pair in q.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq >= 0) {
                map[pctDecode(pair.substring(0, eq), true)] =
                    pctDecode(pair.substring(eq + 1), true)
            } else {
                map[pctDecode(pair, true)] = ""
            }
        }
        return map
    }

    private fun genericUri(scheme: String, rest: String, fragmentName: String?): RawNode? {
        val auth = splitAuthority(rest) ?: return null
        val q = auth.query
        val name = fragmentName ?: "${auth.host}:${auth.port}"
        val userInfo = auth.userInfo?.let { pctDecode(it, plusAsSpace = false) } ?: ""
        val userPass = userInfo.split(":", limit = 2)

        fun tlsFromQuery(defaultEnabled: Boolean): TlsOpts {
            val security = q["security"]?.lowercase()
            return TlsOpts(
                enabled = when (security) {
                    "tls", "reality" -> true
                    "none" -> false
                    else -> defaultEnabled
                },
                serverName = q["sni"] ?: q["peer"] ?: q["servername"],
                insecure = truthy(q["insecure"]) || truthy(q["allowInsecure"]) ||
                    truthy(q["allow_insecure"]) || truthy(q["skip-cert-verify"]),
                alpn = q["alpn"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?: emptyList(),
                realityPublicKey = q["pbk"] ?: q["public-key"],
                realityShortId = q["sid"] ?: q["short-id"],
                fingerprint = q["fp"] ?: q["fingerprint"]
            )
        }

        fun transportFromQuery(): Map<String, Any?>? = transportMap(
            network = q["type"] ?: q["network"],
            path = q["path"],
            hostHeader = q["host"],
            serviceName = q["serviceName"] ?: q["service_name"]
        )

        return when (scheme) {
            "vless" -> {
                if (userInfo.isBlank()) return null
                val out = newOutbound("vless", auth.host, auth.port)
                out["uuid"] = userInfo
                q["flow"]?.takeIf { it.isNotBlank() }?.let { out["flow"] = it }
                tlsFromQuery(false).toMap()?.let { out["tls"] = it }
                transportFromQuery()?.let { out["transport"] = it }
                RawNode(name, "vless", auth.host, auth.port, out)
            }
            "trojan" -> {
                val out = newOutbound("trojan", auth.host, auth.port)
                out["password"] = userInfo
                tlsFromQuery(true).apply { enabled = true }.toMap()?.let { out["tls"] = it }
                transportFromQuery()?.let { out["transport"] = it }
                RawNode(name, "trojan", auth.host, auth.port, out)
            }
            "hy2", "hysteria2" -> {
                val out = newOutbound("hysteria2", auth.host, auth.port)
                out["password"] = userInfo
                val obfs = q["obfs"]
                if (!obfs.isNullOrBlank()) {
                    out["obfs"] = linkedMapOf<String, Any?>(
                        "type" to obfs,
                        "password" to (q["obfs-password"] ?: "")
                    )
                }
                tlsFromQuery(true).apply { enabled = true }.toMap()?.let { out["tls"] = it }
                RawNode(name, "hysteria2", auth.host, auth.port, out)
            }
            "tuic" -> {
                if (userPass.size < 2) return null
                val out = newOutbound("tuic", auth.host, auth.port)
                out["uuid"] = userPass[0]
                out["password"] = userPass[1]
                (q["congestion_control"] ?: q["congestion-controller"])
                    ?.takeIf { it.isNotBlank() }?.let { out["congestion_control"] = it }
                tlsFromQuery(true).apply {
                    enabled = true
                    disableSni = truthy(q["disable_sni"]) || truthy(q["disable-sni"])
                }.toMap()?.let { out["tls"] = it }
                RawNode(name, "tuic", auth.host, auth.port, out)
            }
            "socks", "socks5" -> {
                val out = newOutbound("socks", auth.host, auth.port)
                out["version"] = "5"
                if (userPass[0].isNotEmpty()) out["username"] = userPass[0]
                if (userPass.size > 1 && userPass[1].isNotEmpty()) out["password"] = userPass[1]
                RawNode(name, "socks", auth.host, auth.port, out)
            }
            "http", "https" -> {
                val out = newOutbound("http", auth.host, auth.port)
                if (userPass[0].isNotEmpty()) out["username"] = userPass[0]
                if (userPass.size > 1 && userPass[1].isNotEmpty()) out["password"] = userPass[1]
                if (scheme == "https") {
                    tlsFromQuery(true).apply {
                        enabled = true
                        if (serverName.isNullOrBlank()) serverName = auth.host
                    }.toMap()?.let { out["tls"] = it }
                }
                RawNode(name, "http", auth.host, auth.port, out)
            }
            else -> null
        }
    }

    private fun ssUri(rest: String, fragmentName: String?): RawNode? {
        val qIdx = rest.indexOf('?')
        val authorityPart = if (qIdx >= 0) rest.substring(0, qIdx) else rest
        // SIP002: ss://base64(method:password)@host:port 或明文 method:password@host:port
        // 旧式:   ss://base64(method:password@host:port)
        val method: String
        val password: String
        val host: String
        val port: Int
        if (authorityPart.contains('@')) {
            val auth = splitAuthority(rest) ?: return null
            host = auth.host
            port = auth.port
            val rawUser = auth.userInfo ?: return null
            val decodedUser = pctDecode(rawUser, plusAsSpace = false)
            if (decodedUser.contains(':')) {
                method = decodedUser.substringBefore(':')
                password = decodedUser.substringAfter(':')
            } else {
                val plain = tryDecodeBase64Text(rawUser) ?: return null
                if (!plain.contains(':')) return null
                method = plain.substringBefore(':')
                password = plain.substringAfter(':')
            }
        } else {
            val plain = decodeBase64MaybeTrailingSlash(authorityPart) ?: return null
            val atIdx = plain.lastIndexOf('@')
            if (atIdx < 0) return null
            val userPass = plain.substring(0, atIdx)
            if (!userPass.contains(':')) return null
            method = userPass.substringBefore(':')
            password = userPass.substringAfter(':')
            val hp = splitHostPort(plain.substring(atIdx + 1)) ?: return null
            host = hp.first
            port = hp.second
        }
        if (method.isBlank()) return null
        val name = fragmentName ?: "$host:$port"
        val out = newOutbound("shadowsocks", host, port)
        out["method"] = method
        out["password"] = password
        return RawNode(name, "shadowsocks", host, port, out)
    }

    private fun vmessUri(rest: String, fragmentName: String?): RawNode? {
        val payload = rest.substringBefore('?')
        val jsonText = decodeBase64MaybeTrailingSlash(payload) ?: return null
        val root = JsonMini.parse(jsonText) as? Map<*, *> ?: return null
        @Suppress("UNCHECKED_CAST")
        val m = root as Map<String, Any?>
        val server = m.str("add")?.takeIf { it.isNotBlank() } ?: return null
        val port = m.int("port")?.takeIf { it in 1..65535 } ?: return null
        val uuid = m.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = fragmentName ?: m.str("ps")?.takeIf { it.isNotBlank() } ?: "$server:$port"
        val network = m.str("net")
        val out = newOutbound("vmess", server, port)
        out["uuid"] = uuid
        out["security"] = m.str("scy")?.takeIf { it.isNotBlank() } ?: "auto"
        out["alter_id"] = m.int("aid") ?: 0
        val tlsEnabled = m.str("tls")?.lowercase() == "tls"
        TlsOpts(
            enabled = tlsEnabled,
            serverName = m.str("sni")?.takeIf { it.isNotBlank() }
                ?: m.str("host")?.takeIf { tlsEnabled && it.isNotBlank() },
            alpn = m.str("alpn")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: emptyList(),
            fingerprint = m.str("fp")
        ).toMap()?.let { out["tls"] = it }
        transportMap(
            network = network,
            path = m.str("path"),
            hostHeader = m.str("host"),
            serviceName = m.str("path")
        )?.let { out["transport"] = it }
        return RawNode(name, "vmess", server, port, out)
    }

    // ------------------------------------------------------------------
    // 通用小工具
    // ------------------------------------------------------------------

    private fun truthy(v: String?): Boolean =
        v != null && (v == "1" || v.equals("true", ignoreCase = true) || v.equals("yes", true))

    private fun Map<String, Any?>.str(key: String): String? = when (val v = this[key]) {
        is String -> v
        is Number, is Boolean -> v.toString()
        else -> null
    }

    private fun Map<String, Any?>.int(key: String): Int? = when (val v = this[key]) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun Map<String, Any?>.bool(key: String): Boolean? = when (val v = this[key]) {
        is Boolean -> v
        is String -> when (v.lowercase()) {
            "true", "yes", "1" -> true
            "false", "no", "0" -> false
            else -> null
        }
        is Number -> v.toInt() != 0
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.map(key: String): Map<String, Any?>? =
        this[key] as? Map<String, Any?>

    private fun Map<String, Any?>.strList(key: String): List<String> = when (val v = this[key]) {
        is List<*> -> v.mapNotNull { it?.toString() }.filter { it.isNotBlank() }
        is String -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        else -> emptyList()
    }

    /** 百分号解码（UTF-8）；plusAsSpace 仅用于 query 串。 */
    private fun pctDecode(s: String, plusAsSpace: Boolean): String {
        if (!s.contains('%') && !(plusAsSpace && s.contains('+'))) return s
        val bytes = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '%' && i + 2 < s.length -> {
                    val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        bytes.add(hex.toByte())
                        i += 3
                    } else {
                        bytes.addAll(c.toString().toByteArray(Charsets.UTF_8).toList())
                        i++
                    }
                }
                c == '+' && plusAsSpace -> {
                    bytes.add(' '.code.toByte())
                    i++
                }
                else -> {
                    bytes.addAll(c.toString().toByteArray(Charsets.UTF_8).toList())
                    i++
                }
            }
        }
        val arr = ByteArray(bytes.size) { bytes[it] }
        return String(arr, Charsets.UTF_8)
    }

    /**
     * 手写 base64 解码（标准 + URL-safe，容忍缺失 padding 与空白）。
     * 不用 java.util.Base64（Android API 26+）/ android.util.Base64（JVM 测试不可用）。
     * 失败返回 null。
     */
    /** base64 本身可能以 '/' 结尾，也可能后面跟了路径斜杠，两种都试。 */
    private fun decodeBase64MaybeTrailingSlash(text: String): String? {
        val direct = tryDecodeBase64Text(text)
        if (direct != null && (direct.contains('@') || direct.trimStart().startsWith("{"))) {
            return direct
        }
        if (text.endsWith("/")) {
            tryDecodeBase64Text(text.dropLast(1))?.let { return it }
        }
        return direct
    }

    private fun tryDecodeBase64Text(text: String): String? {
        val clean = text.filter { !it.isWhitespace() }
        if (clean.isEmpty()) return null
        val bytes = decodeBase64(clean) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun decodeBase64(s: String): ByteArray? {
        val table = IntArray(128) { -1 }
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        for (i in alphabet.indices) table[alphabet[i].code] = i
        table['+'.code] = 62
        table['/'.code] = 63
        table['-'.code] = 62
        table['_'.code] = 63
        var padding = 0
        val out = ArrayList<Byte>(s.length * 3 / 4 + 3)
        var buffer = 0
        var bits = 0
        for (c in s) {
            if (c == '=') {
                padding++
                continue
            }
            if (padding > 0) return null // padding 后不许再有数据
            if (c.code >= 128 || table[c.code] < 0) return null
            buffer = (buffer shl 6) or table[c.code]
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xFF).toByte())
            }
        }
        // 残余位数只能是 0/2/4（对应完整字节或 1/2 个 padding），6 位说明长度非法
        if (bits >= 6) return null
        if (out.isEmpty()) return null
        return ByteArray(out.size) { out[it] }
    }
}

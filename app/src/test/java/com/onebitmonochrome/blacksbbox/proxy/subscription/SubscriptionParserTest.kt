package com.onebitmonochrome.blacksbbox.proxy.subscription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SubscriptionParserTest {

    private fun assertTagEqualsId(nodes: List<ProxyNode>) {
        for (n in nodes) {
            assertTrue(
                "outboundJson 的 tag 应等于 id: ${n.outboundJson}",
                n.outboundJson.contains("\"tag\":\"${n.id}\"")
            )
        }
    }

    @Test
    fun clashYamlParsesAllProtocols() {
        val yaml = """
            mixed-port: 7890
            proxies:
              - name: SS 节点
                type: ss
                server: ss.example.com
                port: 8388
                cipher: aes-256-gcm
                password: secretpass
              - name: "VMess WS"
                type: vmess
                server: vm.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                alterId: 0
                cipher: auto
                network: ws
                tls: true
                servername: sni.example.com
                skip-cert-verify: true
                alpn:
                  - h2
                  - http/1.1
                ws-opts:
                  path: /ws-path
                  headers:
                    Host: cdn.example.com
              - name: VLESS Reality
                type: vless
                server: vl.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                flow: xtls-rprx-vision
                tls: true
                servername: www.example.com
                client-fingerprint: chrome
                reality-opts:
                  public-key: PUBKEY123
                  short-id: ab12
              - name: Trojan 节点
                type: trojan
                server: tj.example.com
                port: 443
                password: trojanpass
                sni: tj.example.com
              - name: Hy2 节点
                type: hy2
                server: hy.example.com
                port: 8443
                password: hy2pass
                sni: hy.example.com
                obfs: salamander
                obfs-password: obfspass
              - name: TUIC 节点
                type: tuic
                server: tuic.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                password: tuicpass
                sni: tuic.example.com
                congestion-controller: bbr
              - name: SOCKS 节点
                type: socks5
                server: socks.example.com
                port: 1080
                username: user1
                password: pass1
              - name: HTTP 节点
                type: http
                server: http.example.com
                port: 8080
                username: user2
                password: pass2
                tls: true
              - {name: Flow SS, type: ss, server: flow.example.com, port: 8388, cipher: aes-128-gcm, password: flowpass}
            proxy-groups:
              - name: PROXY
                type: select
        """.trimIndent()

        val nodes = SubscriptionParser.parse(yaml)
        assertEquals(9, nodes.size)
        assertTagEqualsId(nodes)

        val byName = nodes.associateBy { it.name }
        assertEquals("shadowsocks", byName.getValue("SS 节点").type)
        assertTrue(byName.getValue("SS 节点").outboundJson.contains("\"method\":\"aes-256-gcm\""))

        val vmess = byName.getValue("VMess WS")
        assertEquals("vmess", vmess.type)
        assertTrue(vmess.outboundJson.contains("\"transport\":{\"type\":\"ws\",\"path\":\"/ws-path\""))
        assertTrue(vmess.outboundJson.contains("\"Host\":\"cdn.example.com\""))
        assertTrue(vmess.outboundJson.contains("\"server_name\":\"sni.example.com\""))
        assertTrue(vmess.outboundJson.contains("\"insecure\":true"))
        assertTrue(vmess.outboundJson.contains("\"alpn\":[\"h2\",\"http/1.1\"]"))

        val vless = byName.getValue("VLESS Reality")
        assertTrue(vless.outboundJson.contains("\"flow\":\"xtls-rprx-vision\""))
        assertTrue(vless.outboundJson.contains("\"reality\":{\"enabled\":true,\"public_key\":\"PUBKEY123\",\"short_id\":\"ab12\"}"))
        assertTrue(vless.outboundJson.contains("\"utls\":{\"enabled\":true,\"fingerprint\":\"chrome\"}"))

        assertEquals("trojan", byName.getValue("Trojan 节点").type)
        val hy2 = byName.getValue("Hy2 节点")
        assertEquals("hysteria2", hy2.type)
        assertTrue(hy2.outboundJson.contains("\"obfs\":{\"type\":\"salamander\",\"password\":\"obfspass\"}"))
        assertTrue(byName.getValue("TUIC 节点").outboundJson.contains("\"congestion_control\":\"bbr\""))
        assertEquals("socks", byName.getValue("SOCKS 节点").type)
        assertEquals("http", byName.getValue("HTTP 节点").type)
        assertEquals("flow.example.com", byName.getValue("Flow SS").server)
    }

    @Test
    fun plainUriListParsesAllProtocols() {
        val text = """
            ss://YWVzLTI1Ni1nY206c2VjcmV0cGFzcw@ss.example.com:8388#SS%20%E8%8A%82%E7%82%B9
            ss://YWVzLTEyOC1nY206b2xkcGFzc0BvbGQuZXhhbXBsZS5jb206ODM4OA==#OldSS
            vmess://eyJ2IjogIjIiLCAicHMiOiAiVk1lc3Mg6IqC54K5IiwgImFkZCI6ICJ2bS5leGFtcGxlLmNvbSIsICJwb3J0IjogIjQ0MyIsICJpZCI6ICIxMTExMTExMS0yMjIyLTMzMzMtNDQ0NC01NTU1NTU1NTU1NTUiLCAiYWlkIjogIjAiLCAic2N5IjogImF1dG8iLCAibmV0IjogIndzIiwgInR5cGUiOiAibm9uZSIsICJob3N0IjogImNkbi5leGFtcGxlLmNvbSIsICJwYXRoIjogIi93cy1wYXRoIiwgInRscyI6ICJ0bHMiLCAic25pIjogInNuaS5leGFtcGxlLmNvbSJ9
            vless://11111111-2222-3333-4444-555555555555@vl.example.com:443?security=tls&sni=vl.example.com&type=ws&path=%2Fws&host=cdn.example.com#VLESS%E8%8A%82%E7%82%B9
            trojan://trojanpass@tj.example.com:443?sni=tj.example.com#TrojanNode
            hy2://hy2pass@hy.example.com:8443?sni=hy.example.com&obfs=salamander&obfs-password=obfspass#Hy2Node
            tuic://11111111-2222-3333-4444-555555555555:tuicpass@tuic.example.com:443?sni=tuic.example.com&congestion_control=bbr#TuicNode
            socks5://user1:pass1@socks.example.com:1080#SocksNode
            https://user2:pass2@http.example.com:8443#HttpsNode
        """.trimIndent()

        val nodes = SubscriptionParser.parse(text)
        assertEquals(9, nodes.size)
        assertTagEqualsId(nodes)

        val byName = nodes.associateBy { it.name }
        assertEquals("shadowsocks", byName.getValue("SS 节点").type)
        assertEquals("old.example.com", byName.getValue("OldSS").server)
        assertEquals(8388, byName.getValue("OldSS").serverPort)

        val vmess = byName.getValue("VMess 节点")
        assertEquals("vm.example.com", vmess.server)
        assertTrue(vmess.outboundJson.contains("\"type\":\"ws\""))
        assertTrue(vmess.outboundJson.contains("\"server_name\":\"sni.example.com\""))

        val vless = byName.getValue("VLESS节点")
        assertTrue(vless.outboundJson.contains("\"path\":\"/ws\""))
        assertTrue(vless.outboundJson.contains("\"Host\":\"cdn.example.com\""))

        assertEquals("trojan", byName.getValue("TrojanNode").type)
        assertEquals("hysteria2", byName.getValue("Hy2Node").type)
        assertEquals("tuic", byName.getValue("TuicNode").type)
        assertEquals("socks", byName.getValue("SocksNode").type)
        val https = byName.getValue("HttpsNode")
        assertEquals("http", https.type)
        assertTrue(https.outboundJson.contains("\"tls\":{\"enabled\":true"))
    }

    @Test
    fun wholeBase64EncodedUriList() {
        // ss + trojan + hy2 三行 URI 整体 base64
        val encoded = "c3M6Ly9ZV1Z6TFRJMU5pMW5ZMjA2YzJWamNtVjBjR0Z6Y3dAc3MuZXhhbXBsZS5jb206ODM4OCNTUyUyMCVFOCU4QSU4MiVFNyU4MiVCOQp0cm9qYW46Ly90cm9qYW5wYXNzQHRqLmV4YW1wbGUuY29tOjQ0Mz9zbmk9dGouZXhhbXBsZS5jb20jVHJvamFuTm9kZQpoeTI6Ly9oeTJwYXNzQGh5LmV4YW1wbGUuY29tOjg0NDM/c25pPWh5LmV4YW1wbGUuY29tJm9iZnM9c2FsYW1hbmRlciZvYmZzLXBhc3N3b3JkPW9iZnNwYXNzI0h5Mk5vZGU="
        val nodes = SubscriptionParser.parse(encoded)
        assertEquals(3, nodes.size)
        assertEquals(listOf("SS 节点", "TrojanNode", "Hy2Node"), nodes.map { it.name })
        assertTagEqualsId(nodes)
    }

    @Test
    fun singBoxJsonFiltersNonProxyOutbounds() {
        val json = """
            {
              "log": {"level": "info"},
              "outbounds": [
                {"type": "direct", "tag": "direct"},
                {"type": "block", "tag": "block"},
                {"type": "dns", "tag": "dns-out"},
                {"type": "selector", "tag": "proxy", "outbounds": ["SB SS"]},
                {"type": "urltest", "tag": "auto", "outbounds": ["SB SS"]},
                {"type": "shadowsocks", "tag": "SB SS", "server": "ss.example.com",
                 "server_port": 8388, "method": "aes-256-gcm", "password": "secretpass"},
                {"type": "vless", "tag": "SB VLESS", "server": "vl.example.com",
                 "server_port": 443, "uuid": "11111111-2222-3333-4444-555555555555",
                 "tls": {"enabled": true, "server_name": "vl.example.com"}}
              ]
            }
        """.trimIndent()

        val nodes = SubscriptionParser.parse(json)
        assertEquals(2, nodes.size)
        assertTagEqualsId(nodes)
        // sing-box 格式以 tag 作 name/id，其余字段原样保留
        assertEquals("SB SS", nodes[0].id)
        assertEquals("SB SS", nodes[0].name)
        assertTrue(nodes[0].outboundJson.contains("\"method\":\"aes-256-gcm\""))
        assertEquals("SB VLESS", nodes[1].id)
        assertTrue(nodes[1].outboundJson.contains("\"server_name\":\"vl.example.com\""))
    }

    @Test
    fun idsAreStableAlphanumericAndUniqueOnDuplicates() {
        val line = "trojan://pass@tj.example.com:443#Dup"
        val first = SubscriptionParser.parse("$line\n$line")
        val second = SubscriptionParser.parse("$line\n$line")
        assertEquals(2, first.size)
        assertTrue(first[0].id != first[1].id)
        assertTrue(first[1].id.endsWith("-2"))
        assertEquals(first.map { it.id }, second.map { it.id })
        assertTrue(first[0].id.all { it.isLetterOrDigit() })
    }

    @Test
    fun illegalInputThrows() {
        val cases = listOf(
            "",
            "   ",
            "这不是订阅内容！！！",
            "aGVsbG8=", // base64 解码为 hello，仍无法识别
            "{\"log\": {\"level\": \"info\"}}", // sing-box JSON 缺 outbounds
            "proxies:\n  - name: x\n    type: wireguard\n    server: a.example.com\n    port: 51820",
            "unknown://whatever@example.com:1234#x"
        )
        for (case in cases) {
            try {
                SubscriptionParser.parse(case)
                fail("应抛 IllegalArgumentException: $case")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.isNotBlank())
            }
        }
    }
}

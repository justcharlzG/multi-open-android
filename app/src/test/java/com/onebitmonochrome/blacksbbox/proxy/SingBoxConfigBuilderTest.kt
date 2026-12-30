package com.onebitmonochrome.blacksbbox.proxy

import com.onebitmonochrome.blacksbbox.proxy.core.ProxyAssignment
import com.onebitmonochrome.blacksbbox.proxy.singbox.SingBoxConfigBuilder
import com.onebitmonochrome.blacksbbox.proxy.subscription.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SingBoxConfigBuilderTest {

    private fun node(id: String): ProxyNode = ProxyNode(
        id = id,
        name = "节点-$id",
        type = "shadowsocks",
        server = "$id.example.com",
        serverPort = 8388,
        outboundJson = """{"type":"shadowsocks","tag":"$id","server":"$id.example.com",""" +
            """"server_port":8388,"method":"aes-128-gcm","password":"secret-$id"}""",
    )

    @Test
    fun twoClonesTwoNodesAndOneDirectCloneExcluded() {
        val assignments = listOf(
            ProxyAssignment(userId = 0, packageName = "com.example.alpha", nodeId = "n1", localPort = 21001),
            ProxyAssignment(userId = 1, packageName = "com.example.beta", nodeId = "n2", localPort = 21002),
            ProxyAssignment(userId = 2, packageName = "com.example.direct", nodeId = null, localPort = 0),
        )
        val config = SingBoxConfigBuilder.build(assignments, listOf(node("n1"), node("n2")))

        // 两个 socks inbound，tag 清洗包名中的点，端口正确。
        assertTrue(config.contains("\"tag\":\"in-0-com-example-alpha\""))
        assertTrue(config.contains("\"tag\":\"in-1-com-example-beta\""))
        assertTrue(config.contains("\"listen\":\"127.0.0.1\",\"listen_port\":21001"))
        assertTrue(config.contains("\"listen\":\"127.0.0.1\",\"listen_port\":21002"))

        // 直连克隆不进配置。
        assertFalse(config.contains("com-example-direct"))
        assertFalse(config.contains("com.example.direct"))

        // 节点 outbound 原样嵌入 + direct。
        assertTrue(config.contains("\"tag\":\"n1\""))
        assertTrue(config.contains("\"password\":\"secret-n1\""))
        assertTrue(config.contains("\"tag\":\"n2\""))
        assertTrue(config.contains("{\"type\":\"direct\",\"tag\":\"direct\"}"))

        // route：每 inbound 绑对应节点，final direct。
        assertTrue(config.contains("{\"inbound\":[\"in-0-com-example-alpha\"],\"outbound\":\"n1\"}"))
        assertTrue(config.contains("{\"inbound\":[\"in-1-com-example-beta\"],\"outbound\":\"n2\"}"))
        assertTrue(config.contains("\"final\":\"direct\""))

        // log warn、dns local。
        assertTrue(config.contains("\"log\":{\"level\":\"warn\"}"))
        assertTrue(config.contains("\"type\":\"local\""))
    }

    @Test
    fun unusedNodesAreNotEmbedded() {
        val assignments = listOf(
            ProxyAssignment(userId = 0, packageName = "com.example.alpha", nodeId = "n1", localPort = 21001),
        )
        val config = SingBoxConfigBuilder.build(assignments, listOf(node("n1"), node("n-unused")))
        assertFalse(config.contains("n-unused"))
        assertFalse(config.contains("secret-n-unused"))
    }

    @Test
    fun noProxiedClonesProducesDirectOnlyConfig() {
        val assignments = listOf(
            ProxyAssignment(userId = 0, packageName = "com.example.direct", nodeId = null, localPort = 0),
        )
        val config = SingBoxConfigBuilder.build(assignments, emptyList())
        assertTrue(config.contains("\"inbounds\":[]"))
        assertTrue(config.contains("\"outbounds\":[{\"type\":\"direct\",\"tag\":\"direct\"}]"))
        assertTrue(config.contains("\"rules\":[]"))
    }

    @Test
    fun missingNodeThrows() {
        val assignments = listOf(
            ProxyAssignment(userId = 0, packageName = "com.example.alpha", nodeId = "ghost", localPort = 21001),
        )
        try {
            SingBoxConfigBuilder.build(assignments, listOf(node("n1")))
            fail("节点缺失应抛 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("ghost"))
        }
    }

    @Test
    fun portConflictThrows() {
        val assignments = listOf(
            ProxyAssignment(userId = 0, packageName = "com.example.alpha", nodeId = "n1", localPort = 21001),
            ProxyAssignment(userId = 1, packageName = "com.example.beta", nodeId = "n2", localPort = 21001),
        )
        try {
            SingBoxConfigBuilder.build(assignments, listOf(node("n1"), node("n2")))
            fail("端口冲突应抛 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("21001"))
        }
    }

    @Test
    fun unassignedPortThrows() {
        val assignments = listOf(
            ProxyAssignment(userId = 0, packageName = "com.example.alpha", nodeId = "n1", localPort = 0),
        )
        try {
            SingBoxConfigBuilder.build(assignments, listOf(node("n1")))
            fail("端口未分配应抛 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("端口"))
        }
    }

    @Test
    fun outboundTagMismatchThrows() {
        val bad = ProxyNode(
            id = "n1",
            name = "坏节点",
            type = "shadowsocks",
            server = "n1.example.com",
            serverPort = 8388,
            outboundJson = """{"type":"shadowsocks","tag":"other","server":"n1.example.com","server_port":8388}""",
        )
        val assignments = listOf(
            ProxyAssignment(userId = 0, packageName = "com.example.alpha", nodeId = "n1", localPort = 21001),
        )
        try {
            SingBoxConfigBuilder.build(assignments, listOf(bad))
            fail("outbound tag 与节点 id 不一致应抛 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("tag"))
        }
    }

    @Test
    fun inboundTagSanitizesPackageName() {
        assertEquals("in-3-com-example-app", SingBoxConfigBuilder.inboundTag(3, "com.example.app"))
        assertEquals("in-0-a_b-c", SingBoxConfigBuilder.inboundTag(0, "a_b-c"))
    }
}

package com.onebitmonochrome.blacksbbox.proxy

import com.onebitmonochrome.blacksbbox.proxy.core.ProxyAssignment
import com.onebitmonochrome.blacksbbox.proxy.core.ProxyAssignmentJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * ProxyAssignmentStore 的序列化纯函数往返测试（不依赖 Context / 文件系统）。
 * 文件层（tmp+rename 原子写）需真机或 Robolectric 验证，不在纯 JVM 测试范围内。
 */
class ProxyAssignmentStoreTest {

    @Test
    fun jsonRoundTrip() {
        val original = listOf(
            ProxyAssignment(userId = 0, packageName = "com.example.alpha", nodeId = "n1", localPort = 21001, blockUdp = true),
            ProxyAssignment(userId = 1, packageName = "com.example.beta", nodeId = null, localPort = 0, blockUdp = false),
            ProxyAssignment(userId = 10, packageName = "org.example.gamma", nodeId = "节点-ü", localPort = 21999, blockUdp = true),
        )
        val decoded = ProxyAssignmentJson.decode(ProxyAssignmentJson.encode(original))
        assertEquals(original, decoded)
    }

    @Test
    fun emptyListRoundTrip() {
        assertEquals("[]", ProxyAssignmentJson.encode(emptyList()))
        assertEquals(emptyList<ProxyAssignment>(), ProxyAssignmentJson.decode("[]"))
        assertEquals(emptyList<ProxyAssignment>(), ProxyAssignmentJson.decode("  "))
    }

    @Test
    fun decodeToleratesMissingOptionalFieldsAndWhitespace() {
        val text = """
            [
              { "userId": 0, "packageName": "com.example.alpha" },
              { "userId": 1, "packageName": "com.example.beta", "nodeId": "n2",
                "localPort": 21002, "blockUdp": false, "unknownField": "ignored" }
            ]
        """.trimIndent()
        val decoded = ProxyAssignmentJson.decode(text)
        assertEquals(2, decoded.size)
        assertEquals(
            ProxyAssignment(userId = 0, packageName = "com.example.alpha", nodeId = null, localPort = 0, blockUdp = true),
            decoded[0],
        )
        assertEquals(
            ProxyAssignment(userId = 1, packageName = "com.example.beta", nodeId = "n2", localPort = 21002, blockUdp = false),
            decoded[1],
        )
    }

    @Test
    fun encodeEscapesSpecialCharacters() {
        val original = listOf(
            ProxyAssignment(userId = 0, packageName = "com.ex\"ample\\app", nodeId = "n\"1", localPort = 21001),
        )
        val encoded = ProxyAssignmentJson.encode(original)
        assertEquals(original, ProxyAssignmentJson.decode(encoded))
    }

    @Test
    fun decodeRejectsMalformedJson() {
        for (bad in listOf(
            "not json",
            "{\"userId\":0}",
            "[{\"packageName\":\"com.example.alpha\"}]",
            "[{\"userId\":\"0\",\"packageName\":\"com.example.alpha\"}]",
            "[{\"userId\":0,\"packageName\":\"com.example.alpha\",\"blockUdp\":\"yes\"}]",
        )) {
            try {
                ProxyAssignmentJson.decode(bad)
                fail("非法 JSON 应抛 IllegalArgumentException：$bad")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.isNotEmpty())
            }
        }
    }
}

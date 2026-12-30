package com.onebitmonochrome.blacksbbox.proxy

import com.onebitmonochrome.blacksbbox.proxy.core.FakeIpAllocator
import com.onebitmonochrome.blacksbbox.proxy.core.FakeIpPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeIpAllocatorTest {

    @Test
    fun sameDomainIsStableAndDifferentDomainsDiffer() {
        val allocator = FakeIpAllocator()
        val first = allocator.allocate("example.com")
        assertEquals(first, allocator.allocate("example.com"))
        // 规范化：大小写与尾部点不影响稳定性。
        assertEquals(first, allocator.allocate("EXAMPLE.com."))
        assertNotEquals(first, allocator.allocate("other.example.com"))
    }

    @Test
    fun allocatesSequentiallyFromPoolStart() {
        val allocator = FakeIpPool.FakeIpAllocator()
        assertEquals("198.18.0.1", allocator.allocate("a.example.com"))
        assertEquals("198.18.0.2", allocator.allocate("b.example.com"))
        assertEquals("198.18.0.3", allocator.allocate("c.example.com"))
    }

    @Test
    fun allocatedIpsStayInsideSlash15() {
        val allocator = FakeIpAllocator()
        repeat(300) { i ->
            val ip = allocator.allocate("host$i.example.com")
            val parts = ip.split('.').map { it.toInt() }
            assertEquals(4, parts.size)
            assertEquals(198, parts[0])
            assertTrue("第二段应在 18..19：$ip", parts[1] in 18..19)
        }
        // 跨过 198.18.255.255 后进入 198.19.0.0 段。
        val allocator2 = FakeIpAllocator()
        var ip = ""
        repeat(65_536) { i -> ip = allocator2.allocate("h$i.example.com") }
        assertEquals("198.19.0.0", ip)
    }

    @Test
    fun lookupReturnsDomainAndNullForUnknown() {
        val allocator = FakeIpAllocator()
        val ip = allocator.allocate("Example.COM")
        assertEquals("example.com", allocator.lookup(ip))
        assertNull(allocator.lookup("198.18.9.9"))
        assertNull(allocator.lookup("8.8.8.8"))
    }

    @Test
    fun poolFullEvictsLeastRecentlyUsedAndReusesIp() {
        val allocator = FakeIpPool.FakeIpAllocator(capacity = 3)
        val ipA = allocator.allocate("a.example.com")
        val ipB = allocator.allocate("b.example.com")
        val ipC = allocator.allocate("c.example.com")

        // 刷新 a，LRU 顺序变为 b < c < a。
        assertEquals(ipA, allocator.allocate("a.example.com"))

        // 池满分配 d：淘汰最久未用的 b，复用 b 的 IP。
        val ipD = allocator.allocate("d.example.com")
        assertEquals(ipB, ipD)
        assertEquals(3, allocator.size)
        assertEquals("d.example.com", allocator.lookup(ipD))
        assertEquals("a.example.com", allocator.lookup(ipA))
        assertEquals("c.example.com", allocator.lookup(ipC))

        // b 已被淘汰。上面的 lookup 依次刷新了 d、a、c，当前 LRU 是 d，
        // 重新分配 b 会淘汰 d，拿到 d 的 IP（即原 b 的 IP）。
        val ipB2 = allocator.allocate("b.example.com")
        assertEquals(ipD, ipB2)
        assertEquals("b.example.com", allocator.lookup(ipB2))
    }

    @Test
    fun lookupRefreshesLruPosition() {
        val allocator = FakeIpPool.FakeIpAllocator(capacity = 2)
        val ipA = allocator.allocate("a.example.com")
        val ipB = allocator.allocate("b.example.com")
        // lookup a 视为使用，b 成为 LRU。
        assertEquals("a.example.com", allocator.lookup(ipA))
        val ipC = allocator.allocate("c.example.com")
        assertEquals(ipB, ipC)
        assertEquals("a.example.com", allocator.lookup(ipA))
    }
}

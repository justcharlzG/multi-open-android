package com.onebitmonochrome.blacksbbox.proxy.singbox

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * 本地 socks inbound 端口分配：在 21000..21999 内找一个空闲端口。
 *
 * 跳过 [existing] 里已分配的端口，并用 ServerSocket 试绑 127.0.0.1 确认当前无人占用。
 * 注意试绑与 sing-box 真正监听之间存在竞态（TOCTOU），端口被别的进程抢占时
 * sing-box 会启动失败并落日志；调用方应在启动失败后重新分配端口重试。
 */
object PortAllocator {

    const val RANGE_START: Int = 21000
    const val RANGE_END: Int = 21999

    /**
     * 返回一个空闲端口。区间内无空闲端口时抛 IllegalStateException。
     */
    fun allocate(existing: Set<Int>): Int {
        for (port in RANGE_START..RANGE_END) {
            if (port in existing) continue
            if (isFree(port)) return port
        }
        throw IllegalStateException(
            "本地代理端口已用完：$RANGE_START-$RANGE_END 内无空闲端口" +
                "（已分配 ${existing.size} 个）",
        )
    }

    private fun isFree(port: Int): Boolean {
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = false
                socket.bind(InetSocketAddress("127.0.0.1", port))
            }
            true
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }
}

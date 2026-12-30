package com.onebitmonochrome.blacksbbox.proxy.subscription

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 订阅拉取：同步阻塞，调用方须放在 IO 线程。只连接用户填写的 URL，
 * 支持 http/https 与跨协议重定向，超时 15 秒。异常信息不包含 URL
 * （订阅 URL 常带 token，避免进日志）。
 */
object SubscriptionFetcher {

    private const val TIMEOUT_MS = 15_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_BYTES = 10 * 1024 * 1024

    fun fetch(url: String): String {
        var current = try {
            URL(url.trim())
        } catch (e: Exception) {
            throw IllegalArgumentException("订阅 URL 格式不正确")
        }
        var redirects = 0
        while (true) {
            if (current.protocol != "http" && current.protocol != "https") {
                throw IllegalArgumentException("订阅 URL 只支持 http/https")
            }
            val conn = current.openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = false // 手动跟随，支持 http<->https
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "clash.meta")
                conn.setRequestProperty("Accept", "*/*")
                val code = conn.responseCode
                when {
                    code in 300..399 -> {
                        val location = conn.getHeaderField("Location")
                            ?: throw IOException("订阅服务器重定向但未给出目标地址（HTTP $code）")
                        if (++redirects > MAX_REDIRECTS) {
                            throw IOException("订阅服务器重定向次数过多")
                        }
                        current = URL(current, location)
                    }
                    code in 200..299 -> {
                        val out = ByteArrayOutputStream()
                        conn.inputStream.use { input ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                if (out.size() > MAX_BYTES) {
                                    throw IOException("订阅内容过大（超过 10MB）")
                                }
                            }
                        }
                        return String(out.toByteArray(), Charsets.UTF_8)
                    }
                    else -> throw IOException("拉取订阅失败（HTTP $code）")
                }
            } finally {
                conn.disconnect()
            }
        }
    }
}

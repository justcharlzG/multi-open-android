package com.onebitmonochrome.blacksbbox.proxy

import android.content.Context
import android.util.Log
import com.onebitmonochrome.blacksbbox.proxy.core.ProxyAssignmentStore
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import top.niunaijun.blackbox.core.NativeCore

/**
 * Runs inside each clone process from BlackBoxLoader.beforeCreateApplication.
 * Reads the assignment for (userId, packageName) from the host data dir
 * (filesDir/blackbox/proxy/, exempt from IO redirection) and, when a node is
 * assigned and the master switch is on, enables the native connect/DNS hook
 * plus a Java ProxySelector fallback for OkHttp-style traffic.
 */
object CloneProxyInjector {

    private const val TAG = "CloneProxyInjector"

    fun inject(hostContext: Context, packageName: String?, userId: Int) {
        if (packageName.isNullOrEmpty()) return
        try {
            val proxyDir = File(hostContext.filesDir, "blackbox/proxy")
            val enabled = File(proxyDir, "enabled").let {
                it.exists() && it.readText().trim() == "1"
            }
            if (!enabled) return
            val assignment = ProxyAssignmentStore(hostContext)
                .assignmentFor(userId, packageName) ?: return
            val nodeId = assignment.nodeId ?: return
            if (assignment.localPort <= 0) {
                Log.w(TAG, "clone $packageName user=$userId has node but no local port")
                return
            }
            val ok = NativeCore.enableProxyHook(assignment.localPort, assignment.blockUdp)
            Log.i(
                TAG,
                "clone $packageName user=$userId node=$nodeId port=${assignment.localPort} " +
                    "blockUdp=${assignment.blockUdp} nativeHook=$ok"
            )
            installJavaProxyFallback(assignment.localPort)
        } catch (e: Throwable) {
            Log.e(TAG, "inject failed for $packageName user=$userId: ${e.message}")
        }
    }

    private fun installJavaProxyFallback(socksPort: Int) {
        try {
            System.setProperty("socksProxyHost", "127.0.0.1")
            System.setProperty("socksProxyPort", socksPort.toString())
            val fallback = ProxySelector.getDefault()
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI?): MutableList<Proxy> {
                    val host = uri?.host ?: return mutableListOf(Proxy.NO_PROXY)
                    if (host == "127.0.0.1" || host == "localhost" || host.endsWith(".local")) {
                        return mutableListOf(Proxy.NO_PROXY)
                    }
                    return mutableListOf(
                        Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
                    )
                }

                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) {
                    fallback?.connectFailed(uri, sa, ioe)
                }
            })
        } catch (e: Throwable) {
            Log.w(TAG, "java proxy fallback failed: ${e.message}")
        }
    }
}

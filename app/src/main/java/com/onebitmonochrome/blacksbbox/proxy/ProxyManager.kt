package com.onebitmonochrome.blacksbbox.proxy

import android.content.Context
import android.util.Log
import com.onebitmonochrome.blacksbbox.proxy.core.ProxyAssignment
import com.onebitmonochrome.blacksbbox.proxy.core.ProxyAssignmentStore
import com.onebitmonochrome.blacksbbox.proxy.singbox.PortAllocator
import com.onebitmonochrome.blacksbbox.proxy.singbox.SingBoxRunner
import com.onebitmonochrome.blacksbbox.proxy.subscription.ProxyNode
import com.onebitmonochrome.blacksbbox.proxy.subscription.SubscriptionFetcher
import com.onebitmonochrome.blacksbbox.proxy.subscription.SubscriptionParser
import com.onebitmonochrome.blacksbbox.proxy.subscription.SubscriptionStore

/**
 * Coordinates subscription, per-clone assignments and the sing-box process.
 * Host process only. Clone processes read assignments.json directly
 * (see BlackBoxLoader) because they share the host UID and data dir;
 * the file lives under filesDir/blackbox/proxy/ whose path contains
 * "/blackbox/" and is therefore exempt from IO path redirection.
 */
object ProxyManager {

    private const val TAG = "ProxyManager"
    private const val PREFS = "proxy_manager"
    private const val KEY_ENABLED = "proxy_enabled"
    private const val KEY_BLOCK_UDP = "proxy_block_udp"

    @Volatile
    private var runner: SingBoxRunner? = null

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun blockUdpDefault(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BLOCK_UDP, true)

    fun setBlockUdpDefault(context: Context, block: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_BLOCK_UDP, block).apply()
        // Apply to existing assignments so clone processes pick it up on next launch.
        val store = ProxyAssignmentStore(context)
        store.save(store.load().map { it.copy(blockUdp = block) })
    }

    fun nodes(context: Context): List<ProxyNode> = SubscriptionStore(context).loadNodes()

    fun subscriptionUrl(context: Context): String? = SubscriptionStore(context).loadUrl()

    fun assignments(context: Context): List<ProxyAssignment> =
        ProxyAssignmentStore(context).load()

    fun assignmentFor(context: Context, userId: Int, packageName: String): ProxyAssignment? =
        ProxyAssignmentStore(context).assignmentFor(userId, packageName)

    fun statusText(context: Context): String {
        val r = runner
        return when {
            !isEnabled(context) -> "代理总开关已关闭，克隆直连"
            r == null -> "sing-box 未启动"
            else -> r.statusText
        }
    }

    /** Blocking; call from a background thread. Returns node count. */
    fun importSubscription(context: Context, url: String?, content: String): Int {
        val nodes = SubscriptionParser.parse(content)
        SubscriptionStore(context).saveSubscription(url, content, nodes)
        Log.i(TAG, "subscription imported: ${nodes.size} nodes")
        applyIfEnabled(context)
        return nodes.size
    }

    /** Blocking; call from a background thread. Returns node count. */
    fun refreshSubscription(context: Context): Int {
        val url = subscriptionUrl(context)
            ?: throw IllegalStateException("还没有配置订阅链接")
        val content = SubscriptionFetcher.fetch(url)
        return importSubscription(context, url, content)
    }

    /**
     * Assign a node (or null = direct) to one clone. Allocates a stable local
     * SOCKS port per clone. Returns the saved assignment.
     */
    fun assign(context: Context, userId: Int, packageName: String, nodeId: String?): ProxyAssignment {
        val store = ProxyAssignmentStore(context)
        val all = store.load().toMutableList()
        val index = all.indexOfFirst { it.userId == userId && it.packageName == packageName }
        val existing = all.getOrNull(index)
        val port = when {
            nodeId == null -> existing?.localPort ?: 0
            existing != null && existing.localPort > 0 -> existing.localPort
            else -> PortAllocator.allocate(all.map { it.localPort }.filter { it > 0 }.toSet())
        }
        val updated = ProxyAssignment(
            userId = userId,
            packageName = packageName,
            nodeId = nodeId,
            localPort = port,
            blockUdp = existing?.blockUdp ?: blockUdpDefault(context)
        )
        if (index >= 0) all[index] = updated else all.add(updated)
        store.save(all)
        applyIfEnabled(context)
        return updated
    }

    fun setEnabled(context: Context, enabled: Boolean): Result<Unit> {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        // Flag file clone processes can read without touching host preferences.
        try {
            val dir = java.io.File(context.filesDir, "blackbox/proxy").apply { mkdirs() }
            java.io.File(dir, "enabled").writeText(if (enabled) "1" else "0")
        } catch (e: Exception) {
            Log.e(TAG, "write enabled flag failed: ${e.message}")
        }
        return if (enabled) startSingBox(context) else {
            runner?.stop()
            Result.success(Unit)
        }
    }

    fun startSingBox(context: Context): Result<Unit> {
        val assignments = assignments(context).filter { it.nodeId != null }
        if (assignments.isEmpty()) {
            runner?.stop()
            return Result.success(Unit)
        }
        val r = runner ?: SingBoxRunner(context.applicationContext).also { runner = it }
        return r.start(assignments, nodes(context))
    }

    private fun applyIfEnabled(context: Context) {
        if (!isEnabled(context)) return
        val result = startSingBox(context)
        result.onFailure { Log.e(TAG, "sing-box restart failed: ${it.message}") }
    }
}

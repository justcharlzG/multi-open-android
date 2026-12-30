package com.onebitmonochrome.blacksbbox.proxy.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.onebitmonochrome.blacksbbox.proxy.ProxyManager
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import top.niunaijun.blackbox.BlackBoxCore

/**
 * 订阅与每份代理管理页。程序化 UI，复用 BaseActivity。
 * 克隆列表 = 全部虚拟用户 × 已安装克隆，点击每行选择不走代理或节点。
 */
class ProxyActivity : BaseActivity() {

    private lateinit var statusView: TextView
    private lateinit var nodesView: TextView
    private lateinit var clonesContainer: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var contentInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "代理与订阅"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 32, 40, 40)
        }
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)

        statusView = TextView(this).apply { textSize = 15f }
        root.addView(statusView)

        val masterSwitch = Switch(this).apply {
            text = "代理总开关"
            isChecked = ProxyManager.isEnabled(this@ProxyActivity)
            setOnCheckedChangeListener { _, checked ->
                Thread {
                    val result = ProxyManager.setEnabled(this@ProxyActivity, checked)
                    runOnUiThread {
                        result.onFailure { toast("启动失败：${it.message}") }
                        refresh()
                    }
                }.start()
            }
        }
        root.addView(masterSwitch)

        val udpSwitch = Switch(this).apply {
            text = "阻断克隆 UDP（防 QUIC 绕过代理，默认开；关掉后 UDP 直连）"
            isChecked = ProxyManager.blockUdpDefault(this@ProxyActivity)
            setOnCheckedChangeListener { _, checked ->
                ProxyManager.setBlockUdpDefault(this@ProxyActivity, checked)
                toast("已保存，克隆重启后生效")
            }
        }
        root.addView(udpSwitch)

        root.addView(sectionTitle("订阅"))
        urlInput = EditText(this).apply {
            hint = "订阅链接 https://…（只连你填的地址）"
            setText(ProxyManager.subscriptionUrl(this@ProxyActivity) ?: "")
            setSingleLine(true)
        }
        root.addView(urlInput)
        root.addView(Button(this).apply {
            text = "拉取并导入订阅链接"
            setOnClickListener { importFromUrl() }
        })
        contentInput = EditText(this).apply {
            hint = "或粘贴订阅内容（Clash YAML / base64 / sing-box JSON）"
            minLines = 3
        }
        root.addView(contentInput)
        root.addView(Button(this).apply {
            text = "导入粘贴内容"
            setOnClickListener { importFromContent() }
        })
        root.addView(Button(this).apply {
            text = "刷新订阅"
            setOnClickListener {
                runAsync("刷新中…") { ProxyManager.refreshSubscription(this@ProxyActivity) }
            }
        })

        nodesView = TextView(this).apply { textSize = 13f }
        root.addView(nodesView)

        root.addView(sectionTitle("每份克隆的代理（点击一行选择）"))
        clonesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(clonesContainer)

        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (::statusView.isInitialized) refresh()
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        setPadding(0, 36, 0, 12)
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun runAsync(working: String, block: () -> Int) {
        toast(working)
        Thread {
            try {
                val count = block()
                runOnUiThread {
                    toast("完成，共 $count 个节点")
                    refresh()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("失败：${e.message}") }
            }
        }.start()
    }

    private fun importFromUrl() {
        val url = urlInput.text.toString().trim()
        if (url.isEmpty()) {
            toast("先填订阅链接")
            return
        }
        runAsync("拉取中…") {
            val content = com.onebitmonochrome.blacksbbox.proxy.subscription.SubscriptionFetcher.fetch(url)
            ProxyManager.importSubscription(this, url, content)
        }
    }

    private fun importFromContent() {
        val content = contentInput.text.toString()
        if (content.isBlank()) {
            toast("先粘贴订阅内容")
            return
        }
        runAsync("导入中…") {
            ProxyManager.importSubscription(this, urlInput.text.toString().trim().ifEmpty { null }, content)
        }
    }

    private fun refresh() {
        statusView.text = "状态：${ProxyManager.statusText(this)}"
        val nodes = ProxyManager.nodes(this)
        nodesView.text = if (nodes.isEmpty()) {
            "节点池为空，先导入订阅。"
        } else {
            "节点池 ${nodes.size} 个：\n" + nodes.joinToString("\n") {
                "· ${it.name}（${it.type} ${it.server}:${it.serverPort}）"
            }
        }
        rebuildCloneList()
    }

    private fun rebuildCloneList() {
        clonesContainer.removeAllViews()
        val nodes = ProxyManager.nodes(this)
        val assignments = ProxyManager.assignments(this)
            .associateBy { it.userId to it.packageName }
        var rows = 0
        try {
            for (user in BlackBoxCore.get().users) {
                val apps = BlackBoxCore.get().getInstalledApplications(0, user.id)
                for (app in apps) {
                    rows++
                    val assignment = assignments[user.id to app.packageName]
                    val nodeName = assignment?.nodeId?.let { id ->
                        nodes.firstOrNull { it.id == id }?.name ?: "节点已失效"
                    }
                    val proxyText = when {
                        assignment?.nodeId == null -> "不走代理"
                        else -> "$nodeName · 本地端口 ${assignment.localPort}"
                    }
                    val label = app.loadLabel(packageManager).toString()
                    val row = TextView(this).apply {
                        text = "用户${user.id} · $label\n${app.packageName}\n$proxyText"
                        textSize = 14f
                        setPadding(24, 20, 24, 20)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        setOnClickListener {
                            chooseNode(user.id, app.packageName, label)
                        }
                    }
                    clonesContainer.addView(row)
                }
            }
        } catch (e: Exception) {
            clonesContainer.addView(TextView(this).apply {
                text = "读取克隆列表失败：${e.message}"
            })
            return
        }
        if (rows == 0) {
            clonesContainer.addView(TextView(this).apply {
                text = "还没有克隆，先在主页复制 App 再回来配代理。"
            })
        }
    }

    private fun chooseNode(userId: Int, packageName: String, label: String) {
        val nodes = ProxyManager.nodes(this)
        val options = listOf("不走代理") + nodes.map { "${it.name}（${it.type}）" }
        AlertDialog.Builder(this)
            .setTitle("$label · 用户$userId")
            .setItems(options.toTypedArray()) { _, which ->
                val nodeId = if (which == 0) null else nodes[which - 1].id
                Thread {
                    try {
                        ProxyManager.assign(this, userId, packageName, nodeId)
                        runOnUiThread {
                            toast("已保存，克隆重启后生效")
                            refresh()
                        }
                    } catch (e: Exception) {
                        runOnUiThread { toast("保存失败：${e.message}") }
                    }
                }.start()
            }
            .show()
    }

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, ProxyActivity::class.java))
        }
    }
}

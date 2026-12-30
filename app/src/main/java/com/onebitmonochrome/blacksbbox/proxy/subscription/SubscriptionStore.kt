package com.onebitmonochrome.blacksbbox.proxy.subscription

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 订阅数据加密存储：订阅 URL、订阅原文、节点池 JSON 用 Android Keystore
 * 中的 AES-256-GCM 密钥加密后存入 filesDir/blackbox/proxy/subscription.enc。
 * 文件格式：[1 字节 IV 长度][IV][密文]。凭据不进日志（本类不打任何日志）。
 *
 * 需要 API 23+（AndroidKeyStore AES 密钥）；更低版本抛 [IllegalStateException]。
 */
class SubscriptionStore(context: Context) {

    private val file: File = File(context.filesDir, "blackbox/proxy/subscription.enc")

    fun saveSubscription(url: String?, content: String, nodes: List<ProxyNode>) {
        val plain = JsonMini.stringify(
            linkedMapOf<String, Any?>(
                "url" to url,
                "content" to content,
                "nodes" to nodes.map { n ->
                    linkedMapOf<String, Any?>(
                        "id" to n.id,
                        "name" to n.name,
                        "type" to n.type,
                        "server" to n.server,
                        "serverPort" to n.serverPort,
                        "outboundJson" to n.outboundJson
                    )
                }
            )
        )
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val cipherText = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))

        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use { out ->
            out.write(iv.size)
            out.write(iv)
            out.write(cipherText)
        }
        if (!tmp.renameTo(file)) {
            // 个别文件系统 rename 覆盖失败时退化为直接写
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    fun loadNodes(): List<ProxyNode> {
        val root = loadRoot() ?: return emptyList()
        val nodes = root["nodes"] as? List<*> ?: return emptyList()
        return nodes.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val id = m["id"] as? String ?: return@mapNotNull null
            val name = m["name"] as? String ?: return@mapNotNull null
            val type = m["type"] as? String ?: return@mapNotNull null
            val server = m["server"] as? String ?: return@mapNotNull null
            val port = (m["serverPort"] as? Number)?.toInt() ?: return@mapNotNull null
            val outboundJson = m["outboundJson"] as? String ?: return@mapNotNull null
            ProxyNode(id, name, type, server, port, outboundJson)
        }
    }

    fun loadUrl(): String? = loadRoot()?.get("url") as? String

    fun clear() {
        if (file.exists()) file.delete()
        val tmp = File(file.parentFile, file.name + ".tmp")
        if (tmp.exists()) tmp.delete()
    }

    /** 文件不存在返回 null；解密/解析失败抛 IllegalStateException（不静默吞掉，避免误判为空订阅）。 */
    private fun loadRoot(): Map<String, Any?>? {
        if (!file.exists()) return null
        val bytes = file.readBytes()
        if (bytes.size < 2) throw IllegalStateException("订阅数据已损坏")
        val ivLength = bytes[0].toInt() and 0xFF
        if (ivLength <= 0 || bytes.size <= 1 + ivLength) {
            throw IllegalStateException("订阅数据已损坏")
        }
        val iv = bytes.copyOfRange(1, 1 + ivLength)
        val cipherText = bytes.copyOfRange(1 + ivLength, bytes.size)
        val plain = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        } catch (e: Exception) {
            throw IllegalStateException("订阅数据解密失败", e)
        }
        val root = try {
            JsonMini.parse(plain)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("订阅数据已损坏", e)
        }
        @Suppress("UNCHECKED_CAST")
        return root as? Map<String, Any?> ?: throw IllegalStateException("订阅数据已损坏")
    }

    // 已在方法内做 API 23 运行时检查
    @SuppressLint("NewApi")
    private fun getOrCreateKey(): SecretKey {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            throw IllegalStateException("订阅加密存储需要 Android 6.0（API 23）及以上")
        }
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "blackbox_proxy_subscription"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

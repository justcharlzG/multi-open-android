package com.onebitmonochrome.blacksbbox.proxy.core

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * ProxyAssignment 列表与 JSON 文本的互转（纯函数，不依赖 Context，JVM 单元测试直接测）。
 *
 * 格式：[{"userId":0,"packageName":"com.example.app","nodeId":"n1","localPort":21001,"blockUdp":true}, ...]
 * 解码容忍缺省字段：nodeId 缺省为 null（直连）、localPort 缺省为 0（未分配）、blockUdp 缺省为 true；
 * 类型错误抛 IllegalArgumentException 并指出第几条。
 */
object ProxyAssignmentJson {

    fun encode(assignments: List<ProxyAssignment>): String {
        val sb = StringBuilder()
        sb.append('[')
        assignments.forEachIndexed { index, a ->
            if (index > 0) sb.append(',')
            sb.append('{')
            sb.append("\"userId\":").append(a.userId)
            sb.append(",\"packageName\":").append(MiniJson.quote(a.packageName))
            sb.append(",\"nodeId\":")
            if (a.nodeId == null) sb.append("null") else sb.append(MiniJson.quote(a.nodeId))
            sb.append(",\"localPort\":").append(a.localPort)
            sb.append(",\"blockUdp\":").append(a.blockUdp)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    fun decode(text: String): List<ProxyAssignment> {
        if (text.isBlank()) return emptyList()
        val root = MiniJson.parse(text)
        val array = root as? List<*>
            ?: throw IllegalArgumentException("代理分配 JSON 顶层必须是数组")
        return array.mapIndexed { index, item ->
            val obj = item as? Map<*, *>
                ?: throw IllegalArgumentException("代理分配 JSON 第 ${index + 1} 条必须是对象")
            ProxyAssignment(
                userId = intField(obj, "userId", index)
                    ?: throw IllegalArgumentException("代理分配 JSON 第 ${index + 1} 条缺少 userId"),
                packageName = obj["packageName"] as? String
                    ?: throw IllegalArgumentException("代理分配 JSON 第 ${index + 1} 条缺少 packageName"),
                nodeId = when (val v = obj["nodeId"]) {
                    null -> null
                    is String -> v
                    else -> throw IllegalArgumentException(
                        "代理分配 JSON 第 ${index + 1} 条 nodeId 必须是字符串或 null",
                    )
                },
                localPort = intField(obj, "localPort", index) ?: 0,
                blockUdp = when (val v = obj["blockUdp"]) {
                    null -> true
                    is Boolean -> v
                    else -> throw IllegalArgumentException(
                        "代理分配 JSON 第 ${index + 1} 条 blockUdp 必须是布尔值",
                    )
                },
            )
        }
    }

    /** 读取整数字段；缺失返回 null，类型不对抛错。容忍 21001.0 这类写法。 */
    private fun intField(obj: Map<*, *>, key: String, index: Int): Int? =
        when (val v = obj[key]) {
            null -> null
            is Long -> {
                if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) {
                    throw IllegalArgumentException("代理分配 JSON 第 ${index + 1} 条 $key 超出整数范围")
                }
                v.toInt()
            }
            is Double -> {
                if (v % 1.0 != 0.0) {
                    throw IllegalArgumentException("代理分配 JSON 第 ${index + 1} 条 $key 必须是整数")
                }
                v.toInt()
            }
            else -> throw IllegalArgumentException("代理分配 JSON 第 ${index + 1} 条 $key 必须是整数")
        }
}

/**
 * 代理分配的持久化：filesDir/blackbox/proxy/assignments.json。
 *
 * 文件里只有 userId / 包名 / 节点 id / 本地端口，不含任何节点凭据，明文存放。
 * （含凭据的 sing-box 配置由 SingBoxRunner 单独写并 chmod 0600。）
 * 写入走 tmp 文件 + rename 原子替换，进程被杀也不会留下半截文件。
 */
class ProxyAssignmentStore private constructor(
    private val file: File,
) {
    constructor(context: Context) : this(
        File(File(File(context.filesDir, "blackbox"), "proxy"), "assignments.json"),
    )

    /**
     * 读取全部代理分配。文件不存在返回空列表。
     * 文件损坏时抛 IllegalStateException——宁可报错也不能静默当作“全部直连”，
     * 否则本应走代理的克隆会无提示地直连泄漏真实 IP。
     */
    @Synchronized
    fun load(): List<ProxyAssignment> {
        if (!file.isFile) return emptyList()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw IllegalStateException("读取代理分配文件失败：${e.message}", e)
        }
        return try {
            ProxyAssignmentJson.decode(text)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("代理分配文件已损坏：${e.message}", e)
        }
    }

    /** 原子保存全部代理分配（tmp + rename）。失败抛 IllegalStateException。 */
    @Synchronized
    fun save(assignments: List<ProxyAssignment>) {
        val dir = file.parentFile
            ?: throw IllegalStateException("代理分配文件路径异常：${file.path}")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("无法创建代理配置目录：${dir.path}")
        }
        val tmp = File(dir, file.name + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(ProxyAssignmentJson.encode(assignments).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                // 少数文件系统上 rename 不能覆盖已存在文件，退化为删后重命名。
                if (file.exists() && !file.delete()) {
                    throw IOException("无法删除旧代理分配文件")
                }
                if (!tmp.renameTo(file)) {
                    throw IOException("rename 失败")
                }
            }
        } catch (e: IOException) {
            tmp.delete()
            throw IllegalStateException("保存代理分配失败：${e.message}", e)
        }
    }

    /** 查某个克隆的代理分配；没有记录返回 null（调用方应按直连处理）。 */
    fun assignmentFor(userId: Int, packageName: String): ProxyAssignment? =
        load().firstOrNull { it.userId == userId && it.packageName == packageName }
}

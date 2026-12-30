package com.onebitmonochrome.blacksbbox.proxy.singbox

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import com.onebitmonochrome.blacksbbox.proxy.core.ProxyAssignment
import com.onebitmonochrome.blacksbbox.proxy.subscription.ProxyNode
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * sing-box 子进程运行层。
 *
 * - 二进制：nativeLibraryDir/libsingbox.so（随 APK 打包的 native 库，需可执行）；
 * - 配置：filesDir/blackbox/proxy/singbox.json，含节点凭据，权限 0600；
 * - 日志：filesDir/blackbox/proxy/singbox.log，只收子进程 stdout/stderr，
 *   不写配置内容；每次（重）启动前截断保留尾部，避免无限增长；
 * - 守护线程 waitFor，意外退出自动重启最多 3 次（间隔 1s/2s/4s 递增，
 *   稳定运行超过 60 秒后计数清零）；stop() 后不再重启。
 *
 * 线程安全：start/stop/restart 内部同步，statusText/isRunning 可任意线程读。
 */
class SingBoxRunner(context: Context) {

    private val binaryFile = File(context.applicationInfo.nativeLibraryDir, "libsingbox.so")
    private val proxyDir = File(File(context.filesDir, "blackbox"), "proxy")
    private val configFile = File(proxyDir, "singbox.json")
    private val logFile = File(proxyDir, "singbox.log")

    private val lock = Any()

    @Volatile
    private var process: Process? = null

    /** 是否希望进程保持运行（stop 后为 false，守护线程据此决定要不要重启）。 */
    @Volatile
    private var desiredRunning = false

    /** 代次：每次 start/stop 递增，旧守护线程发现代次变化就退出，避免误重启。 */
    @Volatile
    private var generation = 0

    @Volatile
    private var lastError: String? = null

    /** 中文状态文本，如“运行中（pid=1234）”“未运行”“二进制缺失：…”。 */
    val statusText: String
        get() {
            val current = process
            if (current != null && isAlive(current)) {
                val pid = pidOf(current)
                return if (pid > 0) "运行中（pid=$pid）" else "运行中"
            }
            if (!binaryFile.isFile) {
                return "二进制缺失：${binaryFile.absolutePath} 不存在，" +
                    "请确认 libsingbox.so 已随 APK 打包到 native 库目录"
            }
            if (!binaryFile.canExecute()) {
                return "二进制不可执行：${binaryFile.absolutePath} 无执行权限，" +
                    "请确认 APK 打包时保留了 native 库的执行权限"
            }
            val error = lastError
            return if (error != null) "未运行：$error" else "未运行"
        }

    fun isRunning(): Boolean {
        val current = process ?: return false
        return isAlive(current)
    }

    /**
     * 按给定分配与节点启动 sing-box。已在运行时等价于 restart（用新配置重启）。
     * 失败（配置非法、二进制缺失/不可执行、启动异常）返回 Result.failure，原因在异常 message 里（中文）。
     */
    fun start(assignments: List<ProxyAssignment>, nodes: List<ProxyNode>): Result<Unit> {
        synchronized(lock) {
            stopLocked()
            return startLocked(assignments, nodes)
        }
    }

    /** 停止 sing-box，之后守护线程不会再自动重启。未运行时调用无副作用。 */
    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    /** 用新分配/节点重启 sing-box。 */
    fun restart(assignments: List<ProxyAssignment>, nodes: List<ProxyNode>): Result<Unit> =
        start(assignments, nodes)

    // ---- 内部实现（调用方需持有 lock，守护线程除外） ----

    private fun startLocked(
        assignments: List<ProxyAssignment>,
        nodes: List<ProxyNode>,
    ): Result<Unit> {
        val configJson = try {
            SingBoxConfigBuilder.build(assignments, nodes)
        } catch (e: IllegalArgumentException) {
            lastError = "配置生成失败：${e.message}"
            return Result.failure(e)
        }

        if (!binaryFile.isFile) {
            val error = IllegalStateException(
                "sing-box 二进制缺失：${binaryFile.absolutePath} 不存在",
            )
            lastError = error.message
            return Result.failure(error)
        }
        if (!binaryFile.canExecute()) {
            // 尝试补执行权限（部分打包方式会丢权限位）。
            binaryFile.setExecutable(true, false)
        }
        if (!binaryFile.canExecute()) {
            val error = IllegalStateException(
                "sing-box 二进制不可执行：${binaryFile.absolutePath} 无执行权限",
            )
            lastError = error.message
            return Result.failure(error)
        }

        try {
            if (!proxyDir.isDirectory && !proxyDir.mkdirs() && !proxyDir.isDirectory) {
                throw IOException("无法创建目录 ${proxyDir.path}")
            }
            writeConfigFile(configJson)
            trimLogFile()
        } catch (e: IOException) {
            lastError = "写入 sing-box 配置失败：${e.message}"
            return Result.failure(IllegalStateException(lastError, e))
        }

        desiredRunning = true
        generation++
        val gen = generation
        return try {
            val started = launchProcess()
            process = started
            lastError = null
            startWatcher(gen, started)
            Result.success(Unit)
        } catch (e: IOException) {
            desiredRunning = false
            lastError = "启动 sing-box 失败：${e.message}"
            Result.failure(IllegalStateException(lastError, e))
        }
    }

    private fun stopLocked() {
        desiredRunning = false
        generation++
        val current = process
        process = null
        lastError = null
        if (current != null && isAlive(current)) {
            current.destroy()
            // 等它真正退出再返回，避免 restart 时旧进程还占着 inbound 端口。
            // Process.waitFor(timeout) 需要 API 26，这里轮询 exitValue 兼容 minSdk 21。
            val deadline = System.currentTimeMillis() + STOP_WAIT_MS
            while (isAlive(current) && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(50)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun launchProcess(): Process {
        val builder = ProcessBuilder(
            binaryFile.absolutePath,
            "run",
            "-c",
            configFile.absolutePath,
        )
        builder.directory(proxyDir)
        builder.redirectErrorStream(true)
        val started = builder.start()
        // ProcessBuilder.Redirect 需要 API 26，minSdk 21 下用守护线程把输出泵进日志文件。
        // 日志只收子进程 stdout/stderr；配置内容从不写入日志。
        startLogPump(started)
        return started
    }

    /** 把子进程合并后的 stdout/stderr 追加写入日志文件，进程退出后线程自然结束。 */
    private fun startLogPump(target: Process) {
        val thread = Thread({
            try {
                target.inputStream.use { input ->
                    FileOutputStream(logFile, true).use { out ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            out.flush()
                        }
                    }
                }
            } catch (ignored: IOException) {
                // 进程被杀时管道关闭属正常，日志泵静默退出。
            }
        }, "singbox-log-pump")
        thread.isDaemon = true
        thread.start()
    }

    /**
     * 守护线程：等待进程退出；若仍希望运行且代次未变，有限次自动重启。
     * 重启沿用已写好的配置文件（凭据不经内存外泄到日志）。
     */
    private fun startWatcher(gen: Int, first: Process) {
        val thread = Thread({
            var current: Process? = first
            var restartCount = 0
            var lastFailure = "进程意外退出"
            while (true) {
                val proc = current
                if (proc != null) {
                    val startedAt = System.currentTimeMillis()
                    val exitCode = try {
                        proc.waitFor()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Thread
                    }
                    val uptimeMs = System.currentTimeMillis() - startedAt
                    synchronized(lock) {
                        if (!desiredRunning || gen != generation) {
                            return@Thread // 已被 stop/start 取代，不再重启
                        }
                        if (process === proc) {
                            process = null
                        }
                        if (uptimeMs >= STABLE_UPTIME_MS) {
                            restartCount = 0 // 稳定运行过，重新计重启次数
                        }
                    }
                    current = null
                    lastFailure = "进程意外退出（exit=$exitCode）"
                }

                // 决定是否重启及退避间隔（1s / 2s / 4s）。
                val delayMs: Long
                synchronized(lock) {
                    if (!desiredRunning || gen != generation) {
                        return@Thread
                    }
                    if (restartCount >= MAX_RESTARTS) {
                        desiredRunning = false
                        lastError = "$lastFailure，已自动重启 $MAX_RESTARTS 次仍失败，" +
                            "停止重试，请查看日志 ${logFile.name}"
                        return@Thread
                    }
                    restartCount++
                    delayMs = BASE_RESTART_DELAY_MS shl (restartCount - 1)
                    lastError = "$lastFailure，${delayMs / 1000} 秒后自动重启" +
                        "（第 $restartCount/$MAX_RESTARTS 次）"
                }

                try {
                    Thread.sleep(delayMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }

                synchronized(lock) {
                    if (!desiredRunning || gen != generation) {
                        return@Thread
                    }
                    try {
                        trimLogFile()
                        val relaunched = launchProcess()
                        current = relaunched
                        process = relaunched
                        lastError = null
                    } catch (e: IOException) {
                        // 启动本身失败也计入重启次数，下一轮走退避判定。
                        current = null
                        lastFailure = "自动重启 sing-box 失败：${e.message}"
                    }
                }
            }
        }, "singbox-watcher")
        thread.isDaemon = true
        thread.start()
    }

    /**
     * 写配置文件并收紧权限到 0600（内含节点凭据）。
     * 先建 tmp 并 chmod 0600 再写内容，最后 rename 覆盖，避免凭据短暂以默认权限落盘。
     */
    private fun writeConfigFile(configJson: String) {
        val tmp = File(proxyDir, configFile.name + ".tmp")
        if (tmp.exists()) tmp.delete()
        if (!tmp.createNewFile()) {
            throw IOException("无法创建临时配置文件 ${tmp.path}")
        }
        chmod600(tmp)
        FileOutputStream(tmp).use { out ->
            out.write(configJson.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(configFile)) {
            if (configFile.exists() && !configFile.delete()) {
                tmp.delete()
                throw IOException("无法删除旧配置文件")
            }
            if (!tmp.renameTo(configFile)) {
                tmp.delete()
                throw IOException("配置文件 rename 失败")
            }
        }
        chmod600(configFile)
    }

    private fun chmod600(file: File) {
        try {
            Os.chmod(file.absolutePath, 0b110_000_000) // 0600
        } catch (e: ErrnoException) {
            // 退化为 File API：先去掉所有人权限，再只给属主读写。
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    /** 日志超过上限时只保留尾部，防止 singbox.log 无限增长。 */
    private fun trimLogFile() {
        try {
            if (!logFile.isFile || logFile.length() <= MAX_LOG_BYTES) return
            val tail = ByteArray(LOG_TAIL_BYTES)
            val read = logFile.inputStream().use { input ->
                var toSkip = logFile.length() - LOG_TAIL_BYTES
                while (toSkip > 0) {
                    val skipped = input.skip(toSkip)
                    if (skipped <= 0) break
                    toSkip -= skipped
                }
                var offset = 0
                while (offset < tail.size) {
                    val n = input.read(tail, offset, tail.size - offset)
                    if (n < 0) break
                    offset += n
                }
                offset
            }
            FileOutputStream(logFile, false).use { out ->
                out.write(tail, 0, read)
            }
        } catch (e: IOException) {
            // 日志截断失败不阻塞启动。
        }
    }

    private fun isAlive(target: Process): Boolean =
        try {
            target.exitValue()
            false
        } catch (e: IllegalThreadStateException) {
            true
        }

    /**
     * 取子进程 pid。Process.pid() 在低版本 Android 上不存在，用反射兜底；
     * 取不到返回 -1，状态文本就不带 pid。
     */
    private fun pidOf(target: Process): Int {
        try {
            val method = target.javaClass.getMethod("pid")
            val value = method.invoke(target)
            if (value is Number) return value.toInt()
        } catch (ignored: Exception) {
            // 继续尝试字段
        }
        try {
            val field = target.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            val value = field.get(target)
            if (value is Number) return value.toInt()
        } catch (ignored: Exception) {
            // 取不到就算了
        }
        return -1
    }

    private companion object {
        const val MAX_RESTARTS = 3
        const val BASE_RESTART_DELAY_MS = 1000L
        const val STABLE_UPTIME_MS = 60_000L
        const val STOP_WAIT_MS = 2000L
        const val MAX_LOG_BYTES = 256 * 1024L
        const val LOG_TAIL_BYTES = 128 * 1024
    }
}

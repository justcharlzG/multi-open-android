# 安卓多开（本地自用版）

需求：选择系统 App 复制多份、环境隔离、配置代理订阅、每份单独选代理节点或不走代理、GitHub CI 编译。

## 基座

Black00Z/Blacks-BlackBox（ef0b30d, 2026-12-15），Apache-2.0。选型理由：工具链现代（Gradle 8.11.1 / AGP 8.10.1 / JDK 21 / NDK 28.2）、16KB 页对齐已做、有小米专项代码、虚拟多用户 userID 分页管理克隆。

备胎：ZiTanIOI/BlackBox 的 HyperOS/Android 16 修复（PendingTargetIntents、HCallbackProxy、bindServiceInstance hook）按需 cherry-pick，不整体换基座。

## 已切（2026-12-30）

- 崩溃自动上传 logcat+设备信息到作者服务器的整条链路：`LogSender` 改硬禁用桩（无网络代码）、`ClientConfiguration.getLogSenderChatId()` 返回 null、`SimpleCrashFix` 删除全部 sendLogs 调用、`BlackBoxCore.sendLogs()` 改禁用桩。设置页用户手动分享日志（系统分享面板）保留。
- CI 构建守卫：源码出现 `logs-sender-api` 直接拒绝构建。

## 代理全栈（2026-12-30 已实现，未真机验证）

数据流：订阅 → 节点池 → 每克隆分配节点 → sing-box 多入站（每克隆一个 127.0.0.1 SOCKS5 端口）→ 克隆进程内 native hook 把流量转发到该端口。

1. **订阅**（`proxy/subscription/`）：粘贴链接或内容，解析 Clash YAML proxies 子集、base64/明文 URI 列表（ss/vmess/vless/trojan/hy2/tuic/socks/http）、sing-box JSON，转 sing-box outbound。手写 JSON/YAML 最小解析，零新依赖，纯 JVM 可测。订阅 URL/原文/节点池用 Android Keystore AES-256-GCM 加密存 `filesDir/blackbox/proxy/subscription.enc`，不进日志；拉取只连用户填的链接。
2. **sing-box 运行**（`proxy/singbox/` + `scripts/fetch-sing-box.sh`）：CI 下载官方 sing-box 1.14.12 android-arm64，用 GitHub API asset digest 校验 SHA-256 后放 `jniLibs/arm64-v8a/libsingbox.so`（useLegacyPackaging 提取到 nativeLibraryDir 执行）。每克隆一个 socks 入站，route 按 inbound tag 绑节点，未分配克隆不进配置（直连）。配置含凭据，0600 落盘；崩溃有限次自恢复；日志落本地文件。
3. **每份转发**（`Bcore/.../Hook/ProxyHook.cpp` + `proxy/CloneProxyInjector.kt`）：克隆进程 `beforeCreateApplication` 读 `filesDir/blackbox/proxy/assignments.json`（路径含 `/blackbox/`，引擎 IO 重定向豁免）和总开关标志文件；分配了节点则启用 native hook：getaddrinfo 给域名分配 fake IP（198.18.0.0/15），connect 到 fake IP 时改连本地 SOCKS5 并以域名形式握手；真实公网 IP 也经 SOCKS5 转发防绕过；私网/loopback 直连；公网 IPv6 阻断；UDP 默认阻断防 QUIC 绕过（UI 可关，关后 UDP 直连）。Java 层 ProxySelector + socks 系统属性兜底 OkHttp 类流量。
4. **UI**（`proxy/ui/ProxyActivity.kt`，主页菜单「代理与订阅」）：总开关、UDP 阻断开关、订阅链接拉取/粘贴导入/刷新、节点列表、全部克隆逐份选「不走代理/节点X」并显示本地端口与 sing-box 状态。
5. **测试**（`app/src/test/.../proxy/`）：订阅三格式、sing-box 配置生成、fake IP 映射、assignments JSON 往返，JUnit4 纯 JVM，CI 有 unit-tests job 先行。

已知边界：只拦进程内 libc 路径，raw syscall/io_uring/静态解析器可绕过；Java DNS 可能走 netd 而非 libc getaddrinfo（ProxySelector 兜底覆盖 OkHttp 类）；armeabi-v7a 包无 sing-box 二进制（只打 arm64），代理不可用；AdBlock DNS VPN 仍在，占系统唯一 VPN 槽位，与外部代理 App 互斥（与本代理不冲突，本代理不用 VpnService）。

## 待做

- 依赖源收敛：jitpack/阿里云镜像锁版本，Dobby 预编译库与无源码 AAR 记录哈希。
- AdBlock DNS VPN 去留定版。

## 构建

GitHub Actions `.github/workflows/build-android.yml`：unit-tests job（fetch sing-box 校验哈希 + `:app:testDebugUnitTest`）通过后 build job 出包；手动触发选 debug（免签名）或 release（需仓库 Secrets：ANDROID_KEYSTORE_BASE64 / ANDROID_KEYSTORE_PASSWORD / ANDROID_KEY_ALIAS / ANDROID_KEY_PASSWORD）。产物 APK + SHA256SUMS 作为 artifact，保留 90 天。

## 未验证

CI 实际构建与单测结果、sing-box 1.14.12 资产名/digest 与配置格式（dns local 现代格式）、libsingbox.so 在 nativeLibraryDir 可执行性、小米 15 真机克隆目标 App 启动/登录、native hook 在目标 Android 版本挂 libc 四符号的效果、bionic freeaddrinfo 与 fake addrinfo 布局兼容、Java DNS 路径覆盖、GMS 与 Play Integrity 类 App。下一步：推 GitHub 跑 CI → 真机装 debug 包验克隆+代理出口 IP。

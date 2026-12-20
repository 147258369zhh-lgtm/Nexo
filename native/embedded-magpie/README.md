# Nexo 内置 Magpie

Nexo 发行构建会从固定上游编译真正的 Magpie 网关。Android ARM64 worker 和依赖许可随 APK 分发；不要求 Termux、不连接外置 Magpie、不安装其它应用。API Key 提供商可选择「内置喜鹊 · 对话 API」。配置的 `/models` 目录请求仍由 Nexo 发给原 HTTPS 服务；聊天请求经内置 `gateway.New().Handler()` 转发，上层仍用 Nexo 的提供商／模型身份。

## 构建

- 上游：`yetone/magpie` `v0.1.6903`，归档 SHA-256 `B5807A1487CC91483295E90FCCD706E3B707D6D0AB65265E6E737E9CAD0D9EEF`。Go 工具链固定为 `1.26.8`，依赖由上游 `go.sum` 校验。
- `:app:buildEmbeddedMagpie` 调用 `scripts/build_embedded_magpie.py`，把入口及最小桥接代码应用到已校验的上游快照。Gradle 把 worker 放入 `lib/arm64-v8a/libnexo_magpie_exec.so`，许可和 notices 放入 `assets/licenses/embedded-magpie/`。`.so` 是为了沿用 Android 原生库打包，实为独立 ARM64 PIE，不通过 JNI 执行。
- 首次构建需取得固定源码、编译器和 Go 模块；可设置 `NEXO_MAGPIE_GO` 指向已验证的工具链，`NEXO_MAGPIE_BUILD_CACHE` 指向缓存。Gradle 的 `--offline` 不约束 Go 下载行为。
- 独立开发验证可在仓库根目录运行：

```powershell
.\scripts\build-embedded-magpie.ps1 -Go <go.exe绝对路径> `
  -WorkDirectory <独立源码与缓存目录> `
  -OutputDirectory <独立jniLibs生成目录> -HostTest
```

## Android 执行范围

- 短生命周期 worker 为指定的 OpenAI 兼容 HTTPS 端点转发 API Key 聊天请求。使用系统 DNS、固定目标、禁用重定向，并限制并发。取消、握手失败或父管道关闭会触发回收。
- 账号守护进程提供独立的回环控制接口，负责用户授权的账号、额度、签到和路由。两种进程均由 Android 启动，通过 stdin 接收启动凭据，用随机凭据保护本机端口。仅监听回环地址不提供系统级沙箱隔离。
- Android 账号适配参考 [All-in](https://github.com/xunianooo/All-in/tree/bf50162ac25dcf0ff8197eafc49ccb54e891ac83)。WorkBuddy 国内版和国际版分开处理。全签遵守平台与账号开关，单签由用户指定目标。需要用户介入时返回 `action_required`，提交结果未知时保留 `pending`，防止自动重发。
- `smart` 优先选择即将重置的可用额度，`pace` 按周剩余额度与距重置时间计算每小时可用量。无有效窗口时沿用普通选路。显式指定账号优先，开启粘性后由成功请求绑定会话。
- `MagpiePrivacy.setEnabled` 提供默认关闭的本机设置。仅模型请求使用确定性占位符，两种进程共用独立的加密保存的 HMAC 密钥。回复按请求内的映射回填，支持 SSE 分片和工具参数。脱敏映射仅留在进程内，禁用上游发送记录文件。控制接口和供应商鉴权不参与替换。新增开关与策略的可见控件留待 Stage 3。

## 验证边界

`-HostTest` 包含凭据存储、网关入口和 Nexo 供应商桥接测试。全包回归另在已应用相同补丁的上游目录中，使用 Go 1.26.8、`CGO_ENABLED=0` 和 `nogui` 构建标签执行 `go test ./...`。Android 构建需逐个检查 ARM64 ELF 的 `PT_LOAD` 对齐和偏移。实测记录见仓库根目录的 `PROGRESS_STAGE2.md`。模拟 HTTP 与签名字段回放无法证明真实供应商接受签名、积分到账或真机进程正常。

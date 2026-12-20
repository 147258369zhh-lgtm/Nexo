# Nexo v2.0 Stage 2

启动基线为本地 `dfd1764b57fd31e665cc26987cd542ff215c6f1a`。已跟踪文件无改动，未跟踪的 `docs/review/` 保持原状。已核对仓库规范、第一阶段交接和只读总纲。启动记录见 `F:\NEXO\_safety\stage2\preflight.log`。

按 S1 至 S6 顺序执行。每项依次核对架构与运行类、受影响模块全量单测与 App 定向用例、App 三项 Kotlin 编译。S1 另验 Go 全量测试、Android arm64 产物和 16 KiB 对齐。通过后才提交，提交号在生成后记录。所有电脑端结果与 PHY110 实测分开列出。未进入 Stage 3 或 Stage 4。

## S1　启动、内存、运行库、喜鹊和后台服务（工程门禁通过）

- 本地提交 `618df41f67a0784bd2828610f5d68b6e21a368e3`。
- 从上游标签 v0.1.6903 获取归档，SHA-256 为 `b5807a1487cc91483295e90fccd706e3b707d6d0ab65265e6e737e9cad0d9eef`。已核对补丁锚点，临时回调服务增加 ReadHeaderTimeout。
- 已落盘运行库 WAL 与并发用例、首帧后错峰调度、头像分级释放、Go 子进程堆参数、前台服务交接、模型下载续传、GGUF 层数回退，以及喜鹊账号路由、签到和按请求脱敏。文字模型只在用户发起时加载，未新增任何 UI 控件。
- Android 对照采用 [All-in](https://github.com/xunianooo/All-in/tree/bf50162ac25dcf0ff8197eafc49ccb54e891ac83) 的 CheckinCenter、WorkBuddyCheckin、AccountRoutingPolicy 与会话测试。核对提交后状态未知时防重、开关、重试、账号冷却与成功后会话粘性。国际版登录及签到需另验。
- 中间版三包及 ARM64 构建见 `s1-go-smoke3.log`。Windows 宿主全包预检存在平台相关失败，见 `s1-upstream-probe.jsonl`。使用隔离 Linux 环境继续运行完整 Go 测试，不做桌面适配。上述预检均不作为最终验收。
- 保留 `:voice` 与 `:recognition` 两个进程。Manifest 分别声明系统语音交互和语音识别绑定权限。NexoApp 在两个桥接进程均不预加载本地 ONNX，识别服务还会委托外部识别。合并会让两个系统绑定共享故障和销毁范围，目前没有证据证明可节省两份模型常驻内存。
- `s1b-arch.log` 与 `s1b-modules.log` 预检通过。App 门禁触发喜鹊交叉编译，发现上游 QuotaSpan 在投影时丢失周窗口时长。补丁已从 QuotaWindow 透传内存字段，三包预检与 ARM64 构建见 `s1-go-smoke4.log`。
- 账号池支持 smart 和 pace。前者优先精确的近期重置窗口，后者要求明确的周额度证据。刷新限频 120 秒，首次选择可能使用旧快照。保留显式指定账号、冷却与成功后的会话粘性。国际版签到区分需用户处理和结果未知，逐项重试遵守防重与开关。两种喜鹊进程均默认关闭脱敏，开启后共享独立加密保存的密钥，映射按请求保存在内存。
- 运行库启用 WAL，连接设置 synchronous=NORMAL、busy_timeout=5000、wal_autocheckpoint=1000。无表结构变更。Robolectric 原生 SQLite 验证 PRAGMA、256 条并发写和重开读取。冷启动将 8 项周期调度及 2 项一次性工作错峰。前台服务按 startId 停止，定时长任务等 specialUse 确认后交接，下载由相同 WorkSpec 恢复分片并校验。覆盖中断模拟及两个执行中任务取消后无重放。
- 日志根目录为 `F:\NEXO\_safety\stage2\`。早期 `s1c-app.log` 中 Batch3FeaturesTest 在裸 Application 下未初始化保护名单，已在测试初始化真实 SettingsDataStore，保留鉴权和断言。复核后补测迟到的朗读停止命令及单项取消异常。
- `s1d-arch.log` 通过，64 模块、0 冻结、42 项导出、0 脏依赖边、0 编译暴露、0 源码引用，64 个运行库共 18,415 个类无重复，未加豁免。`s1d-modules.log` 的 9 个受影响模块全量通过 1,210 项、跳过 3 项。`s1d-app.log` 的 App 21 个定向类全部命中，通过 164 项、跳过 7 项。JVM 与 Robolectric 合计通过 1,374 项，跳过 10 项，失败及错误均为 0。跳过明细见 `s1d-counts.log`，包括 3 个文件链接和 7 个 POSIX 子进程用例。`s1d-compile.log` 的 App 三项 Kotlin 编译通过。
- Linux 环境预检 `linux/vmprobe.log` 有宿主工具与运行库差异。切换至 Ubuntu 非 root 测试环境后，`linux/vmfinal1.log` 出现 Go 网关编译进程被终止及一条上游计时用例失败。仅降低构建并发和调整测试环境资源，保留全部包及断言。
- 降低并发后，`linux/vmfinal2.log` 和 `linux/vmfinal2-counts.log` 记录初次全量通过，含子测试 40,878 通过、932 跳过、0 失败。该轮覆盖修改前的账号选择逻辑，仅作中间记录。
- 复核发现同名账号或别名碰撞可能把单签发给多账号，截断的控制请求也可能退化为全签。现有单签调用仅改传稳定 pin，界面布局、文案和交互不变。账号池、签到、开关都优先精确匹配规范 pin，旧名称存在歧义时拒绝操作。控制端拒绝目标缺失、载荷损坏或字段拼错的请求，补充同名账号与畸形请求回归。三包预检见 `s1-go-smoke5.log`。已重新启动完整门禁。
- 最终 Android 工程门禁使用 `s1e-arch.log`、`s1e-modules.log`、`s1e-app.log`、`s1e-counts.log`、`s1e-compile.log`。64 模块、0 冻结、42 项导出、0 脏依赖边、0 编译暴露、0 源码引用，64 个运行库中 18,415 个类无重复。9 模块全量 1,210 通过、3 跳过，App 定向 21 类全部命中，164 通过、7 跳过，共计 1,374 通过、10 跳过、0 失败、0 错误。跳过范围同 s1d。三项 Kotlin 编译均通过，包含 Gradle 增量复用。
- 最终全包日志为 `linux/vmfinal3.log`、`linux/vmfinal3.jsonl`、`linux/vmfinal3-counts.log`。隔离 Ubuntu 非 root 环境使用 Go 1.26.8、CGO_ENABLED=0、nogui 标签，运行 `go test -timeout 30m -json ./...`。138 包通过、24 包无测试，顶层 20,170 通过、696 跳过，含子测试共 40,880 通过、932 跳过、0 失败，其中 TestNexo 63 项通过。Go 与虚拟机测试退出码均为 0。
- `s1e-before.log` 与 `s1e-android.log` 的 15,007 个输入文件指纹一致。三包复核与 Android ARM64 交叉编译通过。独立产物与 Gradle 生成的 libnexo_magpie_exec.so 均有 4 个 PT_LOAD，全部按 64 KiB 对齐且偏移同余，满足 16 KiB。两份 SHA-256 一致，为 `ba8faa026f8bbdb8de8721baa4c69dc47cf864986e729a7eefb4746ec7561092`。
- PHY110 未复测。需测首帧及无界面唤醒期间的耗时和调度、头像分级释放、Go 各进程实际内存、MCP/网关/朗读/执行服务快速启停、后台交接与杀进程重启、Android 15–17 真实 dataSync 超时后续传、手动加载 GGUF 的低内存回退。喜鹊需测国内及国际账号积分、开关、同名账号单签、真实重置窗口与粘性、SSE 和工具参数回填、签名及前缀缓存命中。

## S2　端侧断句、语音流与实时会话（工程门禁通过）

- 本地提交 `eb2b8e815b3476fa0bce900470a8737335076367`。

- 官方 sherpa-onnx 2.0.4 共享库依赖与 SHA-256 校验同步更新。Silero VAD 和 Pipecat Smart Turn v3.2 int8 按需下载，核对长度和散列后原子安装，未打包权重。通过 JNI 复用同一 ONNX Runtime，缺模型、调用失败或无法加载时按可用能力降级。自动断句按语音、噪声和续说情况调整，原设置作为等待上限。保留按住说话和手动确认。
- 系统助手经原有运行服务处理模型备用池、工具与审批，按 runId 和正文增量分句，单一音轨首帧起播。打断关闭队列，迟到正文不复播。通话采集和播放总线一致，缺 AEC 时播放期屏蔽回声，取消识别保留热槽。原生 Gemini Live 和 OpenAI Realtime 只提供显式非 UI 会话入口，不自动发音频，覆盖断线、关闭、背压、打断及资源释放。
- 日志均位于 `F:\NEXO\_safety\stage2\`。初检 `s2a-arch.log` 报新建非托管协程域，改用会话所有者的作用域。复核 `s2b-arch.log` 报助手服务超千行，抽出运行请求构造与计时。未新增豁免。
- `s2c-arch.log` 通过，64 模块、0 冻结、42 导出、0 脏依赖边、0 编译暴露、0 源码引用，64 个运行库 18,453 个类无重复。`s2c-modules.log` 的 2 模块全量通过 236，跳过 1 项依赖 NEXO_SPEECH_TEST_ARCHIVE 的外部中文 TTS 包测试。`s2c-app.log` 的 App 14 个定向类均命中，220 通过。`s2c-counts.log` 合计 JVM 和 Robolectric 456 通过、1 跳过、0 失败、0 错误。`s2c-compile.log` 的 App 三项 Kotlin 编译通过。
- `s2c-native.log` 的 ARM64 JNI 构建与 AAR 散列校验通过。`s2-shared-elf.log`、`s2c-jni-elf.log` 中 AAR 的 4 个 arm64-v8a 库及 libnexo_smart_turn.so 全部 PT_LOAD 满足 16 KiB 对齐。宿主 `s2-numeric2.log` 对照 5 组合成音频，特征最大误差 9.54e-7，真实 int8 模型预测与参考输入一致。为核查模型在宿主 Python 用户环境安装了 onnx。以上不代表手机运行时性能。
- PHY110 待测首次下载/取消、离线与损坏回退、JNI 动态加载、中文长短停顿及续说、冷/热首音延迟、扬声器和蓝牙 AEC、打断与后台抢占、取消后热复用及内存回收、两家实时服务真实握手/音频/断线。未打包、安装或使用真实云端凭据。

## S3　手机操控与虚拟屏（工程门禁通过）

- 旧快照发生变化时，扩大活树校验范围并按包、窗口、语义、位置和唯一性校验点击。仅可确认安全的展开操作在 250 ms 后仍完全无变化且所有条件复验通过时补一次手势。未知动作、切换、支付和发送不盲点。嵌套滚动优先内层，边界和方向不符可回退父容器。截图坐标需真实观察，空树自动截图。Android 17 蓝牙大小写沿用已有兼容实现。
- 复用现有 ML Kit 中文包，内存识别、坐标框与可选 SoM，外部 OCR 留在已有授权与消费校验之后。App 检查读取主 manifest 的 VIEW scheme，PackageManager 复核导出与权限，未扫描 split。手机宏按会话持久化节点特征散列，限可唯一确认的 tap_element，逐步重走观察、授权和预算。普通用户聊天可用 /phone-macro 名称 或 回放手机宏 名称。命中不调模型，仅定位失败转模型，挂起恢复不重放。
- 虚拟屏动作附 OCR、精简树和图像，按可用项返回。遇登录、验证码、支付或连续卡点暂停，保留手动接管和交回。释放要求平台销毁内容标志。复用限状态，CLI 只取绑定 Run 的就绪、接管与输入标志，已鉴权 MCP 仅公开功能开关，不外发屏幕内容。
- 日志位于 F:\NEXO\_safety\stage2\。s3a-modules.log 发现目录快照尚未包含新增工具，已补全顺序断言。s3b-app.log 捕获接管后展开重复暂停，已按租约去重并补回调竞态测试。
- s3c-arch.log 通过，64 模块、0 冻结、42 导出、0 脏边、0 编译暴露、0 源码引用，64 库 18,492 类无重复。s3c-modules.log 8 模块全量 1,053 通过。s3c-app.log 定向 36 类全部命中，327 通过。s3c-counts.log 合计 JVM 和 Robolectric 1,380 通过、0 跳过、0 失败、0 错误。s3c-compile.log 三项 Kotlin 编译通过。
- PHY110 待测动态列表、空点补点、嵌套滚动和截图缩放，离线中文识别/遮挡/空树和 SoM，已安装国产 App 直达，真实宏 0 Token 与失配回退、审批和中断，后台虚拟屏回执、接管交回与销毁不迁主屏，CLI/MCP 实际进程状态可见性。未实测设备或真实外发。

## 后续里程碑

S4 CLI 与工具管线、S5 记忆与知识库、S6 协同与业务收口待完成。

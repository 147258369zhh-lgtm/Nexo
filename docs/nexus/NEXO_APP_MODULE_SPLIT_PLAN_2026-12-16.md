# Nexo `:app` 模块分阶段拆分计划

更新时间为 2026-12-17。计划以当前 `F:\NEXO\NEXO_WORK_20261125` 工作树为基线。

## 从第 61 批之后按业务交付

以下是当前执行路线。后面的 1 至 61 批及原阶段规划作为历史和风险记录保留。以用户可完成的操作和外部调用方为验收单位。一个领域可以复用多个现有模块，内部优先用包和可见性分隔。后续仅在独立复用、独立更新、构建瓶颈或进程隔离有实际需要时细分。公共能力由实际使用方推动，保留审批与进程边界。

| 优先顺序 | 领域与交付流程 | 依赖、宿主职责和验收重点 |
| --- | --- | --- |
| 项目验收通过 | 运行统计与诊断，采集到详情、费用、图表与导出 | 见下文。模型、会话、会议和账户提供输入，统计不反向调用它们的仓储 |
| 项目验收通过 | 浏览器，打开页面、标签切换、返回与恢复 | 核对现有 agent-browser 与 agent-android 的会话复用，隔离 WebView 与 Activity 生命周期，验证导航、销毁和恢复 |
| 项目验收通过 | 自动化与协作，任务触发、会议、作业与恢复 | 使用 Agent 执行契约和自动化存储，验证幂等、租约、取消、审批及重启恢复。与浏览器按真实宿主依赖排序 |
| 所列流程项目验收通过，RUN-001 已复核 | 会话、Agent 核心、模型 | 分别验证消息与分支恢复、工作流与审批、路由与本地引擎生命周期。使用已有 application-api、agent-run、agent-model、core-store、ui-chat，宿主装配运行时 |
| 项目验收通过 | 记忆与知识库、语音 | 验证检索与引用、录音和播放中断，复用模型端口。原生引擎与麦克风生命周期留给宿主 |
| 所列流程项目验收通过 | 终端与工作区、扩展、设备能力、远程协作 | 各自验证文件操作和取消、插件生命周期、系统能力授权、对端隔离与恢复。共享现有权限与审批规则，保留进程边界 |
| 所列流程项目验收通过 | 设置、数据管理 | 设置由所属领域提供读写入口，核对默认值和升级。备份按现有数据库和文件格式验证导出、恢复、回滚与兼容性 |
| 项目验收通过 | 笔记、角色库 | core-store 管理笔记、附件、角色与绑定，app 装配跨会话、会议及记忆接口 |

### 每个领域的工作与停止条件

- 按用户操作、数据流、资源生命周期及外部调用方界定交付和验收。读实现与直接调用链，复用基线，补关键回归。同步核查边界、错误、并发与取消、资源释放、持久化、性能和遗留重复。区分原有缺陷与迁移回归，行为明确的缺陷本轮修复。
- 核实实际解析依赖、引入或改过的开源代码和原生库，核对上游稳定版、维护与变更、本地补丁、许可、兼容和消费者。共享项一次评估。浏览器关注 WebKit，自动化关注 WorkManager 周期调度。仅在收益明确、可验证兼容且可回退时升级。
- 比较保留、局部优化、算法替换与局部重写。性能先测，复杂问题只替换必要单元，以相同输入核对正确性、开销和回退。保持产品规则、外观与操作、身份、升级数据和权限边界。未决定的产品、界面和兼容取舍按[决策清单](NEXO_REFACTOR_PRODUCT_DECISIONS.md)记录场景、影响、位置、证据、方案、建议、验收与状态。需要授权的变更单独确认。
- 迁移、修复、升级与替换分步验证，沿用架构门禁、构建、回归与渲染检查。记录交付能力、问题修复、依赖取舍、实测收益、未验证和待决事项。验收通过且范围内已确认缺陷处理完、无阻断回归就转入下一领域。无明确收益的优化和偏好只简记。

### 运行统计交付标准

1. 运行和辅助模型调用产生快照，经 RunMetricsIngest、写入队列和 Room 事务持久化。RunMetricsQueries 提供总览、详情、请求、会话与会议分组和候选可靠性，RunMetricsPrices 提供价格。先独立验证一次写入、重复检查点、详情、历史费用和诊断文档，再覆盖总览、筛选、图表、清空、价格管理与导出。
2. 复用 `:run-metrics` 的读模型、聚合、计费和文档，`:metrics-store` 负责 Room 查询与写入，`:ui-metrics` 和 `:ui-foundation` 负责展示。app 提供数据库生命周期、Android 存储、SAF、外部账户和运行状态的适配及导航。页面只接收必要状态和操作。检查会话洞察、能力调用、Provider 健康、Agent 辅助调用、备份等待写入等复用点。
3. 保持价格快照、未知用量、每日汇总、详情请求独立查询、本地推理样本、汇率与清理边界。禁止新增架构豁免。生产模块独立单测、受影响模块全测、checkNexoArchitecture、:app:compileDebugKotlin、app 集成回归和 schema 对照通过后才进入下一领域。迁移界面前后用同一数据、主题和操作对照渲染，记录未覆盖的环境。
4. 本轮改动前快照位于 `F:\NEXO\_safety\metrics-domain-20261217-20261216163626`，含工作树差异、未跟踪文件和相关源码。第 19 批工作流遗留风险见下文 RUN-001 迁移前后对照。

### 运行统计交付记录 · 2026-12-17

按第 61 批后的业务路线完成首轮项目验收。已有模块足以承载本轮迁移，没有新建 Gradle 模块。两项已确认缺陷的原始失败和回归位置见[产品决策清单](NEXO_REFACTOR_PRODUCT_DECISIONS.md)。

| 可独立验证的流程 | 实现归属和调用关系 |
| --- | --- |
| 采集、写入与恢复 | Agent 事件和本地引擎在宿主适配。运行快照走 RunMetricsIngest，标题、归档、探测和基准调用用 `:run-metrics` 的 utilityMetricsSnapshot。宿主队列合并检查点，备份前等待写入。`:metrics-store` 的 DAO 事务处理修订号、完成态、每日累计、清理和中断恢复 |
| 读取与导出 | RoomRunMetricsQueries 实现 RunMetricsQueries，涵盖总览、会话、会议、请求时延、模型可靠性与详情。详情保留独立请求流。`writeDiagnostics` 读取事务快照、匹配本地样本并交给 RunMetricsDocument。app 保留 SAF、暂存文件、超时、取消和清理 |
| 价格和费用 | AgentTokenPriceStore 直接实现 RunMetricsPrices。自定义分时规则、辅助调用计费、冻结汇率估算、成本排名和缓存节省进入 `:run-metrics`。预算累计、价格列表与费用图表各自投影。MetricAccounts 和 MetricPricingHost 在 app 绑定外部账户与价格源，统计总览和价格页不再获取完整 ProviderSetting |
| 筛选与展示 | `:ui-metrics` 承载筛选与分组、活动热力图、趋势、速度曲线和对应单测。会话洞察复用相同入口。宿主继续提供既有主题卡片、按钮、页面外框、弹窗、资源和导航，复用 `:ui-foundation`。实时状态保留 LocalModelRuntimeStateHost。总览、详情、价格等页面的 Compose 编排仍在 app，未把整套共享控件另搬一遍 |
| MET-001、MET-002 | 旧查询三组回归均先失败。修复后按当前运行范围及请求身份在 SQLite 汇总，分组查询不截断，每组至多取四条明细，页面只接收最近四条和全范围统计。测试覆盖 999/1000/1001、1101 个 ID、50000 条保留上限、跨日与未知时间、标识不一致、同名、重置和实时状态 |

**验收证据**

- 四个模块 `testDebugUnitTest` 通过，run-metrics 23、metrics-store 13、ui-metrics 22、ui-foundation 14。app 定向 22 组 120 项通过，合计 192 项，无失败、错误或跳过。覆盖原生 SQLite、运行事件与队列、重复提交、预算和冻结费用、导出取消和失败、迁移、来源与账户、模型、备份展示。未跑全仓测试。
- `checkNexoArchitecture`、`:app:compileDebugKotlin` 通过。与工作树快照逐字节对照 22 份 Room schema 一致，未增加门禁例外。保留第 19 批工作流遗留风险，WorkflowRunPolicyTest 与 PlanGoalAutoEscalationAuditTest 本轮未复测。
- Robolectric API 36 原生绘图，390dp 中文明暗主题。分布和热力图默认与选中、硬件汇总和四条明细、趋势与速度图总量和仅输出状态共 10 份 PNG 与旧源码渲染逐字节一致。验证热力图选中与取消、切换仅输出和次数、无历史时的实时状态。旧趋势组件从快照临时放进测试包对照，结束后已移除。对照图、原始失败 XML、依赖树在上文快照目录。ADB 未连接设备，未验证实体手机、全页滑动导航、真实推理引擎、线上账户和系统文件选择器。
- 核对 debugRuntimeClasspath、上游版本与变更记录、五项发布 POM。未引入第三方源码、本地依赖补丁或生产原生库，新增 Room 编译器与 Robolectric 仅用于模块测试。下列依赖均为 Apache-2.0，沿用现有版本。共享组件升级的影响超出统计页面。
  - [Room 2.8.5](https://developer.android.com/jetpack/androidx/releases/room#2.8.5) 与 [协程 1.11.0](https://github.com/Kotlin/kotlinx.coroutines/releases/tag/1.11.0) 已与稳定发布一致。[Miuix 0.9.4](https://repo.maven.apache.org/maven2/top/yukonga/miuix/kmp/miuix-ui-android/maven-metadata.xml) 为已核实稳定版，后续 [0.9.5 候选版](https://github.com/compose-miuix-ui/miuix/releases) 尚在调整导航栏和布局。
  - app 使用 Compose Runtime 1.12.0 和 Lifecycle 2.11.0。[Runtime 1.13.1](https://developer.android.com/jetpack/androidx/releases/compose-runtime#1.13.1) 修复重组追踪竞争，[Lifecycle 2.11.1](https://developer.android.com/jetpack/androidx/releases/lifecycle#2.11.1) 修复 currentStateFlow 实例复用。均无证据能改善此次查询缺陷。未测得费用图表分组算法的收益，保留原时间段遍历和计算顺序，不宣称提速。

### 浏览器项目验收通过

- 2026-12-17。打开地址、切换标签与宿主重挂载沿用 BrowserSessionRegistry 和 BrowserTabManager。地址解析、搜索与偏好、书签编辑、访问记录、建议、图标缓存和相应测试归入 `:agent-browser`。app 保留启动 Intent、Activity、WebView 容器、主题控件、二维码和系统授权、知识库及会话导航。移除页面静态图标回调，按已挂载会话接收图标。保持原配置键、文件结构、120/200 上限及换机只恢复书签的规则。
- 先在原实现复现 4 项失败。旧窗口晚销毁会移除新下载监听，改为按注册身份释放。窗口交接、换标签、解绑时清除长按与查找监听。书签写入失败和文件损坏曾被当作成功，现由 IO 事务串行读改写，原子替换后才发布状态，手动操作沿用已有失败提示，自动访问遇到坏文件保留原件。切换网页深色不再触发历史写入。
- 迁移前 63 + 29 项通过。迁移后 `:agent-browser:testDebugUnitTest` 79 项、app 5 组 25 项通过，含窗口交接、访问与搜索、并发保存和 5 项换机回归。`checkNexoArchitecture`、`:app:compileDebugKotlin` 通过，22 份 schema 不变。Robolectric API 36 中文 390dp 明暗启动页与网页深色开关共 4 张 PNG 前后逐字节一致，验证点击书签、最近页面、历史入口和开关。证据在 `F:\NEXO\_safety\browser-domain-20261217-0212`。ADB 无设备，未做实体机系统返回、外部页面、真实下载及授权弹窗验证。
- 核对发布 POM、解析树和上游记录，均为 Apache-2.0，无新增第三方源码、补丁和原生库。浏览器直接使用系统 WebView，[AndroidX WebKit](https://developer.android.com/jetpack/androidx/releases/webkit#1.18.0) 已到 1.18.0，1.14.0 的直接调用在插件、网络及登录，保留。图标复用现有 OkHttp 5.5.0，[5.5.1](https://github.com/square/okhttp/blob/master/CHANGELOG.md) 涉及无 Play 服务设备的证书信任变化，跨网络消费者和设备兼容尚未验证，未单独修改浏览器依赖。无性能提速声明。保留第 19 批风险。

### 自动化与协作领域核心项目验收通过

- 2026-12-17。任务、会议和作业共用自动化数据库，复用既有 kernel-api 和 agent-memory 契约。为独立运行 Room 事务和调度测试新增 `:agent-automation`，纳入现有模块依赖检查、禁止反向依赖 UI 的检查和平台测试任务。原包名不变。定义与计划查询从运行租约 DAO 分离，无新增门禁豁免。
- 领域承担提醒和任务创建、保存、编辑、暂停、依赖环与组合来源判断、计划计算、领取和恢复、工作流检查点与确定性条件、会议参与者路由与并行调度、输出预算、作业树、租约心跳与取消。app 提供 Room 实例、系统事件入口、Worker、系统唤醒、审批与实际工具执行、运行回执、跨域会议和设备适配。数据库迁移和跨宿主集成回归保留在 app。未改变原审批、并发上限、事件键及进程。
- 基线 app 363 项、ui-automation 2 项通过。独立测试用原生 SQLite 打开、关闭再重开 Room，验证重复提醒、两次并发唤醒只入队一次、过期租约回收、拒绝旧持有者提交、完成和取消不重放。最终 `:agent-automation` 73 项、`:ui-automation` 2 项、app 56 组 340 项通过。覆盖会议恢复、级联取消、工作流及提醒。架构门禁、app 编译通过，22 份 schema 未变。第 19 批风险仍保留。
- 会议模板匹配以本机与不同对端、空或有效模型对照原判定，明暗两组模板行在 Robolectric API 36 渲染一致且可点击。仅对照该控件，未做整页弹窗、真机重启、OS 闹钟、外部对端或后台长稳验证。快照与证据位于 `F:\NEXO\_safety\automation-domain-20261217-0241`。
- 核实 WorkManager 2.10.1 发布 POM 和解析树，Apache-2.0，未引入第三方源码、原生库或本地补丁。[2.11.2 至 2.12.0](https://developer.android.com/jetpack/androidx/releases/work#2.11.2) 包含周期任务未捕获异常后丢失调度的修复。AgentTaskWorker 对执行异常返回 retry，ProactiveDigestWorker 对普通失败有有界重试，取消继续上抛。另有备份、归档、维护等共享消费者，未验证全体设备调度兼容，保留现版本。未调整调度算法，未宣称性能收益。

### 会话持久化与分支项目验收通过

- 2026-12-17。复用 `:core-store`，在既有 Room 事务内完成局部消息后缀写入、分支来源恢复、分支配置写入、来源摘录、结构图收集和序列化、流式正文检索、文件夹和归档读写。app 适配聊天状态、角色扮演、模型编解码、跨库与语义分类、SAF 文件目标和生命周期。没有调整显示、排序或导出字段。
- 基线 426 项。迁移后 core-store 24、ui-chat 43、app 43 组 361 项通过。新增 Room 回归覆盖未加载的历史、保留与删除消息来源、缺失父分支、摘录上限、跨缓冲区搜索、指定归档范围与空条件。架构门禁、app 编译通过，22 份 schema 逐字节一致。无页面改动，未做真机文件选择与长时间后台测试。证据在 `F:\NEXO\_safety\conversation-domain-20261217-0318`。
- 沿用项目共享的 kotlinx.serialization JSON 1.11.0（Apache-2.0）。Maven Central 已发布 1.13.0，现有持久化协议兼容性优先，未见当前流程需要升级的依据。无新增上游源码、原生库或补丁。

### Agent 核心初次迁移及第 19 批历史风险

- 2026-12-17。目标、计划、进度证据和笔记文档的持久化编解码移入 `:agent-run`。直接使用已有的计划解析、需求和恢复实现，移除三处空转发。app 保留状态文件、审批和运行时装配。新增旧目标、预算、计划进度恢复与笔记往返测试。未修改 UI、依赖或原生库。
- `:agent-run:testDebugUnitTest` 99 项通过，架构门禁与 app 编译通过，22 份 schema 未变。第 19 批风险复测仍在。app 八组 58 项中 21 项失败，包括 WorkflowRunPolicyTest 10、PlanGoalAutoEscalationAuditTest 3、GoalPlanNotepadStoreTest 6、WorkflowAutoEscalationTest 1、WorkflowToolExecutorTest 1。隔离旧版与本次源码逐项对照失败一致，详见[决策清单 RUN-001](NEXO_REFACTOR_PRODUCT_DECISIONS.md)。暂停有歧义的行为改动，独立领域继续。

### 模型请求生命周期项目验收通过

- 2026-12-17。复用 `:agent-model` 已有的选择、重试和有序回退能力。GGUF、LiteRT、MNN 和嵌入请求登记、并发去重、结束、重启恢复与 GGUF 共享内存编解码迁入模块。app 保留本地服务、Binder 装配和原生引擎调用。
- 旧实现注入写盘失败后 4 项回归均失败。现在先持久化候选记录，再发布内存状态，保护旧记录免于误淘汰，失败可重试，完成状态和批量未知状态不会提前生效。日志名与格式、提示词不落盘约束和进程未变。未改原生实现、依赖版本或本地补丁，未做性能优化。
- 基线模块 213、app 146 项通过。定向 19 项通过，最终 `:agent-model` 232 项、app 27 组 217 项通过，含路由、候选模型、供应商映射和故障恢复。架构与 app 编译通过，22 份 schema 未变。无 UI 改动，未覆盖真机推理、实际进程死亡与硬件压力。证据在 `F:\NEXO\_safety\model-domain-20261217-0358`。当时 RUN-001 待决，后续结论见下文。

### 记忆与知识库项目验收通过

- 2026-12-17。复用 core-store 处理知识文档、分块、索引、搜索和微表事务。app 负责网页转换、数据库、现有分词和嵌入提供方装配，记忆策略继续归 agent-memory。未改存储格式、界面和共享依赖。
- 原实现取消嵌入时仍写入文档或返回关键词结果，先复现 2 项失败，再区分取消与一般异常。普通故障仍回退到词法检索。原生 SQLite 测试覆盖同 ID 替换、索引清理和微表局部编辑。
- 基线 156 项。最终 agent-memory 34、core-store 25、app 100 项通过，含换机回归。架构、编译通过，22 份 schema 未变。未做真实模型推理和外部网页转换验证。证据在 `F:\NEXO\_safety\memory-domain-20261217-0409`。

### 语音项目验收通过

- 2026-12-17。录音分帧与限长、PCM 电平和波形、WAV 封装、静音端点和累计转写去重归入 agent-voice。笔记和各语音调用方共用编码，错误类型由模块持有，宿主内部沿用类型别名。AudioRecord、AudioTrack、焦点与服务继续由 app 管理。
- 旧会话同步中断抛错会遗留新会话占用。先复现 1 项失败，再让接管回调进入原有异常清理，定向 8 项通过。基线 175 项。最终模块 19 项通过，app 388 项通过、2 项因条件跳过（Android 着色器编译、官方中文 TTS 包）。架构、app 编译、verifySherpaRuntime 通过，22 份 schema 未变。未改界面，未验真机麦克风、音频路由和原生推理。
- 保留 Apache 2.0 的 MediaPipe tasks-audio 1.2.2 和未修改的官方 Sherpa 2.0.1。上游 1.4.0 的可选转写语言与 2.0.4 的 Supertonic 取消修复均未解决本次宿主占用问题，当前播报适配 VITS、Kokoro、Matcha。无可验证的换库收益。证据在 F:\NEXO\_safety\voice-domain-20261217-0423。

### 终端与工作区项目验收通过

- 2026-12-17。文件后端同时被工作区和文件工具复用，终端解析被控制台与 ANSI 展示复用。新增 agent-workspace，按 files 与 terminal 隔离，仅依赖 application-api 和平台标准库，接入原有纯业务模块门禁和测试集合。迁入本地文件操作、目录与正文检索、ZIP 导出、显示缓冲、按键和字符宽度。app 提供动态读写限制、Android 文件选择、其他后端和进程生命周期。无原生库和三方依赖变更。
- 修复取消后导出仍访问源目录、最后空页取消仍返回搜索成功。原版先红两项，修复后 35 项文件回归通过。基线通过 82 项、跳过 11 项。最终模块 71、ui-terminal 3、app 41 项通过。Windows 上缺少 POSIX 条件的 24 项跳过。架构、编译、22 份 schema 对照通过。证据在 F:\NEXO\_safety\workspace-domain-20261217-0434。
- 前后控制台同一 Compose 挂载、尺寸、按键栏、输入法与组合键用例通过，迁移后额外强制重跑。界面仅调整导入与可空摘要局部读取，未验工作区全页像素、实际设备和外部存储提供方。

### 扩展项目验收通过

- 2026-12-17。安装候选复制、归档展开、快照原子替换和回滚排序保留迁入 plugin-runtime，补齐该模块平台依赖门禁和独立测试。宿主保留 SAF、安装校验、注册表、权限与进程装配。未修改 QuickJS、JNI、第三方源码或运行依赖。现有 QuickJS 2026-06-04 与官方分发页一致，保留 MIT 许可与原有宿主适配。
- 迁移前 3 项文件选择测试因漏响应宿主确认超时。测试现在先核对请求归属和操作再模拟用户点击，原撤销、单次使用和操作绑定断言全保留。快照保留策略曾误删同目录无关文件，新增回归先红，改用与回滚列表一致的 ZIP 范围和顺序。16 项定向回归通过。
- plugin-runtime 3、ui-plugins 5、app 33 项通过，符号链接条件跳过 1 项。架构、编译和 22 份 schema 对照通过。未改界面，未验真机插件进程或系统文件选择器。证据在 F:\NEXO\_safety\extensions-domain-20261217-0451。

### 设备能力项目验收通过

- 2026-12-17。按需读取最近位置、时间及坐标输出、手电筒和状态读回判定归入 agent-android。沿用应用进程的灯光连接，位置不增加监听。系统权限、调用审批、交互和进程不变，使用已有系统 API 和测试依赖。
- 基线 82 项。无效精度导致取整异常、越界坐标进入结果两项回归先红。现在保留时间，无效坐标沿用 unavailable，异常精度按缺失处理。修复后原位置 5 项、迁移后 6 项定向通过，含前后台授权、关闭定位及撤销。
- agent-android 69 项和 app 16 项通过，架构与 app 编译通过，22 份 schema 一致。未做真机定位、相机竞争和实际开关灯验证。证据在 F:\NEXO\_safety\device-domain-20261217-0504。

### 远程协作项目验收通过

- 2026-12-17。A2A 任务、事件、回执、对端与续接事务、协议编解码及结果提取归入 core-store。app 装配数据库进程策略与迁移、网络和服务。沿用 Room 和序列化依赖，未改协议、审批或进程。
- 旧查询允许迟到的取消错误覆盖已完成回执，原生 SQLite 测试复现后将写入限制到与发起取消相同的活跃状态。测试同时覆盖仍在等待的取消、同名任务跨对端隔离、重复事件、并发编辑与关闭后重开。
- 基线 83 项，定向 8 项通过，最终模块 33、app 53 项通过。架构、编译与 22 份 schema 对照通过。A2A 数据库原本关闭导出，另跑原有迁移回归。未做真实跨设备联调，未改 UI。证据在 F:\NEXO\_safety\remote-domain-20261217-0511。

### 设置项目验收通过

- 2026-12-17。运行限制默认值、归一化、持久化与同步迁入 core-store，应用语言由 agent-android 适配系统。app 集成测试改用实际保存读回，删除仅测试使用的内存改写入口，保持偏好文件名、键与应用初始化流程。
- 并发编辑标签上限和读取上限曾丢失一次修改，旧版实测失败。设置更新和同步注册与初始化共用锁，定向通过后复核读回、重新初始化和系统语言选择。未更换共享依赖或修改界面。
- 基线 123，最终 core-store 36、agent-android 70、app 19 项通过，架构、编译与 22 份 schema 对照通过。未验真机语言切换、极低存储条件和跨进程同步。证据在 F:\NEXO\_safety\settings-domain-20261217-0520。

### 数据管理项目验收通过

- 2026-12-17。手动换机和定时备份复用新模块 backup-store，依赖 kernel-api、既有 AndroidX SQLite 2.6.2、协程与序列化。迁入导出准备与发布、恢复前稳定副本校验、文件树、加密流、逻辑 SQL 快照、恢复锁与选项。保留原有包、密文、偏好、文件和数据库格式。宿主保留各库与内容提供方装配。纳入依赖、平台、全量基线门禁，未新增豁免。
- 两项取消回归先红，取消发生在首次复制进度时原文件被截断，摘要回调取消后仍进入消费。现在打开文档前和恢复入口前重查取消。已开始写入后第三方 SAF 仍不保证原子替换。定向 10 项通过。
- 基线 133 项通过、3 项跳过。最终 backup-store 15、core-store 36、app 84 项通过，Windows 符号链接条件跳过 3 项。架构、编译、22 份 schema 对照通过。未做真实设备换机或远程文档提供方验证。证据在 F:\NEXO\_safety\data-domain-20261217-0529。

### Agent 核心的状态存储复核

- 2026-12-17。工作流文件读取、提交、范围检查和更新通知迁入 agent-run。删除会话后原订阅不再刷新，旧版超时，修复后同范围收到清空状态、其他范围不受影响。定向测试还覆盖写入中断保留旧数据、临时文件清理、重启恢复和损坏文件拒绝执行。保留审批、指纹和版本格式。
- agent-run 102 项通过，架构和编译通过，22 份 schema 未变。app 9 组 59 项中 38 项通过，21 项与 RUN-001 基线同名、同异常类型。未将该域标为整体验收。证据在 F:\NEXO\_safety\workflow-state-domain-20261217-0543。

### 会话自动归档补充验收

- 2026-12-17。手动语义扫描与后台空闲、短会话和语义归档共用 core-store 的扫描器。分类语义、设置与建议、归档写入、事件及测试同域，保留原包名。app 装配同库 DAO、运行状态与模型，WorkManager 保留既有调度。没增加模块依赖，沿用已核实的 Room、JSON、协程与 WorkManager，没有原生或 UI 变更。
- 手动扫描原来把无法获取运行状态当作全部空闲，现沿用后台失败处理。原实现分类期间收到消息、启用保护、关闭模式仍会归档，开启保护后还可能重新发布建议。4 项原生 SQLite 回归先失败。现分类在事务外，写入时复查会话、置顶、消息、活动、保护及设置，运行状态在执行前重新取样。取消向上传播。跨进程运行快照和偏好设置与 Room 不能组成单个原子事务。
- 基线 core-store 36、agent-model 232、app 7 项通过。定向 32 项通过，补上取消、重复扫描及后台事件后模块全测 54 和 229 项、app 6 组 23 项均通过。架构、应用编译通过，22 份 schema 未变。未做真实模型、WorkManager 跨进程与真机检查。证据在 `F:\NEXO\_safety\archive-domain-20261217-0615`。

### 本地模型异常退出和重启补充验收

- 2026-12-17。agent-model 取得加载、首次推理、热启动、宿主断开、退出记录核对、冷却、回退与手动重置的完整流程。复用 application-api 的真实模型契约，app 仅为此流程提供版本号及共享实例，继续管理原生引擎和进程。单测可独立注入时钟，不再改全局时间。
- 损坏的断连行或缺失时间戳原会导致恢复抛 JSONException。新增两项先失败，现逐条校验，保留相邻有效证据，重复回调不重复计数。旧日志格式、CPU 回退与 24 小时策略不变。未添加依赖，未改原生库、界面或应用身份。
- 基线模块 229、app 89 项。修复后恢复 15 项通过，迁移后定向 42 项通过。最终模块全测 249、app 17 组 71 项通过，架构及编译通过，22 份 schema 未变。Robolectric 模拟退出记录，未在物理设备上触发原生崩溃。证据在 `F:\NEXO\_safety\native-recovery-domain-20261217-0637`。

### 本地语音生命周期补充验收

- 2026-12-17。agent-voice 接管语音模型状态、并发操作与停止、内存压力释放顺序、音频计量、崩溃恢复和重试判断。首次迁移被架构门禁拦截后，Android 退出记录、偏好、系统时钟及内存等级适配留在 app，沿用原门禁和版本号。只增加已有 JSON 测试依赖，原生库及应用界面未变。
- 坏记录原来使整组失败记录丢失，GPU 应回退 CPU 却仍选 GPU。恢复写盘失败原来仍删除唯一的启动记录。两项先复现再修复，保留有效邻项和待恢复原件。验证旧格式、进程重启、取消、旧任务释放、识别、播报、声纹和唤醒隔离。
- 基线 19 和 347 项中 2 项跳过。最终 agent-voice 29 项通过，app 339 项通过、2 项受着色器和模型包条件限制。架构、app 编译和 verifySherpaRuntime 通过，22 份 schema 未变。退出历史为模拟验证，未跑实际设备推理。证据在 `F:\NEXO\_safety\voice-recovery-domain-20261217-0643`。

### 笔记与附件项目验收通过

- 2026-12-17。复用 core-store 管理笔记迁移、目录、正文冲突、历史版本、回收站、附件引用、录音恢复及整理结果。app 保留实际数据库装配、备份互斥、会议来源判断、WAV 编码与调度。提醒解析和约束保持原规则。两个模块共享 Windows 上模拟 Android 原子替换的测试源码，仅进入本地测试。未加生产依赖，未改界面和原生库。
- 自动整理回写前若另一写入者已经保存，原逻辑会用旧正文覆盖新内容。用同库写入复现，在提交事务中重新核对笔记和编辑状态后旧结果被丢弃。原仓储 22 项复测通过。迁移后领域定向 26 项通过。
- 应用集成暴露笔记 JVM 文件类同名导致 10 项失败。核查同一 debug 构建还发现统计数据库及本地推理参数有相同风险。宿主数据库别名文件单独命名，推理参数直接使用已有模块扩展，移除旧的重复转发。重新核对 27 个模块共 16,856 个类，无重复。最终 core-store 80、agent-model 249、metrics-store 13、app 14 组 75 项均通过，架构、编译通过，22 份 schema 未变。未做真机录音或系统中断验收。证据在 `F:\NEXO\_safety\notebook-domain-20261217-0658`。

- 新增 checkNexoRuntimeClasses 并接入 checkNexoBaseline，校验全部子项目的 debug 运行时类。正常构建通过。在仓库外注入含 NotebookDatabaseHostKt 的额外 jar 后，检查明确拒绝重复类并报告两个文件路径，见 guard-negative.txt。原架构检查保持独立。

### 角色库项目验收通过

- `:core-store` 负责角色创建、编辑、卡片导入导出、世界书、头像、绑定与删除。app 装配数据库和记忆清理，保留跨会话故事查询。包名与卡片、偏好和备份格式保持不变，沿用现有依赖。
- 首次加载并发回归原先产生 12 个默认角色。现在事务内复核标记与库是否为空，仅创建一次。覆盖删除后不复活、无效头像、编辑导出与绑定快照、备份和提示词导入。
- 角色定向 23 项通过，完整 core-store 103 项和 app 9 组 81 项通过。架构、重复类、app 编译通过，22 份 schema 未变。无 UI 改动，未测真机。证据在 `F:\NEXO\_safety\character-domain-20261217-0727`。

### Agent 核心工作流项目验收通过

- 2026-12-17。用户确认按现行产品规则验收。按测试名核对第 19 批的 21 项失败，保留原始对照与[逐项处理记录](NEXO_REFACTOR_PRODUCT_DECISIONS.md#run-001计划审阅暂停和完成证据的验收口径)。修正审阅、自动升级、继续提示和暂停的旧测试前提，实测本地批准、拒绝和审批收件箱接管。
- `:agent-run` 负责清单替换与进度、依赖顺序、版本冲突、恢复和回执匹配。app 保留运行装配、审批、持久化提交和消息接入。修复旧回执串入新目标、重试复用、缺证写入、过时提交及迟到回复覆盖已暂停或已被接管目标。正常文字目标仍可收尾。
- 工作流定向 28 项通过。完整 agent-run、agent-approval、application-api 与 app 12 组回归共 242 项通过，架构、重复类、编译与 22 份 schema 对照通过。沿用平台及既有依赖，无第三方源码、原生库、UI 和数据格式变更。未验真机。证据在 `F:\NEXO\_safety\workflow-rules-domain-20261217-0745`。

### 本轮业务地图跨域复验通过

- 2026-12-17。26 个非 app 模块 293 个测试类，1,138 项通过、3 项跳过。app 集成回归 255 个测试类，1,866 项通过、27 项跳过。合计 **3,004 项通过，30 项跳过，0 项失败**。非 app 模块含 Gradle 已验证缓存。app 分五组核对实际类名，最后一次目标归属修复后再跑受影响的 12 组，以同名类的最新结果替换汇总，未重复计算。
- `checkNexoArchitecture`、`checkNexoRuntimeClasses`、`:app:compileDebugKotlin`、`:app:verifySherpaRuntime` 通过，22 份 Room schema 对照未变。证据在 `F:\NEXO\_safety\workflow-rules-domain-20261217-0745` 的 all.txt、passed、batch-0 至 4、int-0 至 4、final-gate.txt、final-app 和 summary.json。
- 覆盖本轮地图列出的交付流程，另含笔记和角色库。宿主仍有跨领域编排、页面及平台集成代码。本轮没有执行全量 app 测试。ADB 未连接设备，真机进程、系统授权、实际外部服务和长时间运行未验。界面对照仅覆盖统计、浏览器和会议模板记录中的场景。未发布、未做 Git 写操作。

#### 前两次复验记录

- 2026-12-17 补充复验。笔记、会话归档、本地模型与语音恢复迁移后，26 个非 app 模块 1,111 项通过、3 项跳过，含 Gradle 缓存。237 个 app 集成测试类分五组逐名核对，1,746 项通过、27 项跳过。原名单中迁出的 7 类均在领域模块 XML 中找到。合计 2,857 项通过、30 项跳过。架构、重复类、应用编译、Sherpa 校验均通过，22 份 schema 未变。RUN-001 保留独立基线，未计入本次结果。本轮未运行全部 app 测试。证据在 `F:\NEXO\_safety\integrated-domain-20261217-0719`。

- 2026-12-17。当前工作树一次运行 26 个非 app 模块的 debug 单测、checkNexoArchitecture 与 :app:compileDebugKotlin。测试 XML 计 1,040 项通过、3 项跳过，含 Gradle 已验证缓存。另选 232 个 app 集成测试类分四组复验，1,749 项通过、27 项跳过。首次混跑发现插件文件选择测试隐式依赖手动审批模式，已显式初始化、检验每次确认请求并恢复原模式，同一组 58 类复跑通过。未改生产审批。
- 上述合计 2,789 项通过，30 项因系统、链接、渲染或模型包条件跳过。RUN-001 的 8 组旧工作流测试单列，仍为 37 项通过、21 项失败。未执行全仓 app 测试。ADB 未连接设备。证据在 F:\NEXO\_safety\combined-domain-20261217-0556。

## 原阶段规划与第 1 至 61 批记录

## 目标与现状

逐步把 `:app` 收敛为 Android 启动、清单与资源、依赖装配和跨功能导航入口。Agent、数据、应用服务及界面实现应归属职责清楚的模块，模块依赖保持单向。迁移以保持现有运行行为、界面表现、应用身份和已存数据格式为前提。

建立计划时工程有 21 个 Gradle 模块，`:app/src/main` 有 1,836 个 Kotlin 文件，约 430,227 行。第三十五批记录后曾统计为 1,835 个文件、约 453,559 行。第三十六批新增 `:metrics-store` 后，工作树有 22 个模块、1,835 个 Kotlin 文件、约 427,475 行。第三十七批后仍有 22 个模块、1,835 个文件、约 427,378 行。第三十八批后 app 有 1,834 个 Kotlin 文件，约 427,270 行。第三十九批后有 1,835 个文件，约 427,232 行。第四十批后仍有 1,835 个文件，约 427,111 行。文件规模同时受大量未提交改动影响，不能单独当作拆分增减量。仓库已有模块依赖门禁、超长文件基线、data 到 Agent 引用基线和 UI 到存储引用基线。这些门禁能限制部分依赖和复杂度增长，但仍需逐批把实现代码移至适当模块，并持续清除遗留的反向依赖。

工作开始前已在仓库外建立未提交内容快照，包含 `git diff HEAD` 二进制补丁、149 个未跟踪文件副本和状态清单，位置为 `F:\NEXO\_safety\NEXO_WORK_20261125_20261216-121245`。实施期间不重置、不清理、不覆盖与当前批次无关的工作树内容。

## 拆分约定

- 一批只处理一个职责边界，优先迁移纯逻辑和可直接测试的代码。
- 先复用现有模块。只有确认现有模块职责不合适时，才新增实现模块，并同时更新依赖策略和架构检查。
- API 模块只放跨模块契约，不放 Android、Compose、Room、文件系统或密钥实现。
- `:app` 可负责组装 Android 宿主能力。低层 Agent、UI 和数据实现不能反向依赖 `:app`。
- 包名兼容层仅作为迁移桥梁，待调用点迁完后移除。
- 每批完成后先验收，再开始下一批。行为差异、依赖环、数据格式变化或基线失败未查清时暂停该批。

## 执行进度

截至 2026-12-17，拆分已执行到第六十一批。详细范围、验证结果和中途遇到的问题按批次记录在下文。

- 第 1 至 35 批将部分 Agent 运行逻辑、模型与请求策略、运行指标迁入 `:agent-run`、`:agent-model`、`:run-metrics` 和 `:application-api`。工作流已有失败仍单独跟踪。
- 第 36 至 50 批迁出指标存储、引擎启动与恢复策略、模型候选路由、聊天历史归属、媒体和壁纸文件存储、MNN 模型包管理。数据库装配和原生引擎管理仍由 app 负责。
- 第 51 至 61 批在 `:core-store` 集中分块文本、技能注册、角色卡、凭据库、项目、运行记录、审批、MCP、记忆提示使用记录、Provider、通知历史、会话、文件夹和归档的 Room 契约。会话检查点的写入与读取在该模块内完成。

整体拆分尚未完成。第三阶段本地模型运行时端口仍未落地，app 内的 LiteRT、llama.cpp、MNN 和 Embedding 引擎管理器继续直接访问 app 仓储、崩溃保护和运行控制实现。第四阶段的 `:metrics-store`、`:media-store` 与 `:core-store` 已承接指标、文件型媒体和共享 Room 契约，核心数据库装配、主要业务仓储、文件/备份实现仍有大量代码留在 app。第五阶段应用服务协调、第六阶段 Agent 宿主边界、第七阶段 UI 归属和第八阶段 app 收敛也仍需分批完成。

第六十一批后共有 24 个 Gradle 模块，app `src/main` 有 1,813 个 Kotlin 文件和 424,345 个非空行。统计包含其他未提交改动，无法单凭行数计算拆分进度。

第十九批关联的 `WorkflowRunPolicyTest` 13 项和 `PlanGoalAutoEscalationAuditTest` 3 项曾失败，尚未通过原实现复测彻底确认失败来源。它们继续作为未解决的工作流回归风险跟踪，不能视为第二十二至二十五批的覆盖结果。

## 分阶段路线

| 阶段 | 主要边界 | 目标模块与范围 | 完成条件 |
| --- | --- | --- | --- |
| 0. 基线与护栏 | 记录模块职责、依赖方向、源文件规模和现有未提交改动 | 现有 Gradle 门禁与架构基线 | 当前工作树已留独立快照。每批前核对涉及文件的状态，不把历史失败归到本批 |
| 1. Agent 运行纯逻辑 | 工作流计划解析、步骤恢复等只依赖 `kernel-api` 的逻辑 | 现有 `:agent-run`。本批迁移 `WorkflowPlanJsonCodec` 与 `WorkflowStepRecovery`，在旧 app 包留下内部转发层 | 模块测试直接覆盖解析与恢复边界，app 调用路径和结果不变 |
| 2. 本地模型契约与纯策略 | 统一本地模型领域类型，识别适合 Agent 模块的纯路由、请求和故障策略 | 当前工作树已有 `:application-api` 契约及 `:agent-model` 依赖改动，先验证并完成兼容迁移，再逐个评估纯策略 | 序列化字段、默认值、旧 JSON 读取和调用端行为有回归测试。不得同时保留两套独立领域模型 |
| 3. 本地模型运行时端口 | 把引擎执行与仓储、设置、日志、运行控制及 Android 生命周期解耦 | 以 `:application-api` 定义最小端口，由 `:app` 提供宿主适配。确认依赖后再决定复用 `:agent-model` 或增加专用模块 | `:agent-model` 不依赖 `:app`、数据库实现或 UI。启动、取消、停止、失败和崩溃恢复有测试 |
| 4. 数据与备份实现 | 从 `:app` 中抽离 Room 仓储、文件存储和备份实现 | 现有 `:metrics-store` 与 `:media-store` 分别承接指标和文件型媒体存储。其他子域先调研依赖，再复用或新增职责清楚的 Android 实现模块。备份、恢复、凭据和回滚实现不能放进 API 模块 | 恢复兼容、加密、校验、事务、失败回滚及敏感凭据策略均有针对性测试。数据库 schema 与应用身份保持不变 |
| 5. 应用服务与跨功能协调 | 将可复用业务协调从启动入口和页面组合代码中移出 | 优先进入现有领域模块；确有独立职责时再设应用服务模块。通过契约连接 Agent 与数据实现 | UI 不直连 DAO、运行时单例或宿主私有数据库，业务服务没有反向依赖页面 |
| 6. Agent 宿主及扩展功能 | 清理 `:app` 内的 capability、connector、workflow、fork 与运行时适配实现 | 按现有 `:agent-*`、`:plugin-runtime` 和 `:tool-permissions` 职责归属迁移。需要新增模块时同步更新精确依赖策略 | 工具暴露与执行继续共用权限和效果策略。Android 服务与插件进程边界保持原样 |
| 7. UI 功能归属 | 把仍留在 `:app` 的功能界面代码迁到现有 `:ui-*` 模块 | 按 chat、provider、automation、terminal、capability、plugin 等现有模块逐项归属 | 只移动代码，不改变布局、颜色、文案、交互和导航行为。对受影响页面做截图或设备回归 |
| 8. app 收敛 | 检查剩余实现及依赖 | `:app` 保留 Application、Android 组件、资源、导航和依赖装配等宿主职责 | 生产功能实现均有明确模块归属。清单、`applicationId`、Room schema、持久化格式及升级路径不变 |

阶段 2 的本地模型改动已经出现在当前未提交工作树中。它们先按现状审查和验证，不与第一阶段的工作流文件混改。阶段 3 和阶段 4 需要端口与存储职责的实际依赖图，当前不预先移动仓储或原生运行时文件。

## 首批执行清单

本批属于阶段 1 的第一组文件。

- 把 `WorkflowPlanJsonCodec` 和 `WorkflowStepRecovery` 的现有实现放入 `:agent-run`。
- `:app` 旧包保留内部转发层，暂不改动工作流存储、运行时和测试调用点。
- 为 `:agent-run` 增加直接单元测试，并使用项目版本目录已有的 `libs.json` 作为 JSON 测试依赖。
- 不改审批、工具执行、计划语义、UI、应用身份和数据格式。

## 每批验证门禁

每批按影响范围选择模块单测和 app 回归测试，并运行以下公共门禁。

```powershell
.\gradlew :agent-run:testDebugUnitTest checkNexoArchitecture :app:compileDebugKotlin --console=plain
.\gradlew :app:testDebugUnitTest --tests io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStoreTest --tests io.github.mangi.nexo.agent.workflow.WorkflowToolExecutorTest --console=plain
```

后续阶段要把 `:agent-run` 和对应 app 测试替换或补充为实际目标模块。若模块测试失败，先确认是否由当前改动引入。若架构检查、编译或相关回归测试失败，不进入下一批。全量测试仅在当前批次的目标测试稳定后安排，测试结果必须区分已有工作树差异和本批引入的失败。

## 已知风险与处理

- 多个相关文件已经带有用户未提交改动。当前批次保留原实现内容，并以兼容层隔离调用点。
- 跨模块可见性可能要求把原 `internal` 实现提升为模块 API。只公开本批必要符号，调用端通过 app 内部桥接，后续再收窄。
- `org.json` 是计划解析器的直接依赖。生产代码使用 Android 提供的 API，模块单测使用版本目录中的 JSON 实现。测试覆盖基础数组与对象行为，不借此重写解析规则。
- 本地模型运行时和备份涉及 Android 生命周期、Room、SAF、密钥和恢复回滚。迁移前必须建立契约并确认模块方向，单纯移动文件不作为可接受方案。
- UI 模块迁移需要单独证明呈现结果保持一致。本批不触及 UI 源码。

## 首批执行记录

阶段 1 的计划编解码与恢复实现已迁入 `:agent-run`。app 旧包保留内部转发层，业务存储、运行策略及 UI 调用没有改动。

- `:agent-run:testDebugUnitTest` 通过，共 66 项测试，包含 2 项新编解码测试和 6 项新恢复测试。
- `checkNexoArchitecture` 通过。
- `:app:compileDebugKotlin` 通过。
- 两个 app 工作流回归类共执行 25 项，其中 7 项失败。已把迁移前的 app 实现临时放回原路径复测，失败用例和错误信息与迁移后逐项一致。临时文件随后通过 SHA-256 校验恢复为当前模块转发层。
- 这 7 项现被确认是当前工作树已有的工作流基线失败，涉及未提交的 `GoalPlanNotepadStore`、`WorkflowRunPolicy`、`WorkflowToolExecutor` 及关联测试。表现包括缺少 `PLAN_REVISION_CONFLICT`、`CHECKLIST_ADOPT_REQUIRED` 响应字段，计划执行断言不符，以及审批等待超时。本批没有改变这些行为，后续阶段继续记录并监控这些既有失败。
- 首次回归测试发现 app 转发层曾误导入自身，触发递归。导入已修正，复测不再出现栈溢出。迁移前后回归失败集合一致，未引入额外失败。

## 第二批执行记录

阶段 2 的纯本地模型请求策略已从 app 移入现有 `:agent-model`。`LocalModelRuntimeSettings` 的本地引擎重载判定、已加载配置约束、LiteRT/llama.cpp/MNN 输出预算和原生生成参数映射归模块所有。依赖 app `ProviderRequest` 的 `localOutputTokenCeiling` 适配继续留在 app。

- `:agent-model:testDebugUnitTest` 通过，新增策略测试 6 项全过。
- `:application-api:testDebugUnitTest`、`checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。
- 定向 app 本地模型回归 29 项全过，覆盖请求预算适配、配置校验、运行启动、原生崩溃恢复和本地模型路由。
- 当前 batch 没有改模型参数、默认值、用户设置、UI 或运行流程。

## 第三批执行记录

已授权本地模型工具 schema 的筛选逻辑已迁入 `:agent-model`。app 仍负责判断当前运行是否允许轻量工具模式，并通过内部转发层调用筛选器。筛选器只从已授权 schema 中挑选工具，不创建授权或激活状态。

- `:agent-model:testDebugUnitTest` 通过，工具筛选的 2 项新测试与本地模型策略测试全过。
- `checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。
- 定向 app Agent 测试共 68 项，67 项通过，1 项 `AgentModelClientLoopTest.planModeDoesNotPublishTextBeforeChecklistAndKeepsTheFinalDeliverable` 失败。迁移前的 app 筛选实现复测同一用例，仍得到 `premature answer`，与迁移后相同。该用例的失败与选择器归属迁移无关。
- 迁移前源码已临时恢复测试并经哈希核对还原。工具筛选及本地文本协议的定向测试均通过，未增加原有失败。

## 第四批执行范围

本批继续阶段 1 的 Agent 运行纯逻辑迁移，将 `WorkflowRequirements` 的目标条件提取、计划修改意图判定、计划卡投影和执行目标拼接迁入现有 `:agent-run`。这些逻辑只依赖 `:kernel-api` 的计划类型及 JSON，不读取 Android、数据库或运行时状态。

- app 保留原包名的内部委托对象，调用点维持不变。
- 模块单测覆盖列表解析边界、计划投影字段、已保存计划优先级及执行目标拼接。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并执行关联的 app 工作流定向测试。
- 本批不移动 `WorkflowInstructions`、`WorkflowRunPolicy` 或 `WorkflowCoordinator`，不修改工作流提示、状态迁移或用户可见行为。

## 第四批执行记录

`WorkflowRequirements` 的实现已迁入 `:agent-run`，原 app 包保留内部委托层，`WorkflowCoordinator` 的调用点未变化。模块测试覆盖了列表条件提取与数量上限、计划修改意图、已保存计划优先级和字段投影、审阅计划生成，以及执行目标拼接。

- `:agent-run:testDebugUnitTest` 通过，共 70 项测试，新增 4 项全过。
- `checkNexoArchitecture` 通过，未增加模块依赖或改变依赖方向。
- `:app:compileDebugKotlin` 通过。
- app `NexoRedesignVerificationTest` 通过，5 项全过。
- `WorkflowRunPolicyTest` 中 13 项有 10 项失败。用开始前快照中的原始 `WorkflowRequirements` 实现复测后，仍是相同 10 项、相同失败断言；当前桥接文件经 SHA-256 核对已逐字节恢复。失败归属当前工作树的既有工作流基线，不由本批迁移引入。
- 编译仍报告 `WorkflowInstructions.kt` 第 102 行一处非空值上的多余安全调用警告。本批未改动该提示构造代码。

## 第五批执行范围

继续阶段 2 的纯本地模型策略迁移，将会话上下文窗口覆盖、已启动本地文字模型校验、流式请求安全回退判定移入现有 `:agent-model`。

- app 保留同包名转发，现有 provider、运行时与 UI 调用点不改。
- `ProviderStreamFallback` 保留当前未提交版本中 `failure.retryable` 的额外判定，避免重试不可恢复的流式失败。
- 为三项策略增加 `:agent-model` 直接单测，并运行既有 app 策略测试作为桥接回归。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture` 和 `:app:compileDebugKotlin`。本批不触及本地引擎生命周期、仓储设置或模型参数。

## 第五批执行记录

三项策略实现已迁入 `:agent-model`，app 保留原名委托对象或扩展函数。原来的 provider 与 UI 调用点未改，流式回退继续要求错误可重试且错误码属于原有白名单。

- `:agent-model:testDebugUnitTest` 通过，共 109 项测试，新增策略测试 5 项全过。
- `checkNexoArchitecture` 通过。
- `:app:compileDebugKotlin` 通过。默认 4 GB Kotlin 编译堆本次在生成诊断树时发生 `OutOfMemoryError`；使用命令行单次构建参数将编译放入 9 GB Gradle 进程后通过。仓库 Gradle 配置未修改。
- app 定向回归 41 项全过，覆盖上下文窗口桥接、已启动模型校验、OpenAI Chat Completions 与 Responses provider 的流式回退。

## 第六批执行范围

把九个无 app 数据或执行依赖的 Agent 工具 schema 目录迁入 `:agent-model`，包括会话历史、项目工作区、学习反馈、图片读取、语音合成、定时任务、记忆、网页及 Nexo 控制工具声明。`:app` 保留原包名转发对象和 `AgentToolCatalog` 聚合器。

- 模块直接测试验证 schema 可被现有 sanitizer 接受、条件开关输出及关键必填字段。
- app 回归覆盖总目录组合、图片工具目录、网页工具目录及历史工具名称常量。
- 不迁移工具执行器、授权判定、运行时选择器或 capability policy，不改 schema 内容和 UI。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与上述 app 定向测试。

## 第六批执行记录

九个无 Android、数据仓储及工具执行依赖的 Agent schema catalog 已迁入 `:agent-model`。`:app` 保留原包名内部委托层，聚合器及授权、筛选和执行逻辑未移动。迁移前后的九份声明源代码逐行归一化核对一致，差异仅为对象名及跨模块可见性。

- `:agent-model:testDebugUnitTest` 通过，新增 catalog 测试 3 项全过。
- `checkNexoArchitecture` 通过，模块依赖方向无新增违规。
- `:app:compileDebugKotlin` 通过。本次采用一次性 9 GB in-process 编译参数，未修改仓库 Gradle 配置。
- app 定向回归覆盖 `AgentToolCatalogTest`、图片与网页工具 catalog、对话压缩、Anthropic/Gemini/OpenAI Responses schema 适配和 subagent durable execution，所选测试全部通过。
- schema 字段、说明、必填项及开关默认值未改动；本批没有涉及执行器、授权策略或 UI。

## 第七批执行范围

继续把纯 schema 声明从 app 移入 `:agent-model`，迁移技能工具目录与终端工具目录。`AgentTerminalToolCatalog.missingActionParameter` 仅按工具名、动作和 JSON 参数检查必需文本，也一并放入模块；app 保留原包名内部兼容对象，避免改动现有权限元数据、工具执行与运行时调用点。

- 模块测试覆盖技能目录默认与可选工具组、终端必需动作参数、schema sanitizer 兼容。
- app 回归覆盖完整工具目录、技能安装开关及运行时缺参验证。
- 不调整任何 schema 字段、文案、默认开关、工具授权、执行行为或 UI。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和相关 app 定向测试。

## 第七批执行记录

技能工具 schema 与终端工具 schema/动作必需参数校验已迁入 `:agent-model`。app 保留原对象名兼容委托，`AgentToolCatalog`、权限元数据、授权门禁、技能安装和工具执行调用点保持不变。迁移前后实现逐行归一化一致。

- `:agent-model:testDebugUnitTest` 通过，共 114 项测试，新增技能目录与终端动作参数测试 2 项全过。
- `checkNexoArchitecture` 通过。
- `:app:compileDebugKotlin` 通过，使用一次性 9 GB in-process 编译参数，未改 Gradle 配置。
- app 定向回归覆盖工具目录、技能功能开关、技能工具授权与安装集成、工具权限、终端参数和执行门禁。所选测试全部通过。
- schema、默认开关、授权策略和执行行为未改变。

## 第八批执行范围

把运行期间结构化用户输入表单的 JSON 解析、边界校验、答案验证与摘要生成迁入 `:agent-run`。实现只依赖 `:kernel-api` 的表单 DTO、JSON 和 Kotlin 标准库；app 保留原包名内部委托对象，UI、MCP、会议、运行时与持久化调用点不变。

- 为 `:agent-run` 增加直接单测，覆盖有效载荷归一化、答案顺序和摘要、数量/长度/身份/选项边界。
- app 定向回归覆盖现有 Runtime 与表单协议调用。
- 不改字段名、默认值、上限、错误类型或答案处理语义。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和相关 app 定向测试。

## 第八批执行记录

结构化用户输入表单解析与答案处理已迁入 `:agent-run` 的 `run.input` 包。原 `:app` 运行时包保留内部委托，Runtime、MCP、会议、数据序列化及 UI 调用点未改。迁移实现除包名和模块可见性外与原源码逐行一致。

- `:agent-run:testDebugUnitTest` 通过，共 73 项测试，新增 3 项表单校验测试全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。编译使用一次性 9 GB in-process 参数，仓库配置未改。
- app 表单相关回归覆盖 Runtime 参数、工作流工具规范化、结构化输入归一化与无效上限拒绝。独立复跑的相关测试全部通过。
- `ReviewAuditRegressionTest.workflowToolNormalizerHandlesRealLlmAliasesExtraKeysAndCaseWhileRejectingInvalidBounds` 在一次组合回归中于第 607 行的计划步骤字段断言失败；将 app 原始表单实现临时恢复后同一断言仍失败。该失败与表单解析无关，临时文件已按 SHA-256 核对恢复为兼容层。
- 表单字段、默认值、校验上限、错误类型及摘要排序未改变。

## 第九批执行范围

把工具参数 JSON 清理逻辑迁入 `:agent-model`。该逻辑只对传入副本执行浅层未知键移除，以及对象/对象数组中的空字段递归移除，不涉及权限、执行或业务决策。app 运行时保留原包名顶层函数作为兼容委托。

- 模块单测锁定未知键清理范围、递归空字段清理、未变化返回值和幂等行为。
- app 回归覆盖工具参数归一化与执行门禁调用路径。
- 不改变清理深度、JSON 数组语义、字段白名单或错误处理。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与相关 app 定向测试。

## 第九批执行记录

工具参数 JSON 清理已迁入 `:agent-model`，app 保留 `runtime` 包下原顶层函数签名。未知键清理仍为浅层；空值清理仅递归对象字段和对象数组项，调用门禁及工具规范化流程未改。

- `:agent-model:testDebugUnitTest` 通过，共 116 项测试，新增 2 项清理边界测试全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，编译采用一次性 9 GB in-process 参数。
- app 定向回归覆盖工作流工具参数规范化、运行时工具参数和执行门禁，所选测试全部通过。
- JSON 字段处理语义、调用点、权限及执行逻辑未改变。

## 第十批执行范围

把 GGUF 元数据读取与内置文本运行时兼容校验迁入 `:agent-model`。解析器只依赖 JVM 文件读取与标准库，不加载张量；原 app 包通过内部类型别名保持现有导入及调用兼容。

- 将现有合成 GGUF 测试带入模块，直接验证元数据读取、MiniCPM 多模态拒绝以及截断/超大数组边界。
- app 回归覆盖原类型别名与本地模型仓库编译调用。
- 不改解析上限、支持架构、错误信息、模型参数或导入流程。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 及 app 元数据回归测试。

## 第十一批执行范围

继续迁移纯 JSON 结果投影，把文件工具与常用设备工具的结果摘要 formatter 移入 `:agent-model`。两者只依赖 JSON、标准库和结果字段；用户可见摘要由兼容委托原样返回，调用层、执行结果及操作行为保持不变。

- 在模块内复制并适配现有 formatter 测试，覆盖敏感字段不外露、验证态、边界数值和不完整结果。
- app 既有 formatter 测试保留为兼容桥接回归。
- 不改摘要文案、字段解释、成功状态判定或隐私处理。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和 app formatter 回归测试。

## 第十一批执行记录

文件工具与常用设备工具的结果摘要 formatter 已迁入 `:agent-model`，app 原 formatter 名称保留兼容委托。摘要文本、金额验证精度、操作成功判定和私密字段过滤均保持原样；模块直测复制并适配现有用例。

- `:agent-model:testDebugUnitTest` 通过，共 133 项测试，formatter 直接测试 14 项包含在内。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app formatter 与 trace 回归全过。组合运行时 `AgentModelClientLoopTest.planModeDoesNotPublishTextBeforeChecklistAndKeepsTheFinalDeliverable` 复现已知失败，关联失败在此前迁移前基线中已记录；排除该类后 formatter/trace 定向回归通过。
- 用户可见摘要文本及隐私字段策略没有变化。

## 第十二批执行范围

把助理屏幕上下文附着、容量限制及 Provider 请求投影逻辑迁入 `:agent-model`。该实现只使用 JSON；屏幕内容仍只进入当前模型请求，继续从持久对话和普通用户原话中排除。app 保留原对象名委托，Conversation 编码和 Provider 调用无需改动。

- 模块直接测试覆盖空/普通消息恒等路径、系统上下文标记、内容上限与原消息不变。
- app 回归覆盖 Provider 实际请求、图片和工具结果保留、持久历史隔离。
- 不改变文案、字符上限、JSON 私有键或会话数据格式。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 及屏幕上下文定向测试。

## 第十二批执行记录

助理屏幕上下文投影已迁入 `:agent-model`。app 原对象名继续作为委托；Provider 仍只接收带有系统来源说明的临时投影，原消息对象、稳定存储字段和持久历史均未改变。

- `:agent-model:testDebugUnitTest` 通过，共 135 项测试，新增 2 项直接投影边界测试通过。
- `checkNexoArchitecture`、`:app:compileDebugKotlin` 和 app 屏幕上下文投影回归通过。
- 文案、24,000 字符上限、私有 JSON 键和会话格式未改变。

## 第十三批执行范围

把 Run artifact JSON 编解码迁入 `:agent-run`。编解码只依赖 `:kernel-api` 的 `RunArtifactReference` 与 JSON，不读取存储或 Android 状态；app 保留原包名兼容对象，会议、运行时与事件 Bundle 调用点不改。

- 新增模块直测，覆盖最多 8 项、重复 ID、名称与媒体类型长度、非法 ID、空载荷和畸形 JSON 回退。
- app 回归覆盖 Runtime 与会议 direct-media 的结果往返。
- 不改变 JSON 键名、默认名称、顺序、上限或错误恢复语义。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和运行时/会议回归测试。

## 第十三批执行记录

`RunArtifactReference` 的 JSON 编解码已迁入 `:agent-run` 的 `run.artifacts` 包。app 保留原运行时包委托；事件 Bundle、会议和媒体动作调用点不变。实现与迁移前源码逐行归一化一致。

- `:agent-run:testDebugUnitTest` 通过，共 76 项测试，新增 artifact 编解码测试 3 项全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，编译使用一次性 9 GB in-process 参数。
- app `RuntimeDirectMediaActionsTest`、`MeetingDirectMediaTest` 与 `MeetingToolActivityTest` 通过。
- JSON 键名、ID 校验、去重顺序、字段长度行为、8 项限制和错误回退均未改变。

## 第十四批执行范围

把用户消息中的文件引用 codec/policy、本地文件引用文本校验、MCP/Skill 调用引用编解码，以及长消息本地处理判断与优化迁入 `:agent-model`。这些逻辑共同守护文件与调用引用在提示词优化、隐私判断和消息转发中的完整性；它们只依赖 `:kernel-api` DTO、Android `Uri` 编码、JSON 无关标准库与 Kotlin coroutine。app 保留原包名兼容层，所有 UI、存储、Runtime、会议和技能调用点不改。

- 模块直测沿用现有三组测试，覆盖文件/目录/URI 往返、畸形输入保留原文、终端工具授权门槛、MCP/Skill token 往返、旧 scheme 隔离、长消息取消/超时回退和引用不可增删。
- app 对应测试保留为兼容桥接回归。
- 不修改文件引用格式、uri scheme、隐私判定、优化提示词、长度上限或取消语义。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与文件引用、调用引用和长消息优化回归。

## 第十四批执行记录

文件引用消息 codec/policy、控制字符检查、MCP/Skill 调用引用解析，以及长消息本地处理判定和优化已迁入 `:agent-model`。`:app` 保留原包名兼容层，消息格式、URI scheme、权限前置条件、隐私限制、优化提示词和取消/超时回退语义未改。为跨模块委托，模块公开了字符计数和控制字符检查所需 API。

- `:agent-model:testDebugUnitTest` 通过，三组新模块直测共 17 项全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app 定向回归共执行 61 项，60 项通过，1 项因测试自身配置跳过，无失败。覆盖文件引用、MCP/Skill 引用、长消息优化、继续运行、会议附件、Markdown 导出、会话搜索和文件网关。
- 首轮文件网关回归发现控制字符兼容扩展递归调用自身，已改为委托模块内具名策略函数。修复后完整定向回归通过。
- 未触及 UI、授权策略、执行器、持久化格式或工具调用点。

## 第十五批执行范围

把 Runtime 客户端收到订阅确认、历史事件、实时事件和最终结果时的交付状态机迁入 `:agent-run`。状态机仅负责缓存、按序回放、封口和投影失败隔离，不应依赖 Android、AgentEvent 或 Runtime wire DTO，因此以泛型事件与结果承载。app 旧包保留绑定具体类型的类型别名。

- 模块单测覆盖成功/拒绝订阅、空历史、历史先于实时事件、终态先于确认、重复终态，以及回放/投影回调失败隔离。
- app 原有 Runtime 回归继续验证兼容类型别名和真实事件/结果的绑定。
- 不改事件顺序、附着确认、结束语义或异常回退；不移动 Runtime IPC、事件 DTO、线程调度和 UI 投影。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与 `AgentRuntimeAttachDeliveryTest`。

## 第十六批执行范围

把运行记录与执行条目共用的稳定 ID 哈希格式迁入 `:agent-run`。该标识已写入执行记录和关联数据，属于持久化兼容边界；模块负责纯 `RunId + key` 到条目 ID 的映射，app 旧对象只保留委托。由 Runtime 依赖 `:agent-run` 的方向承载该策略，不新增反向依赖。

- 模块测试锁定 ASCII/Unicode 输入的完整哈希输出和相同输入稳定性。
- app 回归覆盖审核详情、执行记录和消息投影现有 ID 关联。
- 不改命名空间、编码、SHA-256、十六进制格式、前缀和 key 拼接顺序。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与执行 ID 相关 app 测试。

## 第十七批执行范围

把 Runtime 进程实例标识的生成与持有迁入 `:agent-run`。它用于 checkpoint/journal 的 owner 诊断与进程归属，值需在单个进程生命周期内稳定、在不同 Android 进程分别生成。app 旧对象仅转发模块属性。

- 模块测试检查 ID 为非空 UUID、单进程读取稳定。
- app 回归编译 checkpoint 与 journal 的默认 owner 调用。
- 不改 ID 格式、作用范围、checkpoint 恢复决策或进程隔离策略。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与 checkpoint/journal 相关测试。

## 第十五批执行记录

Runtime 客户端的订阅历史与实时事件交付状态机已迁入 `:agent-run`，使用泛型绑定事件和最终结果。app 通过 `AgentRuntimeAttachDelivery` 类型别名绑定原 `AgentEvent` 与 Runtime 结果类型，调用位置和回调顺序未改。

- `:agent-run:testDebugUnitTest` 通过，直接状态机回归 7 项全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，未增加模块依赖。
- app `AgentRuntimeAttachDeliveryTest` 7 项全过，覆盖同一适配器的事件/结果绑定。
- 拒绝订阅清空历史、历史回放先于实时事件、结果封口、重复回调和投影异常隔离语义保持不变。

## 第十六批执行记录

持久化执行条目 ID 的 `RunId + key` SHA-256 映射已迁入 `:agent-run`。app 兼容对象将 `item` 委托给模块，`tool` key 组装仍留在原层，所有既有数据调用点不变。

- `:agent-run:testDebugUnitTest` 通过，新增 ASCII/Unicode key 哈希固定值和 tool/hosted 命名空间测试 2 项全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- `NexoEffectReviewTest`、`NexoExecutionDetailsTest`、`ConversationMessagePresentationTest` 与第十五批 Runtime 回归全过。
- 首次测试使用了 kernel 合同禁止的 Unicode `RunId`，已改为有效 `RunId` 并将 Unicode 覆盖放在 key 中；生产实现没有因该夹具问题调整。

## 第十七批执行记录

Runtime 进程实例 UUID 的生成和持有已迁入 `:agent-run`。app 原对象保留内部属性转发，checkpoint 与 journal 默认 owner 的读取路径不变。模块对象仍按进程 classloader 初始化，因此不同 Android 进程各自持有独立 ID。

- `:agent-run:testDebugUnitTest`、`checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- `AgentRunCheckpointStoreTest` 与 `RunJournalSingleTruthTest` 通过。
- ID 格式与恢复状态对账路径未改变。

## 第十八批执行范围

把 Runtime 静默任务的进度可见性选择策略迁入 `:agent-run`。策略负责优先选择当前控制任务并决定是否隐藏环境提示；通知 key 和 GUI 操作载荷继续留在 Android app 服务层。

- 模块测试覆盖 owner 优先、静默任务回退选择和提示隐藏条件。
- app 回归覆盖通知去重 key、GUI 操作载荷以及现有服务调用。
- 不改通知文案、前台服务、UI 展示、运行准入或任务执行行为。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`、`QuietAutomationProgressTest` 与 `AgentExecutionServiceTest`。

## 第十八批执行记录

Runtime 进度展示的纯选择策略已迁入 `:agent-run`。app 继续拥有通知 key 与 GUI 操作载荷，原服务通过兼容对象调用模块策略。

- `:agent-run:testDebugUnitTest` 的新增策略测试 2 项全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- `QuietAutomationProgressTest` 3 项与 `AgentExecutionServiceTest` 6 项全过。
- owner 优先级、静默任务过滤和需用户控制时保留环境提示的行为未变。

## 第十九批执行范围

把 PLAN/GOAL/CHAT 各模式的运行指导文案生成迁入 `:agent-run`。当前实现只使用 `RunMode`、`PlanDocument`、`WorkflowSnapshot` 和输入选项，不执行策略决策，也不访问 Runtime、Android 或 UI。模块返回完整提示文本，app 兼容对象继续提供当前 `WorkflowRunPolicy` 适配，并原样传递批准计划、等待状态和工具支持开关。

- 新增模块单测覆盖等待只读、计划审阅、已批准计划、Goal 与复杂任务提示和检查点投影。
- app 回归覆盖 `WorkflowCoordinator.instruction()` 的 policy/snapshot 接线及当前基线中既有工作流调用。
- 不改用户可见文案、模式分支、工具名称、计划状态呈现或执行策略。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`、`WorkflowRunPolicyTest` 与工作流提示调用回归。

## 第十九批执行记录

PLAN、GOAL 和 CHAT 模式指导文案生成已迁入 `:agent-run`。app 原 `WorkflowInstructions.forRun` 保留为宿主适配层，只把 WorkflowRunPolicy 状态、快照目标字段、批准计划和工具支持状态映射为模块输入。用户可见文案、模式条件、工具名称和检查点投影未改。

- `:agent-run:testDebugUnitTest` 通过，新增提示策略直测 4 项全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `WorkflowInstructionsBridgeTest` 与 `NexoRedesignVerificationTest` 通过，分别验证宿主状态接线和工作流集成。
- `WorkflowRunPolicyTest` 定向运行 13 项失败，`PlanGoalAutoEscalationAuditTest` 有 3 项失败，错误涉及策略断言、lazy catalog 和审批超时；失败点不在提示构造。工作树的工作流基线此前已记录失败，本次未把这些结果视作迁移通过证据，后续继续区分和跟踪。

## 第二十批执行范围

把 Runtime 服务销毁时的停止回调串行队列迁入 `:agent-run`。队列只依赖 JVM executor、回调列表和异常回调；app 保留原类型别名，由 Android 服务继续决定何时提交与关闭。

- 模块测试覆盖已排队回调在关闭前后的完整执行顺序、单回调异常隔离和关闭 executor。
- app 原有 `ExecutionStopQueueTest` 与 `AgentExecutionServiceTest` 验证桥接和服务生命周期调用。
- 不改线程名称、单线程顺序、服务协程取消隔离或 after-stop 行为。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`、`ExecutionStopQueueTest` 与 `AgentExecutionServiceTest`。

## 第二十批执行记录

Runtime 服务停止回调串行队列已迁入 `:agent-run`。app 保留原类型别名，服务的创建、提交、销毁时机和线程名称保持不变。

- `:agent-run:testDebugUnitTest` 通过，模块队列直测 1 项全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `ExecutionStopQueueTest` 和 `AgentExecutionServiceTest` 共 7 项全过。
- 已接纳的回调仍按 executor 顺序完成；单个回调异常上报后继续后续回调。

## 第二十一批执行范围

把设备执行过程的可信传输观察类型和有界 trace 容器迁入 `:agent-run`。无 Android 依赖的 channel/stage wire 名称与去重顺序继续保留；app 原包以类型别名桥接，Root、无线 ADB、无障碍、虚拟显示和 privileged server 调用点不变。

- 模块测试锁定 observation 去重、首次记录顺序和快照隔离。
- app 回归覆盖 Runtime coroutine 上下文中的 trace 嵌套恢复，以及无线 ADB、Root、虚拟显示传输记录。
- 不改 wireName、channel/stage 集合、证据收集点或审核持久化格式。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与相关 Runtime/transport 定向测试。

## 第二十一批执行记录

设备执行 trace 的 channel/stage 常量及有序去重容器已迁入 `:agent-run`。app 保留 enum 类型别名和旧 `DeviceExecutionTrace.Observation` 值桥接，已有 Runtime、设备传输与审核持久化调用点未改。

- `:agent-run:testDebugUnitTest` 通过，新增 trace 直测 1 项全过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- `LocalApprovalEvidenceTest`、`NexoPrivilegedServerClientTest`、`PrivilegedDeviceBridgeRoutingTest`、`WirelessAdbWireClientTest` 和 `RuntimeInvocationScopeTest` 全部通过。
- wireName、首次记录顺序、重复 observation 处理、嵌套 Runtime scope 恢复和审核证据序列化保持不变。

## 第二十二批执行范围

把每次模型 HTTP 请求的指标状态机迁入 `:run-metrics`，包括请求记录创建、有界记录数、响应/首字延迟、稀疏累计用量写入、成功/失败/取消/中断封口及重试 attempt 编号。该模块只依赖自身指标 DTO；app 继续把 `AgentEvent`、模型配置、协议用量与 Magpie 上游路由投影为指标更新，避免指标模块依赖 Agent Runtime 或模型实现。

- app 保留原 `AgentRequestLedger` 适配器名称和调用点，Room 写入 DTO、指标快照结构和持久化字段不变。
- 模块单测覆盖请求上限、响应与首字延迟、用量更新、重试编号、失败码筛选和终态封口。
- app 定向回归覆盖 OpenAI/Anthropic 计费投影、Magpie 上游名称、local runtime 指标、稀疏用量合并以及子运行 scope。
- 不改指标字段、请求 ID、价格捕获、用量合并语义、事件顺序或 UI。
- 验收运行 `:run-metrics:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和请求指标相关 app 测试。

## 第二十二批执行记录

每次模型 HTTP 请求的有界状态机已迁入 `:run-metrics` 的 `MetricRequestLedger`。app `AgentRequestLedger` 保留事件映射、模型/价格输入、Agent 原始用量累计、协议计费换算和 Magpie 路由标签适配；Room 写入及快照结构未变。

- `:run-metrics:testDebugUnitTest`、`checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- 新增模块状态机测试 4 项全过。覆盖字段/延迟投影、重试编号、安全失败码、run 终态和 512 请求上限。
- app 定向回归 37 项全过，包括 `AgentRequestMetricsTest` 7 项、`AgentRunTelemetryTest` 9 项、`AgentMetricScopeTest` 5 项及 `AgentRunMetricsStoreTest` 16 项。
- 开始验证时曾因 PowerShell 参数引用错误导致 Gradle 未启动，改正命令后完整验证通过。`git diff --check` 发现的唯一空行告警位于未参与本批的 `AgentTerminalFileToolDispatcher.kt`，本批没有改动该文件。
- Provider/Model 标识截断、尝试计数、迟到用量合并、请求状态完成规则和原始路由归属保持兼容。未改 UI、授权、持久化字段或应用身份。

## 第二十三批执行范围

把指标 trace 中的模型请求时间线投影迁入 `:run-metrics`。纯逻辑按 sequence 排序，从每个 request trace 中查找同一 round 的 response、first_text 和 assistant 终点，并计算非负耗时；Room entity 到模块 `MetricTrace` DTO 的适配继续由 app 完成。

- app 保留原 `AgentRequestTimings.from` 与 `AgentRequestTiming` 名称桥接，指标页面和查询调用点不变。
- 模块测试覆盖乱序 trace 排序、重试请求分隔、缺失 first_text/assistant、round 不匹配及负耗时截断。
- app 既有指标活动测试验证 Room 适配与原输出兼容。
- 不改数据库表、trace kind、页面呈现、时间字段语义或统计查询。
- 验收运行 `:run-metrics:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与 `AgentMetricsActivityTest`。

## 第二十三批执行记录

已保存指标 trace 到每次模型请求耗时的投影迁入 `:run-metrics`。app `AgentRequestTimings` 继续把 Room entity 映射为通用 `MetricTrace`，指标页数据路径和返回字段未变。

- `:run-metrics:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和 app 定向单测均通过。
- 新增模块投影测试 2 项全过，覆盖乱序输入、重试切分、缺失字段、round 匹配和负耗时过滤。
- app `AgentMetricsActivityTest` 5 项全过，包含 Room 适配下的重试与耗时兼容回归。
- 未改数据库 schema、trace 记录、统计查询、页面或持久化格式。

## 第二十四批执行范围

把运行阶段指标的稳定阶段/结果分类、纯数据样本和成功样本中位数汇总迁入 `:run-metrics`。Android 侧计时器、Room 实体、数据库写入、生命周期和运行取消异常识别留在 app；原 `RuntimePhase`、`RuntimePhaseOutcome`、汇总函数与 UI 返回类型通过 app 类型别名/适配保持兼容。

- 模块测试覆盖阶段名称顺序、未知阶段跳过、只把 SUCCESS 纳入中位数、偶数样本中位数及失败/超时计数。
- app 运行时指标测试验证 Room entity 到模块纯样本的转换，数据库写入、清理和版本行为不变。
- 不改 Room schema、阶段名称字符串、outcome 名称、耗时采集点或用户界面。
- 验收运行 `:run-metrics:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与 `RuntimePhaseMetricsTest`。

## 第二十四批执行记录

运行阶段枚举、结果枚举和成功样本中位数汇总已迁入 `:run-metrics`。app 的 `RuntimePhaseMetrics` 保留 Android 计时、取消异常归类、Room 写入和生命周期队列，Room entity 通过纯 DTO 映射后交模块汇总；原类型通过别名保留，阶段/结果名称字符串不变。

- `:run-metrics:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和 app 定向测试均通过。
- 新增模块测试 2 项全过。覆盖汇总排序、未知阶段跳过、成功样本中位数及失败/超时计数。
- app `RuntimePhaseMetricsTest` 4 项全过，覆盖数据库写入生命周期、Retention 与查询投影。
- 编译仅报告仓库中既有的 Java/Kotlin 弃用和冗余断言警告，本批未改相关文件。未改变 schema 或 UI。

## 第二十五批执行范围

把首请求诊断的计时状态迁入 `:agent-run`，包括运行起始时间、按 round 记录请求/响应时间、只捕获一次首 delta 以及缺失起点时返回 `-1` 的耗时投影。app 继续提供 Android `elapsedRealtime` 时钟并格式化原有日志，不改变日志内容或采样事件。

- 模块单测覆盖准备耗时、请求与响应延迟、首 delta 一次性行为、不同 round 隔离及缺失时间戳回退。
- app 通过原 `AgentRunTiming` 对象名桥接模块 tracker，运行 executor 调用点不变。
- 不改日志文案、事件种类、计时起点、线程或 Android 生命周期。
- 验收运行 `:agent-run:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`。

## 第二十五批执行记录

运行准备、Provider 请求/响应与首 delta 的单调时钟差值和按 round 状态已迁入 `:agent-run` 的 `RunTimingTracker`。app `AgentRunTiming` 仍负责读取 Android `SystemClock.elapsedRealtime()` 并输出原有日志。

- `:agent-run:testDebugUnitTest`、`checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- 新增 tracker 单测 2 项全过，覆盖延迟投影、round 隔离、首 delta 单次记录和缺失起点 `-1` 回退。
- Runtime executor 的事件种类、日志文案、采样起点及 Android 生命周期未变。

## 第二十六批执行范围

把运行指标的按模型分组聚合状态机迁入 `:run-metrics`，覆盖 round 归属、请求/重试计数、工具结果去重、图片字节、上下文压缩、审批生命周期和累计用量快照。app 保留 `AgentEvent` 投影、`AgentTokenUsage` 累计合并、协议计费派生和 `RunApprovalPhase` 到指标事件的映射。

- 模块直测覆盖 round/model 归属、用量累计快照、工具/hosted 工具去重、重试/压缩计数及审批跨模型生命周期。
- app 既有 `AgentRunMetricsTest`、`AgentTokenPricingTest` 和 telemetry 回归继续验证事件适配与计价输出。
- 不改 `AgentRunMetrics` 字段、累计用量和未知值语义、事件采集顺序或持久化/UI。
- 验收运行 `:run-metrics:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与上述 app 定向测试。

## 第二十六批执行记录

运行指标按模型/round 聚合状态机已迁入 `:run-metrics` 的 `RunMetricsAggregator`。app 的 `AgentRunMetricsCollector` 现在只维护每 round 的协议原始用量累计，并将运行事件、计价用量和审批阶段适配为指标模块事件。

- `:run-metrics:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 通过。
- 模块聚合器新增 3 项测试全过，覆盖模型归属、请求/用量、工具去重、压缩与审批生命周期。
- app `AgentRunMetricsTest` 7 项、`AgentTokenPricingTest` 9 项、`AgentRunTelemetryTest` 9 项和 `AgentMetricScopeTest` 5 项全部通过，共 30 项。
- 首轮仅一个新增测试夹具的请求数期望与其两次输入事件不一致，修正期望后复测通过，生产逻辑未因此修改。
- 指标 DTO、累计稀疏用量、计价结果、模型回退归属及存储结构保持兼容。

## 第二十七批执行范围

把本地引擎槽位仲裁器、引擎宿主契约及对应状态/异常类型迁入 `:agent-model`，并把 `NativeLaunchKind` 放到该模块以消除仲裁器对 app 定义类型的依赖。app 保留 Android 具体宿主、进程回收器、模型格式到引擎类型的映射和内存回调入口。仲裁器继续接收原 Android trim level，并保持嵌入模型、语音和文本引擎的现有释放次序。

- 仲裁器状态机单测迁入 `:agent-model`；app 并发/死锁、真实宿主接线和模型格式映射测试留在原处。
- 为公开的 `StateFlow` 契约显式声明 coroutines API 依赖；保留当前未提交的 `:application-api`、`:agent-android` 和 `:run-metrics` 依赖改动。
- 不改变引擎进程名称、Provider/Client 标识、启动来源、内存压力阈值、空闲计时、停止超时、回收时机、语音互斥或 UI。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并执行引擎宿主契约、并发/死锁和语音槽位相关 app 回归。

## 第二十七批执行记录

本地引擎槽位仲裁器、引擎宿主契约与状态/异常类型已迁入 `:agent-model`。`NativeLaunchKind` 由该模块提供，app 继续拥有 Android 宿主适配和 `LocalModelFormat` 映射。Android trim level 输入、嵌入模型/语音/文本的释放顺序、空闲超时、停止超时和进程回收回调均保持不变。

- `:agent-model:testDebugUnitTest` 通过，模块全套 160 项测试通过，包含迁入的槽位仲裁器测试。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app 宿主契约、引擎并发/死锁、语音槽位、内存释放、Embedding Runtime 和 Native Crash Guard 六组定向测试共 32 项全部通过。
- 编译出现 Android 旧 trim 常量弃用警告及仓库原有 Kotlin 警告；未出现编译错误或测试失败。未改 UI、权限、引擎策略、Room schema、应用身份或持久化数据。

## 第二十八批执行范围

把本地原生引擎稳定标识、工作集估算和可用内存下的上下文预算决策迁入 `:agent-model`。app 保留 `ActivityManager.MemoryInfo` 采样、按 `LocalModelFormat` 限定最大上下文，以及将策略结果映射回原 `LocalModelRuntimeSettings` 和 `NativeMemoryPlan` 的适配。

- 模块直测锁定三类引擎的权重系数、固定开销、KV cache 单 token 开销、最低上下文、未知内存测试回退和内存不足拒绝路径。
- app 保留 `LocalModelNativeCrashGuard.memoryPlan` 与 `estimateWorkingSetBytes` 兼容入口，原有运行时调用点不改。
- 保持 `NativeModelEngine` enum 名、runtimeId、预算常数、截断方式、回退条件和原中文错误文本，避免偏离现有偏好/日志数据及启动行为。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，以及 crash guard、Embedding Runtime、内存释放与模型引擎回归。

## 第二十八批执行记录

`NativeModelEngine` 稳定标识及工作集/内存预算策略已迁入 `:agent-model`。app 保留 Android 内存采样、格式上下文上限和原 `NativeMemoryPlan`/估算入口，并将模块决策映射回现有设置对象。预算常数、计算截断、测试影子内存回退、上下文压缩和中文内存不足文案保持原样。

- `:agent-model:testDebugUnitTest` 通过，模块全套 164 项测试通过，包含 4 项新预算策略测试。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app Native Crash Guard、崩溃恢复记录、UI API 投影、Embedding Runtime、内存释放、并发/死锁和 Native Benchmark 七组定向测试共 41 项全部通过。
- 全量 `git diff --check` 仍报告既有的 `AgentTerminalFileToolDispatcher.kt` 文件末尾空行及多处 CRLF 转换提示；这些路径不属于本批，本批相关新旧源文件未发现空白错误。未改 UI、权限、Room schema、应用身份或持久化字段。

## 第二十九批执行范围

把原生模型失败记录值对象及其纯匹配、冷却期和后端标签策略迁入 `:agent-model`。app 继续负责 `SharedPreferences` 生命周期、ApplicationExitInfo 对账、失败计数更新及现有 JSON 编解码。

- 模块直测覆盖冷却期起点回退、严格过期边界、模型哈希/引擎/runtime/backend 匹配，以及跨 app 更新保留同一 native runtime 的 GPU 回退。
- app 原 `LocalModelNativeCrashGuard` API 和 JSON 键、字段、enum 名称、写入时机与崩溃恢复顺序保持不变。
- 只迁移与失败记录自身匹配相关的逻辑，不移动 Android 宿主诊断或重新设计崩溃恢复。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，以及 Native Crash Guard、崩溃恢复和 UI 状态投影回归。

## 第二十九批执行记录

原生模型失败记录值对象、匹配、冷却期和后端标签逻辑已迁入 `:agent-model`。app 仍负责偏好存储、JSON 字段编解码、退出历史对账和失败计数；旧 Crash Guard API 与持久化键值保持不变。

- `:agent-model:testDebugUnitTest` 通过，模块全套 168 项测试通过，包含 4 项失败策略直测。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app 的 Crash Guard 估算、崩溃恢复、UI 状态投影和 Native Benchmark 四组回归共 23 项全部通过。
- 新测试首轮把 `sameNativeRuntime` 规则误解为同时比较 app runtime 前缀。核对原实现后修正了断言，保持“仅同原生 runtime 时跨 app 更新沿用 GPU 回退”的既有语义；生产策略未因测试问题更改。

## 第三十批执行范围

统一本地模型仲裁器和 app 内存释放入口共用的 Android trim 级别分类。`:agent-model` 提供 critical/background 判定，app 保留既有辅助函数名并委托模块；调用时机、临界级别、UI 隐藏识别和释放顺序不变。

- 模块单测覆盖常态、running-low、running-critical、UI-hidden、background 和 complete 级别。
- app 回归验证 `LocalModelMemoryRelief` 的释放策略保持原行为；槽位仲裁器回归继续验证 Embedding、语音和文本的释放顺序。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`、`LocalModelMemoryReliefTest` 与引擎仲裁回归。

## 第三十批执行记录

本地模型的 critical、background 和 UI-hidden trim 级别判定已统一迁入 `:agent-model`。app 的 `isCriticalMemoryTrimLevel` 与 `isBackgroundMemoryTrimLevel` 继续保留原名称并委托模块，`LocalModelMemoryRelief` 的语音先释放、内存复查、文本释放和异常处理未改变。

- `:agent-model:testDebugUnitTest` 通过，模块全套 169 项测试通过，包含 trim policy 直测。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `LocalModelMemoryReliefTest`、`LocalEngineDeadlockAndParityTest`、`LocalEngineHostAdaptersContractTest` 和 `VoiceSessionEngineTest` 共 22 项全部通过。
- Android trim 常量的弃用提示只在保留的 app 释放代码和既有调用处出现，本批策略代码已加定向抑制；未改 UI、权限、引擎释放顺序、Room schema、应用身份或持久化数据。

## 第三十一批执行范围

把 `LocalModelMemoryRelief` 的互斥释放协调器迁入 `:agent-model`。它只依赖 coroutine mutex 和三个宿主回调，app 继续拥有 Android `Context`、设备内存采样、本地引擎仲裁和语音释放实现。原 trim 分类、回调顺序、异常传播和 app 兼容调用保持不变。

- 模块直测覆盖语音先释放、复测后决定文本释放、critical/background/UI-hidden 条件和低优先级释放失败传播。
- app 仅保留 `LocalModelResourceOwner` 和 trim 映射相关回归。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`、模块释放测试，以及 app 内存/引擎/语音回归。

## 第三十一批执行记录

`LocalModelMemoryRelief` 已迁入 `:agent-model`。app 保留 `LocalModelResourceOwner`、Android 内存检查和 `NexoLocalEngines` 接线，模块协调器的 coroutine 互斥、语音先行、压力复测、后台/UI-hidden 条件和异常传播未变。

- `:agent-model:testDebugUnitTest` 通过，模块全套 174 项测试通过，包含迁入的 5 项释放协调器测试。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app 内存释放映射、引擎并发/死锁、宿主契约和语音槽位四组定向回归共 17 项全部通过。
- app 测试保留 1 项 Android 内存与语音 trim 映射回归，模块测试覆盖协调器本身。未改 UI、权限、引擎释放顺序、Room schema、应用身份或持久化数据。

## 第三十二批执行范围

把 `NativeCrashGuardStatus` 只读状态契约迁入 `:agent-model`。app 的 `LocalModelNativeCrashGuard` 继续负责 SharedPreferences、ApplicationExitInfo 和状态聚合，UI 继续使用原包名类型和字段，不改变状态计算、冷却时间或显示文案。

- 模块只提供无 Android、无 Room 的状态值对象及 `hasActiveProtection` 派生属性。
- app Crash Guard 状态聚合和 local-model UI 回归留在 app，验证跨模块类型绑定。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`、Crash Guard/UI 状态回归。

## 第三十二批执行记录

`NativeCrashGuardStatus` 只读状态契约已迁入 `:agent-model`。app 继续聚合并生成该状态，UI 的字段读取、保护状态派生和原包名调用保持兼容。

- `:agent-model:testDebugUnitTest` 通过，模块全套 174 项测试通过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app Crash Guard 估算、崩溃恢复、UI 状态投影和本地模型基础 UI 两组回归共 35 项全部通过。
- 未改 UI 布局、状态文案、权限、崩溃记录字段、Room schema、应用身份或持久化数据。

## 第三十三批执行范围

把原生模型尝试记录 `NativeAttempt` 迁入 `:agent-model`。该契约只包含模型哈希、引擎、后端、阶段、时间、runtimeId、宿主进程和 attemptId，并保留 JSON 字段、签名格式和后端标签格式。app 继续负责当前 `BuildConfig` runtimeId 的生成、SharedPreferences 读写和 `NativeAttemptLease` 生命周期。

- 模块直测覆盖签名隔离、后端标签、JSON 字段和 Unicode/空宿主字段兼容。
- app 所有创建点显式传入当前 runtimeId，避免模块反向依赖 app 的 BuildConfig。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，以及 Native Crash Guard/恢复、UI 状态和本地引擎并发回归。

## 第三十三批执行记录

原生模型 `NativeAttempt` 数据契约已迁入 `:agent-model`。app 的 Crash Guard 在创建尝试时显式注入当前 app/native runtimeId，继续负责 lease、JSON 偏好存储和退出对账；尝试签名、JSON 键、后端标签、宿主进程 pair 和恢复匹配保持兼容。

- `:agent-model:testDebugUnitTest` 通过，模块全套 177 项测试通过，包含 3 项尝试契约测试。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app Native Crash Guard、崩溃恢复、UI 状态、引擎并发/死锁和语音槽位五组定向回归共 33 项全部通过。
- 未改变 BuildConfig runtimeId 内容、持久化 JSON、引擎启动、UI、权限、Room schema、应用身份或历史数据兼容。

## 第三十四批执行范围

把下载完成后的本地模型运行时支持判定及 `NONE`/`REGISTER_ONLY`/`START` 决策迁入 `:agent-model`。策略仅使用 `LocalModelFormat`、`LocalModelRuntimeSettings.autoConnect`、用户显式 start-after-download 和聊天支持标志。app/UI 保留 `supportsBuiltInRuntime`、`localModelLaunchDecision` 和 enum 名称转发，继续执行注册、启动及提示动作。

- 模块直测覆盖三类内置文本格式、非内置格式、空格式/设置、Embedding 非聊天能力、autoStart 与 autoConnect 分离、显式启动优先级。
- 不改界面调用、提示文案、导航或下载完成处理时序。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`、`LocalModelLaunchDecisionTest` 和本地模型 UI 基础回归。

## 第三十四批执行记录

下载后的本地模型运行时支持判定和启动决策已迁入 `:agent-model`。app 保留原格式扩展、决策函数和 enum 名称桥接，`LocalModelsScreen` 仍执行原启动、注册和提示动作。

- `:agent-model:testDebugUnitTest` 通过，模块全套 180 项测试通过，包含 3 项模块策略测试。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `LocalModelLaunchDecisionTest`、`LocalModelFoundationTest`、`LocalModelCatalogPolicyTest` 和 `LocalModelNativeCrashGuardTest` 共 23 项全部通过。
- 首轮两次 app 编译因兼容桥接符号命名空间冲突失败，已通过将新策略移入独立 `policy` 子包并添加显式 import alias 修复。决策行为未改，UI 文件未改。

## 第三十五批执行范围

把 Native Crash Guard 的后端名称归一策略迁入 `:agent-model`。app 继续保留 `normalizeBackend` 私有入口并委托模块；输入 trim、大小写折叠、NPU/GPU/CPU 识别优先级、未知回退值和持久化标签保持原样。

- 模块直测覆盖大小写、空白、Hexagon/QNN/NPU、OpenCL/GPU、CPU 前缀、未知和空字符串。
- app 崩溃恢复回归验证归一后的 backend 仍匹配既有失败记录。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`、Native Crash Recovery 与 Crash Guard 状态回归。

## 第三十五批执行记录

原生后端名称归一策略已迁入 `:agent-model`，app `LocalModelNativeCrashGuard.normalizeBackend` 保留原入口并委托模块。trim/lowercase、NPU 优先于 GPU、CPU 前缀保留、未知字符串和空字符串回退均未改变。

- `:agent-model:testDebugUnitTest` 通过，模块全套 182 项测试通过，包含 2 项归一策略测试。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app Native Crash Recovery、Crash Guard 和 UI 状态三组定向回归共 19 项全部通过。
- 未更改崩溃 JSON、backend 归属、GPU 回退策略、UI、权限、Room schema、应用身份或持久化数据。

## 第三十六批执行范围

把运行指标持久化实体和 DAO 从 app 拆到独立 `:metrics-store`，该模块只依赖 `:run-metrics`、Room 注解和协程 API。`:run-metrics` 保持不依赖 Room 数据实现，`:metrics-store` 不反向引用 app。app 继续组装 `NexoMetricsDatabase`，负责数据库访问登记、文件名、版本和迁移。

- 迁移运行指标实体、查询投影、`AgentMetricsDao` 及运行阶段样本实体。app 保留数据库实例管理和 `AgentMetricsDatabase` 兼容别名。
- 不修改表名、列名、索引、外键、数据库版本、迁移 SQL、schema 文件、UI 或持久化行为。
- 验收运行 `:metrics-store:compileDebugKotlin`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并运行指标数据库迁移、存储、导出、运行阶段和展示投影测试。

## 第三十六批执行记录

运行指标实体、DAO 和 `RuntimePhaseSample` 已迁入 `:metrics-store`。app 继续创建 `NexoMetricsDatabase`，保留原来的访问登记、数据库名与版本、迁移和写入生命周期。原 app 包下 `AgentMetricsDatabase` 作为兼容别名保留，数据库调用点无需改动。

- `:metrics-store:compileDebugKotlin`、`checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。app Room KSP 成功处理跨模块实体和 DAO。
- `:run-metrics:testDebugUnitTest` 成功且为 `UP-TO-DATE`。`:metrics-store:testDebugUnitTest` 没有测试源，真实 Room 集成由 app 测试覆盖。
- app 指标数据库、迁移、写入、导出、运行阶段和展示投影 13 个测试类共 69 项全部通过。
- Room schema 文件没有变化。表名、列、索引、外键、数据库版本、迁移 SQL、应用身份、用户界面和持久化字段保持不变。
- 编译输出仓库已有的指标页多余非空断言警告、测试 SQLite 注解弃用提示和 WorkManager manifest 提示。本批没有修改这些位置。

## 第三十七批执行范围

继续把 `NexoMetricsDatabase` 使用的本地模型指标实体、聚合行和 DAO 迁入 `:metrics-store`。app 保留 `LocalModelMetricsDatabase` 的数据库访问包装和 repository 映射。数据库实例、访问登记、表结构及 SQL 不变。

- 模块公开 Room 实体和 DAO 类型供 app 数据库及 repository 使用，不移动数据记录、清理策略和指标投影。
- 验收运行 `:metrics-store:compileDebugKotlin`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和本地模型指标数据库/检查点/运行时统计回归。

## 第三十七批执行记录

本地模型指标样本实体、聚合查询行和 `LocalModelMetricsDao` 已迁入 `:metrics-store`。app 的 `LocalModelMetricsDatabase` 继续提供原有数据库访问包装，repository 转换、写入和保留策略未移动。

- `:metrics-store:compileDebugKotlin`、`checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过，app Room KSP 成功处理跨模块实体和 DAO。
- app 本地模型指标数据库、检查点、统计、运行阶段、迁移与导出七个测试类共 26 项全部通过。
- Room schema 文件没有变化。数据库访问登记、文件名、版本、迁移、表结构、持久化行为和 UI 均保持不变。

## 第三十八批执行范围

把 Room 指标实体到 `:run-metrics` 读模型的映射迁入 `:metrics-store`，覆盖运行记录、trace、模型、子任务、请求、详情和概览。app 的指标查询与导出继续调用原扩展函数名，不改变输出字段或排序行为。

- 为映射和详情中的阶段排序增加模块直接测试。
- 验收运行 `:metrics-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，以及 app 指标查询、导出、迁移和阶段指标回归。

## 第三十八批执行记录

Room 指标实体到 `:run-metrics` 读模型的映射已迁入 `:metrics-store`，包括运行、trace、模型、子任务、请求、详情和概览投影。app 继续通过原扩展函数调用，字段、排序及数据库写入行为未变。

- `:metrics-store:testDebugUnitTest` 通过，映射与阶段排序的 2 项模块测试全部通过。
- `checkNexoArchitecture`、`:agent-run:testDebugUnitTest` 和 `:app:compileDebugKotlin` 通过。
- app 指标查询、导出、迁移、阶段指标及页面回归 7 个测试类共 28 项全部通过。
- Room schema 文件没有变化。
- 初次公共编译门禁发现 `WorkflowInstructions` 对象内扩展成员在嵌套 lambda 中触发 Kotlin 编译器错误。已将其改为显式接收 `StringBuilder` 的私有函数，输出内容保持一致，随后公共门禁通过。

## 第三十九批执行范围

将本地模型运行快照的互斥发布、启动尝试跟踪和生成结束恢复从 `LocalModelRepository` 移入现有 `:agent-model`。app Agent 应用层负责构造状态协调器并桥接 `AgentRunCancelledException`，引擎管理器及状态读取端改用宿主；数据仓储不再持有运行状态，也不反向依赖 Agent。

- `:application-api` 已有的运行状态、快照类型继续作为跨模块契约。
- 不迁移模型目录、文件/Room/偏好读写、引擎启动停止、IPC、进程管理或用户可见状态文本。
- 模块直测覆盖失败/取消传播、仅匹配当前模型实例的生成完成投影、并发启动令牌隔离；app 保留原运行时启动回归测试并验证自定义取消异常适配。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和 `LocalModelRuntimeStartupTest`。

## 第三十九批执行记录

本地模型运行状态协调器已迁入 `:agent-model`。app 的 `LocalModelRuntimeStateHost` 持有状态协调器实例，并把 app 的 `AgentRunCancelledException` 映射为停止状态。各引擎管理器、应用服务及指标/控制状态读取点已切换到该宿主。`LocalModelRepository` 不再持有运行快照流或状态机，模型数据、描述符和文件能力仍由仓储管理。

- `:agent-model:testDebugUnitTest` 全部 185 项通过，包含新增协调器直测 3 项。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app 的启动状态、引擎宿主契约、并发/死锁和原生崩溃恢复 4 个测试类共 24 项通过。
- 迁移过程中首次把协调器直接接入 data 包，触发 data 到 Agent 依赖门禁。随后改由 app Agent 宿主组装，移除 data 包中的状态机并通过架构检查。
- 未更改运行状态值、异常传播、状态文字、引擎生命周期、用户界面、Room schema、应用身份或持久化格式。

## 第四十批执行范围

将本地模型指标样本/汇总模型、Room 行映射、写入保留上限及查询/清理仓储实现迁入现有 `:metrics-store`。app 保留 `NexoMetricsDatabase` 组装，并提供 DAO 工厂适配；既有 `LocalModelMetricsStore` 与指标 DTO 的 app 包名继续通过薄适配和类型别名兼容。

- 不改表名、列名、索引、查询 SQL、复合 sampleId 算法、保留上限 50,000 或 UI 调用。
- 模块直测覆盖样本身份和指标字段映射；app 回归运行指标数据库、检查点和导出测试。
- 验收运行 `:metrics-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与对应 app 回归测试。

## 第四十批执行记录

本地模型指标的样本/汇总类型、Room 行映射、写入、保留上限和查询/清理实现已迁入 `:metrics-store`。app 的 `LocalModelMetricsStore` 继续保留原包名和 Context 接口，并在宿主层把 `NexoMetricsDatabase` 的 DAO 传给模块实现。指标类型继续通过原 `io.github.mangi.nexo.agent.runtime` 包提供给现有 UI 与导出调用点。

- `:metrics-store:testDebugUnitTest` 新增的 3 项身份、映射和聚合测试全部通过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，指标存储模块未依赖 Android Context 或 app/Agent 实现。
- app 本地指标数据库、检查点和运行指标导出 3 个测试类共 14 项全部通过。
- Room schema 未变化。sampleId 算法、50,000 条保留上限、查询限额、运行记录映射及 UI 调用保持不变。

## 第四十一批执行范围

把本地文本模型的注册/启动顺序、过期并发启动取消和显式设为主模型协调迁入 `:agent-model`。协调器只依赖 `:application-api` 中的模型记录/运行时类型，并通过 app 注入的回调调用仓储和实际引擎装载。app 的 `LocalModelApplicationService` 保留既有入口并继续提供设置修订号、注册、主模型持久化和引擎装载能力。

- 维持注册先于装载、启动票据检查位于实际装载回调前、设为主模型前读取选择修订号，以及已注册内置模型不重复注册的顺序。
- 不迁移 Context、设置/仓储访问、引擎仲裁、Speech/Embedding 能力、UI 调用或状态宿主；不更改现有 `automatic` 参数到装载回调的行为。
- 模块直测覆盖顺序、过期并发启动、已注册模型提升及未注册模型先注册再提升。app 保留本地模型选择回归。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和 `UnifiedModelPickerAndLocalPolicyTest`。

## 第四十一批执行记录

本地文本模型注册/启动顺序、过期启动票据检查和显式主模型选择协调已迁入 `:agent-model`。app `LocalModelApplicationService` 保留原调用入口，并继续注入数据仓储回调、设置选择修订号及实际引擎装载。旧服务的默认引擎路径仍在启动装载前读取 `LocalModelRuntimeStateHost`，未改动本地模型状态宿主接线。

- 模块协调器直测 4 项通过，覆盖注册顺序与 `automatic` 参数既有传递行为、并发过期启动取消、已绑定内置模型跳过重复注册，以及未注册模型先注册再提升。
- `:agent-model:testDebugUnitTest` 全部 189 项通过，`checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `UnifiedModelPickerAndLocalPolicyTest` 全部 4 项通过。
- 首轮模块测试编译发现测试使用 JUnit 同步断言包装挂起调用。仅调整测试中的取消捕获方式后，完整模块测试、架构门禁及 app 编译通过。
- 未改 UI、主模型选择持久化接口、引擎启动顺序、Room schema、应用身份或用户数据格式。

## 第四十二批执行范围

把本地隔离引擎停止时的宿主 PID 捕获和最终回收协调迁入 `:agent-model`。app 继续注入当前宿主 PID 查询、`LocalInferenceScheduling` 包围的引擎停止回调（包含现有 IO dispatcher 与 5 秒超时），以及 `LocalHostProcessReaper`。模块负责在成功、失败和取消路径上执行与当前相同的 PID 比较和 `NonCancellable` 清理。

- 保持先捕获 PID、执行停止、再读取当前 PID 的顺序；失败/取消时优先回收已捕获 PID，成功时仅在 PID 未变化时回收。
- 不改变停止超时、IO 调度、引擎互斥 lease、异常传播、进程身份或 UI。
- 模块直测覆盖成功且 PID 不变/改变、失败或取消时回收和异常传播。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并运行本地模型运行时启动/仲裁回归。

## 第四十二批执行记录

本地隔离引擎停止的 PID 捕获及停止后的宿主回收协调已迁入 `:agent-model`。app 保留当前宿主查询、`LocalInferenceScheduling` lease、IO dispatcher、5 秒停止超时和 guarded process reaper 的接线。成功停止仍只回收 PID 未变化的进程，失败/取消仍尝试回收停止开始时捕获的 PID，并原样传播停止异常。

- `LocalEngineStopCoordinator` 的 4 项模块测试全部通过，覆盖成功且 PID 未变化、成功时宿主已更换、停止失败及取消清理。
- `:agent-model:testDebugUnitTest` 全部 193 项通过，`checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app 本地运行状态启动、引擎并发/死锁和宿主契约 3 个回归类共 11 项全部通过。
- 未改 UI、引擎选择和超时、IPC/进程身份规则、Room schema、应用身份或用户数据格式。

## 第四十三批执行范围

把有序模型候选选择器和能力拒绝策略整体迁入 `:agent-model`，并将候选用途枚举提升为 `:application-api` 跨模块契约。app 保留原包名下的薄适配器，把 `AgentModelClient.ModelConfig` 与 `ContextBudgetPolicy` 投影为模块的最小能力值对象，持久化候选设置、配置装配和现有调用点继续留在 app。

- 保持 primary 优先、候选来源/优先级排序、同 provider/model 去重、输入顺序选择和配置身份去重语义。
- 保持 disabled、unauthorized、purpose、tools、vision、最小窗口和可用输入 token 限额的拒绝顺序及既有 reason 字符串。
- 候选用途枚举仍使用原序列化条目名称；app 旧包通过类型别名保留引用兼容。
- 模块直测路由排序、能力拒绝、上下文预算与 dedup；app 路由测试验证 DataStore 持久化和 RuntimeConfig 集成。
- 验收运行 `:agent-model:testDebugUnitTest`、`:application-api:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和 `ModelCandidateRoutingTest`。

## 第四十三批执行记录

模型候选排序、输入顺序选择、能力拒绝及拒绝原因已迁入 `:agent-model`。候选用途枚举提升为 `:application-api` 契约。app 原包保留薄类型别名与适配器，将 `AgentModelClient.ModelConfig` 和既有 `ContextBudgetPolicy` 转换为模块能力值对象，运行配置构造、候选设置持久化和调用点保持原样。

- `:agent-model:testDebugUnitTest` 全部 197 项通过，`:application-api:testDebugUnitTest` 通过。
- `checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。
- app `ModelCandidateRoutingTest` 全部 5 项通过，覆盖配置持久化往返及 RuntimeConfig 路由。
- 首轮模块测试夹具把模型能力误设为候选强制能力，导致排序测试预期错误。修正夹具后模块全套与公共门禁通过，生产拒绝顺序和 reason 未改。
- 候选用途枚举的 JSON wire 名称保持不变。未改 UI、模型候选设置持久化结构、路由优先级、Room schema、应用身份或用户数据格式。

## 第四十四批执行范围

把可序列化的 `ModelCandidateBinding` 与 `ModelCandidateSettings` 契约及其标准化行为迁入 `:application-api`。app 的 `data.model` 包保留内部类型别名，既有 `migrateGlobalModelOrder` 存储升级 helper 留在 app，以免把应用迁移策略放入 API 模块。

- 保持序列化字段名、枚举 wire 名、默认值、绑定校验、最大候选数 16、最大 context window 10,000,000、优先级边界 10,000 和 global-order 标准化逻辑。
- 模块测试验证标准化、去重/重排与现存 JSON 字段/枚举名称，app 回归验证旧包兼容和设置升级路径。
- 不改 DataStore key/serializer 调用、持久化内容、UI、路由结果或应用身份。
- 验收运行 `:application-api:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 与候选路由/迁移 app 回归。

## 第四十四批执行记录

`ModelCandidatePurpose`、`ModelCandidateBinding` 和 `ModelCandidateSettings` 的序列化契约及标准化已迁入 `:application-api`。app `data.model` 包通过内部类型别名保留旧引用，`migrateGlobalModelOrder` 仍由 app 存储层执行。候选数量、字段名、默认值、global-order 转换和序列化条目保持原样。

- `:application-api:testDebugUnitTest` 全部 39 项通过，新增的契约与序列化回归 3 项通过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `ModelCandidateRoutingTest` 和 `ModelRoleRouterTest` 共 11 项通过，覆盖 DataStore 候选持久化、旧池迁移及路由调用。
- 未改 DataStore key/serializer 调用、候选持久化 JSON、UI、路由优先级、Room schema、应用身份或用户数据格式。

## 第四十五批执行范围

把上下文 token 预算计算、文本/图片/JSON 消息估算、紧缩判断、超长工具结果降级及摘要分块算法迁入 `:agent-model`。app 的 `ContextBudgetPolicy` 保留原入口，注入 `AgentRuntimeLimitsStore` 当前阈值，并把 `AgentModelClient.ConversationMessage` 与 `AgentConversationCodec` 适配到模块的纯转换回调。

- 保持 token 预算公式、默认窗口 128,000、图像估值、JSON image payload 忽略、工具结果 head/tail 与摘要、消息稳定引用和 UTF-16 surrogate 安全切块规则。
- 不搬迁 `AgentRuntimeLimitsStore`、会话模型类型、Agent codec、压缩/摘要编排和数据持久化。
- 模块直测预算边界、消息估算、工具降级、摘要分块及 Unicode 边界；app 现有上下文压缩/恢复测试验证兼容入口和限额设置集成。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，以及 `ContextBudgetPolicyTest`、Agent 上下文压缩/恢复回归。

## 第四十五批执行记录

上下文预算计算、JSON 文本/图片估算、紧缩判定、长工具结果降级、摘要分块和稳定消息引用算法已迁入 `:agent-model`。app 兼容入口继续读取 `AgentRuntimeLimitsStore` 当前压缩阈值，并以 `AgentConversationCodec` 转换原会话消息。摘要编排、持久化和运行限额存储仍归 app。

- `:agent-model:testDebugUnitTest` 全部 202 项通过，其中新增策略直测 5 项通过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `ContextBudgetPolicyTest`、`AgentContextCompactionTest`、`AgentContextRecoveryTest` 和 `AgentRuntimeLimitsStoreTest` 共 62 项全部通过。
- 未改压缩预算公式、上下文摘要内容、运行限额设置、会话持久化、UI、Room schema、应用身份或用户数据格式。

## 第四十六批执行范围

把聊天历史的设备本地隐私归属/投影规则迁入 `:agent-model`。模块接受无 app 依赖的消息归属元数据与旧消息隐私回调，计算应从云端投影排除或在嵌入式快照中标记为本地的历史索引。app 保留原 `ChatHistoryPrivacy` 和 `AuxiliaryHistoryPrivacy` 入口，负责读取 `ConversationMessage`、解析旧文本/附件限制并对快照消息执行过滤或 `onDeviceOnly` 标记。

- 保持 historyRunId、user message ID、supplement、context summary、旧消息保守限制以及 restricted turn 后续非用户事件的既有分组行为。
- 保持云端投影删除范围、嵌入式 checkpoint 的标记范围及 history/journal 恢复时按 run ID、message ID 和匿名消息回填本地标记的行为。
- 不改敏感工具数据的记录/脱敏策略、模型请求发送顺序、持久化 transcript、UI 或外发策略。
- 模块测试覆盖显式本地/云端消息、旧 user 限制、supplement 归属、摘要归属、后续事件投影和嵌入式标记；app 回归运行 conversation privacy、checkpoint、runtime history 和 `RunDataBoundaryTest`。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和上述 app 回归。

## 第四十六批执行记录

聊天历史的 turn 隐私归属及本地投影策略已迁入 `:agent-model`。app 恢复原 `ChatHistoryPrivacy` 包作为兼容适配，继续将 `ConversationMessage` 和旧消息内容限制解析结果投影为模块契约，并负责云端过滤、嵌入式快照标记及 journal 到压缩历史的本地标记恢复。没有更改本地保存的 transcript、敏感工具数据处理、请求发送顺序或界面。

- `:agent-model:testDebugUnitTest` 全部 206 项通过，新增投影测试 4 项通过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app 的 `AgentContextCompactionTest`、`ChatHistoryPrivacyAdapterTest`、`AgentConversationStoreTest`、`AgentRuntimeHistoryReducerTest` 和 `RunDataBoundaryTest` 共 76 项全部通过。新增适配测试验证旧文本限制、显式云端标记优先级和 journal 恢复。
- Room schema、持久化格式、UI、应用身份和历史隐私规则保持不变。第十九批关联的既有工作流回归风险仍未在本批复测，继续按计划跟踪。

## 第四十七批执行范围

把本地模型原生崩溃后的纯保护决策迁入 `:agent-model`。模块根据当前 `NativeAttempt`、已持久化的 `NativeModelFailure` 列表和当前时间，判断 GPU 是否强制回退 CPU、自动启动是否应阻断，以及最近自动阻断提示。app 继续拥有 SharedPreferences 日志、Android 进程退出记录分类、运行库版本、时钟和 attempt 生命周期。

- 保持 GPU 回退可跨 app 更新但仅匹配相同原生运行库，自动启动阻断继续要求模型、后端和当前运行库匹配且在 24 小时冷却期内连续失败至少两次。
- 保持最近阻断原因的后端选择、展示字符串、时间选择顺序及旧记录时间兼容。
- 模块测试覆盖 GPU 回退、不同模型/引擎/后端/原生运行库、失败次数和冷却期；app 回归覆盖崩溃日志读写、系统退出分类、恢复及 UI 状态。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和原生崩溃保护相关 app 测试。

## 第四十七批执行记录

本地模型原生失败的纯保护决策已迁入 `:agent-model`。模块负责相同原生运行库条件下的跨 app 更新 GPU 回退、匹配具体模型/后端/运行库且达到失败次数门槛后的自动启动阻断，以及最近阻断提示。app `LocalModelNativeCrashGuard` 继续负责 SharedPreferences 崩溃记录、系统退出关联、时钟和当前运行库身份，并通过模块策略获取决策结果。

- `:agent-model:testDebugUnitTest` 全部 209 项通过，新增策略测试 3 项通过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `LocalModelNativeCrashGuardTest`、`LocalModelNativeCrashRecoveryTest`、`LocalModelCrashGuardUiApiTest` 和 `LocalEngineDeadlockAndParityTest` 共 25 项全部通过。
- 首轮模块测试的原生版本更换夹具误把 caller runtime 与已记录 failure runtime 混为一谈。根据现有策略修正夹具后重跑全套模块测试及公共门禁，全部通过，生产逻辑未因该夹具错误改变。
- 24 小时冷却、旧日志兼容、原生运行库身份比较和崩溃提示文字保持原样。未改 Android 退出分类、SharedPreferences 格式、UI、模型行为、Room schema、应用身份或持久化数据。

## 第四十八批执行范围

新建 `:media-store` Android 库，把独立文件型 `MediaArtifactStore` 实现从 app 移入。app 与模块继续使用原 `io.github.mangi.nexo.storage` 包名，避免修改现有调用导入。模块不依赖 app、Agent、Room 或 UI，仅使用 Android `Context` 和 Java 文件系统。

- 保持 `media_artifacts` 目录名、`nexo-media://` 引用协议、SHA-256 命名、原子落盘、扩展名标准化、图片去重、读取统计和路径穿越校验。
- 把直接覆盖媒体存储的 Robolectric 测试迁入模块；app 保留 conversation-to-database 的集成测试。
- 更新 Gradle 模块登记与架构门禁，并把 `:media-store:testDebugUnitTest` 加入常规基线测试。
- 验收运行模块单测、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和 app 会话存储/媒体持久化回归。

## 第四十八批执行记录

已创建 `:media-store` 并迁移 `MediaArtifactStore`。模块只依赖 Android SDK，保存原包名及调用签名。媒体存储直接测试移至模块，app 保留图片外部化后写入会话数据库并从存储恢复的集成测试。为了允许 app 跨模块调用，存储对象提升为公开入口；只供测试清理目录的方法仍为模块内部方法。其他 app 测试改为清理自己的临时目录，不暴露生产删除接口。

- `:media-store:testDebugUnitTest` 两项测试全部通过，覆盖内容寻址去重、精确读回、URI 原样保留和路径穿越拒绝。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。编译输出两项既有 Kotlin 警告，分别位于 `CrossModelHistoryAdapter.kt` 和 `NexoRegionImageLoader.kt`，不在本批迁移文件中。
- app `MediaArtifactPersistenceIntegrationTest` 与 `AgentConversationStoreTest` 共 27 项全部通过。
- 首轮模块 Robolectric 测试缺少项目其他测试模块使用的 JDK `--add-opens` 配置。采用现有仓库配置后，模块全测通过。
- 媒体目录、URI 协议、内容哈希、图片序列化格式及 UI 均未更改。Room schema、应用身份和用户数据保持不变。

## 第四十九批执行范围

把壁纸文件导入与本地路径解析实现 `ChatWallpaperStorage` 从 app 移入已有 `:media-store`。继续保留原 `io.github.mangi.nexo.data.repository` 包名与公开 API，壁纸选择、设置持久化、渲染和现有界面调用留在 app。

- 保持 `filesDir/wallpapers/` 路径、`file://` URI、24 MiB 文件上限、扩展名识别、动画类型判断、视频拒绝、空文件拒绝及旧文件清理行为。
- 将纯存储行为的 Robolectric 覆盖放入 `:media-store`，验证导入字节、文件类型、超限和视频拒绝、清理范围及本地文件解析。
- 不改变壁纸设置字段、已有文件路径、界面、动画呈现、导航或持久化数据。
- 验收运行 `:media-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，以及 app 媒体持久化与壁纸解析回归测试。

## 第四十九批执行记录

`ChatWallpaperStorage` 已从 app 移入 `:media-store`，保留原 `io.github.mangi.nexo.data.repository` 包名、`filesDir/wallpapers/` 目录和原有公开签名。界面仍负责选择预期壁纸类型，设置存储与壁纸渲染留在 app。模块新增协程 Android 依赖和三个 Robolectric 测试，覆盖导入内容、MIME/动画类型、旧文件清理范围、视频/空文件/超限拒绝及本地路径解析。

- `:media-store:testDebugUnitTest` 五项通过，其中本批新增三项。
- `checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。
- app `MediaArtifactPersistenceIntegrationTest`、`AgentRunArchiveStoreTest`、`AgentConversationStoreTest` 和 `ChatWallpaperAndClockTest` 共 39 项通过。
- 首轮新增超限测试发现原实现会在输出流仍打开时删除半成品。将失败清理延至输入/输出流关闭之后，并重跑模块全测、架构门禁、app 编译及回归。
- 媒体/壁纸 URI、私有目录、类型识别、大小上限和用户界面未变。未更改 Room schema、应用身份或持久化设置格式。

## 第五十批执行范围

把纯文件型 MNN 模型包校验与操作 `MnnModelPackage` 迁入现有 `:agent-model`。保留 `io.github.mangi.nexo.agent.model.mnn` 包名，供本地模型仓储、运行管理器和语音模型导入流程继续使用。

- 保持模型目录必需文件、config 引用路径校验、ZIP 解包安全边界、条目/字节上限、模型根目录探测、目录大小和 SHA-256 算法。
- 将现有 `MnnModelPackageTest` 移至模块，直接验证运行时文件完整性、视觉文件探测、嵌套 ZIP 解包、确定性哈希及 Zip Slip 拒绝。
- 模块不依赖 app、Android Context、UI、WorkManager 或数据库。跨模块调用只把原内部对象提升为公开 API，成员和行为保持不变。
- 验收运行 `:agent-model:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，以及 app 本地模型导入/目录与语音模型打包回归。

## 第五十批执行记录

`MnnModelPackage` 及其原有单元测试已迁入 `:agent-model`，调用包名保持不变。模块负责 MNN 包目录验证、配置中的包内路径检查、ZIP 安全解包、根目录发现、文件大小汇总、相对路径与内容组合 SHA-256 以及目录复制。app 的本地模型仓储、MNN 运行管理器和语音包流程通过同一包名继续调用。

- `:agent-model:testDebugUnitTest` 全套通过，包含迁入的 MNN 包测试 4 项。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过。
- app `SpeechModelPackageTest`、`LocalModelFoundationTest` 和 `LocalModelCatalogPolicyTest` 共 24 项，其中 23 项通过，语音测试中的 1 项按原有环境前置条件跳过。
- 只将对象从模块内部可见提升为模块公共入口。模型文件名、配置字段、ZIP 条目/解压限制、哈希算法和调用行为没有更改。

## 第五十一批执行范围

新建 `:core-store`，迁移不依赖 app 领域类型的共享 Room 持久化契约，包括分块文本实体/DAO/输入流、技能注册实体/DAO、凭据库实体/DAO，以及角色卡和用户 persona 实体/DAO。`NexoCoreDatabase` 仍由 app 组装并注册这些表，既有事务、数据库文件、schema 版本与迁移留在 app。

- 保持原 `io.github.mangi.nexo.data.db` 包名、实体字段和 Room 注解、表名/列名/索引、SQL 查询及 chunk reference 格式。
- 新模块只依赖 Room、Kotlin 序列化和 Android 数据库 API，不依赖 app、Agent、UI 或备份实现。仅把 app 需直接使用的实体/DAO 提升为公开类型。
- 模块单测直测分块写入、代理对安全、UTF-8 流式读取、短文本内联和损坏块拒绝。app 保留真实 Room、角色卡、技能注册、凭据库及备份集成回归。
- 将 `:core-store` 登记到 app 依赖、精确模块依赖策略和常规基线测试。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和目标 app Room/角色卡/技能/凭据库/备份回归。

## 第五十一批执行记录

已创建 `:core-store`，迁入分块文本 Room 实体/DAO/输入流、技能注册实体/DAO、凭据库实体/DAO，以及角色卡/persona 实体和 DAO。所有类保留 `io.github.mangi.nexo.data.db` 包名。app `NexoCoreDatabase` 保持 Room 数据库组装、实体登记、版本 6 与迁移 1→6 不变。角色卡业务仓储、技能运行逻辑、凭据加密/管理和备份实现仍在 app。

- `:core-store:testDebugUnitTest` 两项分块存储测试通过，覆盖 UTF-16 代理对安全切块、UTF-8 流式读回、内联短文本、损坏块拒绝。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，Room KSP 处理跨模块 DAO/实体成功。
- app `ChunkedTextInputStreamTest`、`CharacterRepositoryTest`、`SkillRecoveryJournalTest`、`DatabaseRegistryAndConsolidationTest` 和 `NexoFullBackupArchiveTest` 共 35 项通过。
- 首轮回归暴露 `DatabaseRegistryAndConsolidationTest` 把 core schema 版本硬编码为 5，与仓库现有 `CORE_DB_VERSION = 6` 及 MIGRATION_5_6 不一致。已将该过时测试期望更新为 6，并重跑整组回归。生产 schema 和迁移未改动。
- 首轮模块测试的夹具类型推断和 JUnit suspend 测试返回类型问题已在测试代码内修正。数据库文件数、版本、schema、表名/列名、SQL、分块引用格式和用户数据均保持不变。

## 第五十二批执行范围

把纯 Room 项目存储契约 `ProjectEntity`、`ProjectSubjectBindingEntity` 和 `ProjectDao` 从 app 移入 `:core-store`，并将其使用的独立初始化回执实体 `BranchSetupReceiptEntity` 一同归入模块。继续保留各自原包名，app 的 `NexoCoreDatabase` 和项目业务仓储无需更改类型导入。

- 保持 `projects` 与 `project_subject_bindings` 表字段、索引、外键级联、SQL、Flow/挂起查询和写入行为。
- 将仅供 app 领域层使用的 `ProjectSubjectBindingEntity.toModel()` 留在 app 的 `ProjectModels.kt`，模块不依赖 `ProjectSubjectBinding` 应用模型。
- 使用既有 `ProjectRepositoryTest`、`ProjectWorkspaceTest`、数据库 schema/索引及核心数据库回归验证集成。
- 不改数据库版本、schema 导出、项目目录格式、SAF 授权、UI 或项目绑定行为。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和项目/数据库 app 回归测试。

## 第五十二批执行记录

`ProjectEntity`、`ProjectSubjectBindingEntity` 与 `ProjectDao` 已迁入 `:core-store`，保留 `io.github.mangi.nexo.fork.projects` 包名。作为该 DAO 的纯数据依赖，`BranchSetupReceiptEntity` 也迁入模块并保留 `io.github.mangi.nexo.data.db` 包名。领域层 `ProjectSubjectBinding` 的转换继续由 app 的 `ProjectEntityMapping` 提供。项目仓储、文件工作区、SAF 访问和 `NexoCoreDatabase` 组装继续在 app。

- `:core-store:testDebugUnitTest` 全部通过。
- `checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，KSP 正确处理项目表之间的模块内外键关系。
- app `ProjectRepositoryTest`、`ProjectWorkspaceTest` 与 `DatabaseRegistryAndConsolidationTest` 共 23 项全部通过。
- 首轮编译发现 Project DAO 依赖的初始化回执实体仍留在 app。将该纯 Room 实体一并迁入后，模块单测、架构门禁、app 编译和目标回归均通过。
- 项目表与绑定表结构、索引、外键删除策略、SQL、文件目录身份、备份格式和 UI 均未更改。数据库版本及迁移保持不变。

## 第五十三批执行范围

把 `RuntimeResultEntity`、归档运行/事件实体、进行中运行/事件实体、相关读模型，以及 `RuntimeRunDao` 从 app 移入 `:core-store`。app 保留 `NexoRunDatabase` 组装、Room 文件/版本管理、执行服务、运行生命周期、审批与 IPC 协调。

- 保持原 `io.github.mangi.nexo.data.db` 包名、所有运行/归档表字段、索引、外键、SQL、排序/分页与跨表事务行为。
- 继续使用 `:core-store` 的分块文本实体/DAO，保持 reference 格式、文本写入和恢复行为。
- 不迁移 app 内运行结果数据类、控制器、审批审计实体或运行数据库单例。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和运行结果存储、归档、检查点、pending 输入/恢复回归。

## 第五十三批执行记录

运行结果、归档运行、进行中运行及事件的 Room 实体、关系读模型和 `RuntimeRunDao` 已迁入 `:core-store`，继续保留 `io.github.mangi.nexo.data.db` 包名。`NexoRunDatabase` 仍在 app 组装和注册这些实体。运行/归档生命周期、pending 结果恢复、审批与 IPC 协调均未迁移。

- 将被 app 的 Room 数据库和运行业务层跨模块引用的实体、读模型及 DAO 公开。DAO 继续继承现有 `ChunkedTextDao`，分块引用格式和读写流程未修改。
- `:core-store:testDebugUnitTest` 两项测试通过，`checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。Room KSP 成功处理跨模块实体、关系和 DAO。
- app 运行结果、归档、checkpoint、历史归约、pending 恢复、暂停 wire 和数据库集成九组测试共 140 项全部通过，无失败、错误或跳过。
- app schema 文件无改动。数据库文件名、版本、表字段、索引、外键、SQL 和事务实现保持不变。未改 UI、应用身份和用户数据。
- 当前工作树 `app/src/main` 有 1,822 个 Kotlin 文件，共 425,590 行。该统计包含本拆分以外的既有未提交改动，文件规模仅作跟踪参考。
## 第五十四批执行范围

把 app `NexoRunDatabase.kt` 中的审批审计实体、审计迁移标记实体、待审批实体及其 DAO 契约迁入 `:core-store`，保留 `io.github.mangi.nexo.storage` 包名。app 继续拥有 `NexoRunDatabase` 组装、数据库文件与版本、访问登记、实例生命周期和运行台账安装回调。

- 保持表名、字段、索引、SQL、事务、到期处理、状态过滤和审计保留行为原样。
- 仅把跨模块访问所需实体与 DAO 提升为公开类型，不移动审批业务仓储、策略或运行生命周期。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并回归待审批收件箱、审批恢复/生命周期和运行数据库集成。
## 第五十四批执行记录

审批审计及持久化待审批收件箱的 Room 实体和 DAO 已迁入 `:core-store`，继续使用 `io.github.mangi.nexo.storage` 包名。`NexoRunDatabase`、运行台账安装回调、数据库登记、版本和实例生命周期仍留在 app。审批审计迁移流程、待审批状态变更与审批执行协调逻辑没有移动或改写。

- 跨模块引用需要的三个实体和两个 DAO 提升为公开类型。表名、字段、索引、SQL、Flow 查询、事务和到期处理实现保持原样。
- `:core-store:testDebugUnitTest` 两项测试通过，`checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。Room KSP 接受跨模块实体和 DAO。
- app `PendingApprovalInboxTest`、`LocalApprovalEvidenceTest`、`NexoApprovalLifecycleTest`、`WaveC1ApprovalAndGatewayTest` 与 `DatabaseRegistryAndConsolidationTest` 共 32 项全部通过，无失败、错误或跳过。
- app schema 文件无改动。数据库版本、文件名、审批表结构及 UI、应用身份、用户数据均保持不变。
- app `src/main` 当前为 1,822 个 Kotlin 文件、425,497 行。统计包含本拆分以外的既有未提交改动。
## 第五十五批执行范围

把独立 MCP server Room 实体和查询 DAO 迁入 `:core-store`，保留 `io.github.mangi.nexo.data.db` 包名及 app `NexoCoreDatabase` 的实体/DAO 登记。app 保留 `McpServerSetting` 与 Room entity 之间的 JSON 序列化和领域转换适配，因为它依赖 app 领域模型。

- 保持 `mcp_servers` 表字段、默认值、SQL、Flow 查询顺序及 CRUD 冲突策略原样。
- 不迁移 MCP 服务仓储、协议实现、OAuth/凭据处理或界面。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并回归实体转换、MCP 服务持久化和备份恢复。
## 第五十五批执行记录

`McpServerEntity` 与 `McpServerDao` 已迁入 `:core-store`，继续使用 `io.github.mangi.nexo.data.db` 包名。app `McpEntities.kt` 保留 `McpServerSetting` 的 JSON 序列化和 entity/领域模型双向转换。app `NexoCoreDatabase` 仍登记并组装 MCP server 表，MCP repository、协议、OAuth 和凭据逻辑未移动。

- 仅将跨模块使用的 MCP server 实体和 DAO 提升为公开类型。表结构、默认值、Flow 排序查询和 CRUD 冲突策略保持不变。
- `:core-store:testDebugUnitTest` 两项测试通过，`checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。Room KSP 成功处理迁入的实体和 DAO。
- app `McpEntitiesTest`、`McpCredentialRecoveryTest`、`SwitchPhoneBackupTest` 与 `DatabaseRegistryAndConsolidationTest` 共 35 项全部通过，无失败、错误或跳过。
- app schema 文件无改动，数据库版本、备份格式、应用身份和界面保持不变。
- app `src/main` 当前为 1,821 个 Kotlin 文件、425,446 行。统计包含本拆分以外的既有未提交改动。
## 第五十六批执行范围

把 `MemoryPromptUsageEntity` 和 `MemoryPromptUsageDao` 从 `NexoCoreDatabase.kt` 中抽入 `:core-store`，保留 `io.github.mangi.nexo.storage` 包名。app 继续组装 `NexoCoreDatabase`、登记该表并提供数据库访问实例，`MemoryPromptUsage` 的 app 领域投影和业务访问仍由 app/Agent memory 代码负责。

- 保持表名、字段、索引、查询条件、排序、默认分页参数及同步 DAO 行为原样。
- 不迁移内存使用记录的领域投影、写入时机、记忆采样或界面。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和内存提示记录/数据库注册回归。
## 第五十六批执行记录

`MemoryPromptUsageEntity` 和 `MemoryPromptUsageDao` 已从 app 数据库装配文件中分离并迁入 `:core-store`，保留 `io.github.mangi.nexo.storage` 包名。app 继续组装 `NexoCoreDatabase` 并提供 DAO。记忆使用采样时机、领域回执转换和访问计数仍由 Agent memory 代码处理。

- 跨模块访问的实体与 DAO 提升为公开类型。表字段、索引、唯一约束、排序、分页和时间区间查询保持原样。
- `:core-store:testDebugUnitTest` 两项测试通过，`checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，Room KSP 成功处理迁入类型。
- app 新增 `MemoryPromptUsageDaoTest`，实测写入、时间排序、entry 筛选、included 区间查询和清空。该测试与 `MemoryPromptUsageTest`、`DatabaseRegistryAndConsolidationTest` 共 11 项全部通过，无失败、错误或跳过。
- app schema 文件无改动，数据库版本、字段和持久化格式、应用身份和 UI 均保持不变。
- app `src/main` 当前为 1,821 个 Kotlin 文件、425,399 行。统计包含本拆分以外的既有未提交改动。
## 第五十七批执行范围

把 Provider 的 Room 实体、关系读模型、种子模型和事务 DAO 迁入 `:core-store`，保留 `io.github.mangi.nexo.data.db` 包名及 app `NexoCoreDatabase` 的登记。app 保留 Provider 领域模型和序列化/反序列化适配、仓储、密钥加密及备份协调。

- 保持 `model_providers` 与 `provider_models` 表、字段、默认值、索引、外键、查询、排序及事务语义原样。
- `ProviderEntity` 的默认 API key auth mode 当前来自 app 编译期常量 `"api_key"`。在无 app 依赖的模块保留这个完全相同的默认持久化值。
- 不改变 provider domain 类型、credential cipher、备份格式、Room schema 版本或 UI。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并回归数据库迁移、Provider repository、full/switch-phone backup 与旧数据迁移。

## 第五十七批执行记录

Provider Room 实体、关系读模型、seed 模型和事务 DAO 已迁入 `:core-store`，继续保留 `io.github.mangi.nexo.data.db` 包名。app 的领域转换、仓储、密钥处理和备份协调留在 app，`NexoCoreDatabase` 继续登记并组装 Provider 表。

- `:core-store:testDebugUnitTest`、`checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，Room KSP 接受跨模块实体和 DAO。
- Provider 仓储首轮回归发现测试夹具给两行设置了相同排序值，却断言固定先后顺序。已让夹具排序值不同，保留生产查询和原断言。Provider、数据库迁移、full/switch-phone backup 与旧数据迁移七组 app 回归共 84 项全部通过。
- app schema 文件无变化，表、字段、索引、外键、默认持久化值、数据库版本和备份格式保持不变。UI、应用身份和用户数据未变。
- 当前 app `src/main` 有 1,820 个 Kotlin 文件、425,150 行非空代码行。统计包含本拆分之外的既有未提交改动。

## 第五十八批执行范围

把 `NotificationHistoryEntity` 和 `NotificationHistoryDao` 从 app 的 `NexoAutomationDatabase.kt` 移入 `:core-store`，保留 `io.github.mangi.nexo.storage` 包名。app 继续组装并注册 `NexoAutomationDatabase`，通知历史仓储、隐私保留策略、通知监听服务与面向 Agent 的 JSON 结果仍留在 app。

- 保持 `notification_history` 表字段、主键、索引、清理事务、保留上限、LIKE 转义、包名筛选、时间过滤和结果排序原样。
- 仅将跨模块访问需要的实体与 DAO 提升为公开类型，不改数据库版本、Room schema、通知监听授权、通知内容处理、备份格式或 UI。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并回归 `NotificationHistoryRepositoryTest`、`DatabaseRegistryAndConsolidationTest`、自动化数据库迁移与 schema 注册测试。

## 第五十八批执行记录

`NotificationHistoryEntity` 和 `NotificationHistoryDao` 已迁入 `:core-store`，继续保留 `io.github.mangi.nexo.storage` 包名。app `NexoAutomationDatabase` 继续登记实体并提供 DAO，通知历史仓储与隐私处理仍由 app 负责。

- `:core-store:testDebugUnitTest` 两项通过，`checkNexoArchitecture` 与 `:app:compileDebugKotlin` 通过，Room KSP 成功处理跨模块实体和 DAO。
- 通知历史、数据库注册/整合及自动化数据库迁移相关六组 app 回归共 22 项全部通过，无失败、错误或跳过。
- app schema 目录没有改动。表结构、索引、SQL、事务、数据库版本、通知权限与处理行为、UI 和应用身份保持不变。
- app `src/main` 有 1,820 个 Kotlin 文件、425,090 行非空代码行。统计包含本拆分外的既有未提交改动。

## 第五十九批执行范围

把会话持久化相互依赖的七个 Room 实体迁入 `:core-store`，包括 `ConversationEntity`、`ConversationContextCheckpointEntity`、`ConversationStateEntity`、`ConversationMessageEntity`、`ConversationBranchEntity`、`ConversationMessageOriginEntity` 和 `ConversationBranchSetupEntity`。保留原包名与 app `NexoCoreDatabase` 的实体登记。`ConversationDao`、查询投影、仓储、会话恢复、备份和 UI 继续留在 app。

- 保持表名、列名、默认值、索引、外键级联、序列化字段和 DAO 读写路径原样。`ConversationEntity.reasoningEffort` 默认 wire 值 `"default"` 与现有枚举默认值相同，迁入层不依赖 app 枚举。
- 实体间外键关系整体迁移，避免 Room 编译期对 app 类型的反向依赖。跨模块可见性只提升这七个持久化实体。
- 不改数据库版本、Room schema、会话 JSON/备份格式、消息恢复、分支流程或界面。
- 验收运行 `:core-store:testDebugUnitTest`、`checkNexoArchitecture`、`:app:compileDebugKotlin`，并回归会话存储/持久化、分支快照、full/branch backup 与数据库 schema 注册。

## 第五十九批执行记录

七个实体已进入 `:core-store` 的 `ConversationStoreEntities.kt`，分支初始化回执沿用第五十二批的定义。会话的默认推理强度已与 `ReasoningEffort.DEFAULT.wireValue` 核对，值为 `"default"`。仓储在同一事务内把可空的 `setup.folderId` 读入局部变量，供存在性检查和排序复用，解决跨模块属性无法智能转换的编译错误。

- 默认 4 GB Kotlin 堆在 app 编译期间耗尽。改用命令行参数 `'-Dorg.gradle.jvmargs=-Xmx9g -XX:MaxMetaspaceSize=2g -Dfile.encoding=UTF-8' -P 'kotlin.compiler.execution.strategy=in-process'` 后编译成功。仓库配置未修改。
- `:core-store:testDebugUnitTest` 2 项、`checkNexoArchitecture`、`:app:compileDebugKotlin` 通过。十组 app 回归共 98 项通过，无失败、错误或跳过，覆盖会话持久化、分支前缀与快照、分支导出、全量及分支备份、数据库注册和分支启动检查。
- `app/schemas` 无变化。app 主源码有 1,819 个 Kotlin 文件和 424,923 个非空行。

## 第六十批执行范围

将 `ConversationDao`、九种查询结果类型和 `ConversationCheckpointWriter` 一起移入 `:core-store` 的原包。读模型集中在 `ConversationRows.kt`，检查点写入函数保持模块内部可见。DAO 涵盖多个关联表，沿用同一个 Room 接口和事务边界，保留 SQL、分页顺序、分块格式和取消检查。

- app 保留数据库装配、升级、仓储、会话恢复与备份协调。检查迁移前后 DAO 和写入函数源码的一致性。
- 在模块内使用测试专用 Room 内存库，覆盖同长度不同内容的检查点、旧记录转存及写入失败回滚。运行模块单测、架构检查、app 编译和会话、分支、分页检索、备份及数据库回归。

## 第六十批执行记录

已迁移 `ConversationDao`、九种读模型和检查点写入函数。与迁移前的工作树逐项对照，DAO 仅调整可见性和计数读模型的位置，检查点写入源码保持一致。app 的数据库装配、会话业务和备份实现未变。

- 首次测试因单测处理器路径为空，Room 未生成测试库实现。通过 `kspTest(libs.room.compiler)` 接入现有编译器，未增加生产依赖。两项新测试在真实的 Room 内存库中验证等长不同内容、历史转存、记录合并和外键写入失败时消息及分块回滚。
- `:core-store:testDebugUnitTest` 4 项、`checkNexoArchitecture`、`:app:compileDebugKotlin` 和十五组 app 测试 129 项全部通过。除上批十组外还覆盖分块流、问题分页、归档搜索、流式备份和换机备份。无跳过，`app/schemas` 无变化。

## 第六十一批执行范围

将 `ConversationExtensionDao` 和文件夹、会话扩展、归档事件、归档设置这四种实体移入 `:core-store`。聊天类型的默认常量随实体迁移，原包内的 app 模型继续复用同一常量。保留 app 的模型转换、归档策略、调度、仓储和分支初始化事务。

- 保持分支回执作用域、文件夹排序、归档游标、SQL 及持久化默认值。使用模块单测、架构检查、app 编译、文件夹和归档、分支、数据库与备份回归验证。

## 第六十一批执行记录

会话文件夹、扩展信息、归档事件和归档设置的四个实体及 `ConversationExtensionDao` 已迁入 `:core-store`。原包名和 `CHAT_CONVERSATION_KIND` 的值保持不变。app 通过 `ConversationExtensionMapping.kt` 做领域转换，继续负责归档策略和分支初始化。

- `:core-store:testDebugUnitTest` 4 项、`checkNexoArchitecture` 和 `:app:compileDebugKotlin` 通过。
- 十二组 app 回归共 64 项全部通过，无失败、错误或跳过。覆盖文件夹、会话归档、分支初始化、数据库注册、搜索及备份。
- `app/schemas` 无变化。app 主源码有 1,813 个 Kotlin 文件和 424,345 个非空行。未进行真机验收。

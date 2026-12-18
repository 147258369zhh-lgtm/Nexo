# Nexo 第二轮业务主体拆分计划

2026-12-17 · 已确认执行 · 第一阶段进行中

## 目标与边界

本轮覆盖上次清单中的两部分，即主体仍在 `:app` 的业务，以及已有独立模块但职责尚未迁完的业务。两部分按同一用户流程合并排期。先完成非 UI 业务，最后单独安排 UI 模块。保留[第 1～61 批和首轮验收记录](NEXO_APP_MODULE_SPLIT_PLAN_2026-12-16.md)，首轮证据只证明其中列出的流程。

**完成标准**　修改一项业务规则时，能在负责它的模块内完成修改和回归。调用方只依赖所需的输入、状态、结果和操作。宿主仅保留 Android 启动、系统组件入口、确有必要的平台适配、依赖装配和导航。业务编排、重试决策、状态推进、持久化规则和相应单测都有明确归属。页面中暂存的业务规则也列入清单，不能以 UI 最后迁移为由漏记。

**依赖原则**　优先复用已有模块，先用包和可见性隔离。只有独立复用、独立更新、测试或进程隔离、可测的构建收益等需要才新增模块。跨域只提取已有双方需要的最小契约。领域不反向依赖 app 或页面，不引入循环，不复制模型、不扩大全局接口、不用空转发掩盖旧实现。Android 专属实现可以放入已有 Android 库，不自动归为宿主。

## 实施顺序

每行是一组相关流程。组内逐域验收，依赖先行。遇到跨域阻碍，先解开直接依赖，回到原领域收齐剩余职责。以下模块名均指已有模块，未定归属的能力在调查调用方后决定。

| 顺序 | 业务范围与主要去向 | 必须跑通的代表场景 |
| --- | --- | --- |
| 1 | 模型与供应商、提示词、上下文组装、本地推理，复用 `:agent-model`。运行循环、工具选择与执行协调、工作流、子 Agent 进入运行领域，复用 `:agent-run`。能力目录、工具校验、权限及审批衔接复用 `:tool-permissions` 和 `:agent-approval` | 普通回复、流式输出、工具调用回传、拒绝与恢复、取消、重试、模型切换、子任务清理。先完成下文第一个流程 |
| 2 | 会话消息与分支、排队与重试、项目管理、角色库、笔记和附件、数据仓储，复用 `:core-store` 与 `:media-store`。记忆、知识库、个人上下文和自学习复用 `:agent-memory` 与存储模块 | 切会话、分支、归档、并发编辑、旧数据升级、项目隔离、检索与引用、取消后无错误回写 |
| 3 | 技能安装和运行、市场、MCP、API 连接器、插件与小程序、应用控制中心。按实际调用拆开能力注册、授权、外部连接与执行，复用 `:plugin-runtime` 和第 1 组契约 | 安装、更新与回滚，连接、断开、重连与撤权，取消后释放进程和连接，工具可见性与执行策略一致 |
| 4 | 自动化、任务、作业、会议、多人协作复用 `:agent-automation`。A2A、远程协作、网关服务与 CLI 桥接复用运行、审批及存储契约 | 领取与触发、暂停恢复、并发汇总、对端隔离、重复请求和中断恢复，不重复执行有副作用的操作 |
| 5 | 语音及厂商适配、终端与工作区、浏览器、网络搜索、设备控制、无障碍、虚拟显示、系统增强，复用 `:agent-voice`、`:agent-workspace`、`:agent-browser`、`:agent-android` | 会话交接、音频焦点、进程退出、窗口切换、权限撤销、监听释放与失败恢复。保留原有系统入口、进程和权限边界 |
| 6 | 设置与运行配置、账户认证、订阅与计费、云端多媒体、应用更新、备份恢复、运行统计与诊断。复用 `:backup-store`、`:run-metrics`、`:metrics-store` 等。基础账户与配置读取按第 1 组的实际需要提前接入 | 配置切换、账户隔离、计量与费用、媒体中断、备份恢复与回滚，复测 MET-001 和 MET-002，保持身份与格式兼容 |
| 7 | 非 UI 总核对。重新扫描 app 的业务目录、仓储、平台服务以及页面中的隐藏业务，逐项对照消费者和测试位置 | 每项都能说明归属。遗留业务回原领域处理。只能在设备上验证的风险单列，明确是否阻断交付 |
| 最后单列 | 独立 UI 模块。建议用一个 UI 入口统一组织页面、导航内容和状态绑定，复用已有 `:ui-foundation`、`:ui-chat` 等 UI 库，保留已建立的隔离边界 | 页面只消费状态和操作。明暗主题、同数据同状态渲染、点击、输入、滚动与恢复逐项对照。外观、文案和交互保持原样 |

上述顺序是依赖假设。第 1 组已抽查真实调用链，其余各组在启动前核实完整调用与存储边界。每组的代表场景只作起点，完成判断还要对照该域全部职责。

## 首个交付如何推进

选择“发送一条消息，模型调用一次工具，收到结果后继续回答，最终保存对话”。这条路径同时经过模型、运行、授权和会话，能尽早验证边界是否可行。

1. **确定现状。** 从 [AgentRuntimeRunExecutor](../../app/src/main/kotlin/io/github/mangi/nexo/agent/runtime/AgentRuntimeRunExecutor.kt#L159) 的环境准备、路由装配到模型请求，跟踪 [AgentModelClient](../../app/src/main/kotlin/io/github/mangi/nexo/agent/model/AgentModelClient.kt#L311) 组装提示词和[启动循环](../../app/src/main/kotlin/io/github/mangi/nexo/agent/model/AgentModelClient.kt#L548)，再核对 [RunToolRouter](../../app/src/main/kotlin/io/github/mangi/nexo/agent/runtime/RunToolRouter.kt#L468) 的授权入口。查清事件、消息、回执、取消和资源的所有者。另查无工具、拒绝、挂起及恢复路径。
2. **固定行为。** 复用 AgentPromptBuilderTest、PromptImportCodecTest 和 [AgentModelClientLoopTest](../../app/src/test/kotlin/io/github/mangi/nexo/agent/model/AgentModelClientLoopTest.kt#L170)。同一组输入对照首轮消息、工具调用次数、回执对应关系、最终消息与终态。覆盖并行读取取消、审批中断、输出前重试不重放已执行工具。缺失项先补基线。
3. **拆开双向调用。** 提示词解析、注入顺序、请求构造和单轮响应归模型领域。记忆、技能、角色和配置由调用方提供所需数据。运行领域决定何时请求模型、何时等待批准、何时继续或结束。沿用现有 AgentTurnDriver、RunModelRound 等契约，先查能否直接复用。避免让模型库反向调用运行循环。宿主装配实际模型、工具执行器、存储与系统服务。
4. **切换与清理。** 分步切换真实调用方，每一步可单独回退。工具统一经过现有审批入口，保留拒绝、超时、暂停、目标版本、回执和恢复约束。用可控模型与工具在领域内验证，再用真实宿主装配做集成回归。清除被替代的旧路径，检查没有第二套执行逻辑。
5. **收齐本域。** 第一个流程通过后，继续核对本地与远程、流式与非流式、备用模型、预算、上下文压缩、子任务与生命周期。逐个记录未迁职责和阻碍。主流程通过仅记该流程通过。

## 每个领域同步审查与修复

| 环节 | 执行与判断 |
| --- | --- |
| 建立基线 | 保护当前未提交和未跟踪工作，记录改动范围、风险、验证与回退。保存对应源码和行为基线。检查入口、外部复用、数据库和文件、后台资源及异常出口 |
| 检查实现 | 查逻辑边界、错误传播、并发与取消、重复执行、泄漏、数据一致性、性能与重复实现。既有缺陷先用失败用例或稳定复现证明，再修复并保留回归。迁移引入的回归直接修复 |
| 处理旧测试 | 按现行产品规则逐项核实。过时测试修正前提和调用顺序，保留原有安全与证据约束。沿用第 19 批 RUN-001 的 21 项对照，不能靠放宽断言通过 |
| 核对依赖 | 检查实际解析版本、开源源码、原生库、上游稳定版和维护记录、本地补丁、许可证、兼容与消费者。共享依赖评估一次，收益明确、可验证且可回退才升级 |
| 决定实现 | 比较保留、小修、算法替换与局部重写。先测后优化。替换限于最小完整单元，用相同输入对照正确性、开销及回退路径。无明确收益即停止 |
| 遇到产品取舍 | 正确行为明确的问题在本域解决。涉及新产品含义、界面、重大兼容取舍或授权边界的，写入[产品决策清单](NEXO_REFACTOR_PRODUCT_DECISIONS.md)，记录场景、影响、源码位置、证据、方案、建议与验收。继续独立部分，不私自改变规则 |
| 验证交付 | 迁移、缺陷修复、依赖更新和实现替换分步验证。内部跑定向测试，领域完成时跑受影响模块测试、相关 app 集成回归、`checkNexoArchitecture`、`checkNexoRuntimeClasses`、`:app:compileDebugKotlin`。核对现有 Room schema、升级与备份兼容，语音涉及原生运行时再跑 `:app:verifySherpaRuntime`。保留门禁，不新增豁免 |

## 进度与停止条件

每域记录“用户流程 → 旧调用方与实现 → 新归属和测试 → app 剩余职责及理由 → 已修问题和证据 → 未验证项与阻碍”。按未开始、实施中、部分通过、受阻、领域验收通过区分。统计文件数、行数和测试数仅作辅助。

领域验收需同时满足主要流程与失败恢复可独立验证、真实调用已切换、业务实现和测试归属清晰、无重复执行路径或反向依赖、已确认缺陷处理完、无阻断回归。满足即转下一域。总验收另查所有未迁项和实际宿主职责。UI、设备及外部环境验收单独标明，保留跳过原因。未经明确要求不做 Git 写操作、打包发布或改变应用身份。

**执行记录** 首个交付从 AgentLoop 工具批次与结果回传切入，UI 保持不动。

### 第一组 · 运行调度与提示词 · 部分通过

- 真实路径已接入。AgentLoop 用 :agent-run 的 RunToolExecution 统一并行读取、子任务预算、暂停、两级限流和取消。串行子任务同样先取得全局许可。审批仍由 RunToolRouter 处理。ParallelToolBatch 按模型顺序提交已完成回执，发布失败保留原审批挂起异常，其他已完成回执仍尝试发布。ToolBatchProgressTracker 改为分块摘要完整结果，修复相同前 4096 字符、不同后缀被误停。原第 4 次提示、第 6 次停止的约束保留。按 RUN-001 分开核验只读审阅、执行清单、流式事件和交付正文。
- AgentModelClient 普通与流式请求通过 AgentPromptBuilder.forRequest 接回已有 PromptAssembler。迁移前 PromptAssemblerTest 有 7 项失败，涉及模板顺序、置顶记忆、历史知识、工具排序与超窗处理。恢复组装后原断言通过。:agent-model 接管模板导入导出、冲突检测、绑定回滚、旧数据迁移、作用域选择、宏展开、变换与运行提示。PromptModel 隔离凭据，:app 提供偏好和旧行为读取，保持存储键。模型模块显式依赖 :core-store 已有角色卡解码和宏，测试使用现有 Commons Compress 构造 ZIP。架构依赖集合保持精确校验，导入器按文本、压缩包与主解析职责拆分，无新增门禁豁免。
- 本地证据在工作树外的 _safety/round2-run-20261217-1933。red、tracker 对照长结果，batchRed、batchGreen 对照审批异常与回执，promptBefore、promptGreen 对照组装。movePrompt2 记录 :agent-model 289、:agent-run 114、:core-store 103、app 定向 210 项全过。checkNexoArchitecture、checkNexoRuntimeClasses、:app:compileDebugKotlin 通过，22 份 schema 字节相同。runSuite 记录运行及模型解析的 Kotlin 2.4.20、协程 1.11.0、OkHttp 5.5.0、序列化 JSON 1.11.0。未变更原生库和依赖版本，上游及许可证复核待收齐。
- 尚有请求组装、上下文、单轮供应商、运行编排、审批和持久化衔接等职责。页面仅调整跨模块类型引用，未做同状态渲染、真机交互或真实供应商验证。该结果仅覆盖本段。

### 第一组 · 组装、工具协议及审批收尾 · 部分通过

- PromptAssembler 和请求预算已进 :agent-model。生产入口传入实际允许工具、配置、预算和本地协议投影。角色及记忆按来源标注，保留原历史。projection3 的 748 项包含角色扮演。模板绑定与回滚等 9 项已进模型库，应用保留旧偏好迁移的集成测试。
- AgentToolProtocol 接管调用、工具回执、图片、文件及执行契约和解析。LocalTextToolProtocol 与 16 项协议单测进模型库，真实引擎装配、模板和历史证据测试留在 app。原有调用方已统一切换，未改会话存储结构。toolTypes2 的 848 项覆盖本地工具、编解码及运行通信。
- AgentTurnDriver 决定审批挂起时的回滚与按 ID 补齐。没有已完成调用时仅撤回匹配的末尾请求，部分完成时仅补待执行项。suspendRed 复现收尾发布失败覆盖审批异常，修后保留原审批请求并附带写入错误。suspendGreen、approvalGate 通过。后者模型 316、运行 117、核心存储 103、app 定向 380 项，合计 916 项，架构、重复类、编译及 22 份 schema 对照通过。各轮为重叠覆盖，不相加。
- 继续核查消息持久化和上下文恢复。提示词审计、预览、行为实验室、配置及供应商适配仍在 app。未做完整应用全测、真机或渲染验收。

### 第一组 · 消息持久化、恢复校验和中断回执 · 部分通过

- ConversationMessage、AgentConversationCodec、AgentContextSnapshot、AgentContextLink、旧客户端预览、敏感工具分类及对应测试已归 :agent-model。调用方使用同一份消息类型。复用现有序列化插件和 :agent-approval 脱敏实现。保留原字段、来源、旧预览预算和检查点摘要。A2A 历史重建从协调器分离，仍保留原上下文、最近 12 个已完成任务及连续输入规则。
- boundaryRed 的敏感回执往返测试在迁移前失败。恢复到运行历史时重新写入显式敏感标记，旧记录仍按原规则判断，不允许用持久化的否定值跳过分类。boundaryGreen 的 22 项通过。
- AgentToolBatchRecovery 在 :agent-model 生成缺失回执。模型失败、任务恢复、用户回答、运行日志和 MCP 续答入口传入同一 NexoToolDescriptors 重放裁决。已有结果不重放，未完成项按自动、先核验、需确认和禁止重放分别标记。interrupted 记录 :agent-model 326、:agent-run 117、:core-store 103、:agent-approval 23、app 定向 506 项均通过。架构和重复类检查、应用编译通过，22 份 schema 不变。未覆盖实体设备、旧版本安装升级、实际远端供应商及全量界面。

### 第一组 · 系统提示组装与平台运行态 · 部分通过

- PromptSystemAssembler 与 PromptMessageFactory 已进入 :agent-model。模型模块负责普通/简洁模式系统提示、工具条件说明、记忆投影、技能位置插入、终端能力文案和本地模型精简提示。通过 PromptModel、PromptRoleplayContext、PromptExecutionContext 与 PromptSkillProvider 接收其他领域输入，不读取应用仓储或 Android 单例。AgentMemoryContext / SelectedMemoryTrace 改由模型模块提供，应用继续从存储读取并构造；供应商确认后的记忆使用回调缩为无凭据的 ConfirmedPromptUsage 元数据。
- Provider/MCP/插件和远程开发端口状态查询及 5 秒缓存留在 app 的 AgentPromptRuntimeSummaryProvider。平台能力总览纯文本与 PromptPlatformSummary 在 :agent-model。AgentPromptBuilder 仅将既有 SkillContext 与运行态适配到模型装配器。TerminalExecutionContext 和 RoleplayRunContext 实现狭窄的提示词输入接口。技能选取与其运行规则仍留应用，符合后续扩展域次序。
- 现有 AgentPromptBuilder、AgentSelfAwarenessPrompt、循环、提示词装配/流水线、注入、角色和上下文测试均通过，共 177 项 app 定向测试。:agent-model 全量 339 项、:agent-run 全量 117 项、:core-store 全量 103 项通过。checkNexoArchitecture、checkNexoRuntimeClasses 与 :app:compileDebugKotlin 通过。22 份 Room schema 与轮次基线字节一致。验证输出在 _safety/round2-run-20261217-1933/promptAssemblerCompile10.txt 与 promptAssemblerAppTests.txt。
- 保留原系统提示内容、工具目录筛选、运行态采集频率和缓存时间；没有改变 UI、会话/备份格式、审批和实际工具权限。尚未做供应商线上对照、设备渲染、全量 app 回归。AgentModelClient、AgentLoop、ProviderRequest/ModelConfig 与历史消息的主要业务编排仍在 app，首组未验收。

### 第一组 · 系统提示及初始消息编排 · 部分通过

- :agent-model 现在拥有 PromptSystemAssembler、PromptConversationBuilder 和 PromptMessageFactory。模型侧负责 system/developer 消息构造、工具条件提示、本地模型精简提示、记忆投影、模板/深度/后置/预填注入、历史图像引用转投影和用户消息排序。PromptModel、PromptExecutionContext、PromptRoleplayContext、PromptSkillProvider 与 PromptPlatformSummary 提供窄输入。普通、简洁、本地和恢复工具结果路径仍走同一构造。
- app 的 AgentPromptBuilder 收窄为宿主适配。它把 SkillContext 转换成技能提示回调，提供已保存内置子 Agent 名称、Linux/工作区描述以及实时 Provider、MCP、微应用、开发端口和媒体模型摘要。实时查询及现有 5 秒缓存时限留在 app。Skill 选择和技能正文资格由技能域保留，避免模型层扩大权限。
- AgentMemoryContext 与 SelectedMemoryTrace 的不可变提示输入模型已转入 :agent-model；仓储快照解析仍由 app 提供。ProviderRequestPurpose 从 app 移入模型，记忆已确认使用回调改为 ConfirmedPromptUsage，仅传用途、模型名、是否本地/自定义请求体及 provider 实际收到的消息，不把凭据、完整配置或 Request 实现传给存储域。
- 添加模型纯函数的平台提示文本测试，以及 app 适配与模型初始构造在云端/本地、普通/恢复路径上的逐字节一致测试。AgentPromptBuilderTest 22、AgentModelClientLoopTest 48、AgentSelfAwarenessPromptTest 3、PromptAssemblerTest 8、PromptModulePipelineTest 5、PromptInjection 测试 9、压缩上下文 35、角色路径等在内的 app 定向回归共 283 项全通过；:agent-model 全测 341 项通过。架构门禁、重复类门禁与应用编译通过。22 份 Room schema 字节一致。证据见 _safety/round2-run-20261217-1933/promptConversationCompile4.txt、promptConversationFocused4.txt、promptConversationAllFocused.txt 与 promptConversationTests2.txt。
- 仍有 AgentModelClient/AgentLoop/AgentContextSession 的运行生命周期、供应商协议调用与状态重试编排、运行期凭据和平台服务装配留在 app。平台摘要查询暂无单独设备集成或异步生命周期验收；真实供应商与设备渲染未测。首组仍在实施中。
- 补充验证：系统提示到首条用户输入的排序也已抽到 PromptConversationBuilder。应用适配器与模型库入口用同一云端/本地模型、历史、深度及后置提示输入比较消息和 systemCount 完全一致，涵盖普通请求与 resumeToolResult。`promptConversationAllFocused.txt` 当时 parity 用例纳入后首次对比暴露 host 预设名输入缺失，已改为显式由 Host 传入并重跑通过。该复现与修复只用于测试装配参数，提示正文沿用相同主机 profile 名称。

### 第一组 · 上下文会话状态 · 部分通过

- `AgentContextSession` 已迁入 :agent-model。模型模块现在拥有预算阈值判断、输入估算保守合并、嵌入式模型微压缩分支、摘要候选收敛、紧急确定性回退、敏感历史设备标记、快照计数/过滤、检查点先提交再替换当前消息及取消/失败状态。通过 Host 端口获取 provider token estimate、动态预算、取消、会话工具签名状态、系统前缀数、执行敏感 IDs、compactor 创建、运行态本地标签、事件与 snapshot 写入。
- app 的 `createAgentContextSession` 仅装配当前 provider、Android RunController、复用 `ContextCompactionRuntime`、所选/辅助摘要模型、动态运行预算和 Event/DB 发布适配。AgentLoop 真实调用切换到模块类。敏感历史沿用所选 provider，不会因辅助模型缺失而错误回退到聊天模型；签名工具链未完成时强制手动压缩继续失败关闭。会话未引入新存储字段或 Room 结构。
- 新增 :agent-model 的 `AgentContextSessionStateTest`，检查 checkpoint 成功后候选才替换上下文，checkpoint 抛错时原 JSON 保持不变且快照不提交。新增的压缩/取消和摘要回归与既有失败恢复、L1/L3、费用预算、工具回合测试一起通过。app 的 `AgentContextCompactionTest`、`AgentContextRecoveryTest`、multi-range 和循环预算集成回归均通过。编译、架构门禁及重复类检查通过。
- 证据在 `_safety/round2-run-20261217-1933/contextSessionCompile3.txt`、`contextSessionModelTests2.txt`、`contextSessionHostIntegration.txt`、`contextSnapshotPersistence.txt`。app 侧完整会话快照迁移/持久化测试仍有独立验证。真机和终态 outbox 长期重启验证未覆盖。
- 运行态回归再确认：AgentContextCompactionTest 35、AgentContextRecoveryTest 12、ContextCompactionMultiRangeTest 2、AgentModelClientLoopTest 48 与 RunModelBudgetCoordinatorTest 11 项均通过。:agent-model 全测 343 项，:agent-run 117，:core-store 103，:agent-approval 23；app 第一组集成定向 301 项均无失败。统一批次日志 `firstGroupConsolidated.txt` 明确包含 checkNexoArchitecture、checkNexoRuntimeClasses、应用 Kotlin 编译且 BUILD SUCCESSFUL。Room schema 22 份与轮次起始快照逐字节相同。

### 第一组 · 上下文会话检查点与持久用户消息 · 部分通过

- `AgentContextSession` 主状态在 :agent-model，Host 只提供运行/持久化所需最小接口。app 的 `createAgentContextSession` 装配 Android AgentRunController、模型摘要 provider、费用预算配置和事件/outbox 回调。会话类本身拥有用户/补充轮次计数、输入 token 观察、快照构造、敏感历史过滤、可安全压缩历史判定、摘要/微压缩/确定性 fallback 分支和原子候选提交。避免给模型库引入 Android、Room 或 App 入口。
- 两个模型侧 AgentContextSessionStateTest 对成功 checkpoint 和写入失败事务回滚通过。app 侧 AgentContextCompactionTest 35、RecoveryTest 12、MultiRangeTest 2、AgentModelClientLoopTest 48、费用预算 11、摘要 provider 4、receipt 1；集中 :agent-model 343 项测试全绿。:app compileDebugKotlin、:agent-model 全测、checkNexoArchitecture/checkNexoRuntimeClasses 和相关 app 回归通过。验证记录 `contextSessionCompile3.txt`、`contextSessionModelTests2.txt`、`contextSessionHostIntegration.txt`、`contextSnapshotPersistence.txt`、`contextSessionTests2.txt` 和 `historyFactoryFinal.txt`。
- 会话用户消息持久化投影入口从 AgentModelClient 移入 AgentConversationCodec.durableUserMessage，voice、recovery、chat dispatch、composer、run launcher、subagent 和 continuation 全部改为共用 Codec。保留 `_nexo_image_refs`、base64 不落盘、内容脱敏与默认字段；没有新增序列化字段。historyFactoryFinal 的模型全测与调用方定向集成均通过。
- Room schema 22 份仍与起始快照字节一致。UI 无视觉修改。未做真机、真实第三方供应商、跨版本已安装数据库迁移演练。完整 :app 全量测试未跑。
- 上下文会话迁移完成合并验收：`:agent-model:testDebugUnitTest` 全部 343 项通过，`:agent-run` 117、`:core-store` 103、`:agent-approval` 23，app 指定首组集成 301 项通过。`checkNexoArchitecture`、`checkNexoRuntimeClasses`、`:app:compileDebugKotlin` 均在 `firstGroupFinal.txt` 中通过。22 份 Room schema 与轮次开始备份的 SHA-256 均一致。模型会话事务额外由 `AgentContextSessionStateTest` 覆盖。

### 第一组 · 配置校验与提示注入解析入口 · 部分通过

- `ModelConfigurationValidator` 归属 :agent-model，负责 endpoint 非空、API Key 与 OAuth 认证规则、网关/本地私有 endpoint 例外、聊天模型/专用生图模型区分、强制思考配置、额外请求体 JSON 校验及现有错误码/提示。应用 ModelConfig 只映射其设置字段和数据分类事实，仍保留旧配置序列化。
- `ModelPromptInjectionResolver` 归属 :agent-model，负责模板作用域解析与安全失败回退。app 提供已持久化的模板快照、冻结角色宏、发起文本和轮次，并仅接收跳过范围告警。模板配置读写仍在模型域存储接口，Android Prefs/旧行为迁移仍由 app adapter 执行。`AgentModelClient.buildUserHistoryMessage` 也从 Client 门面移到 `AgentConversationCodec.durableUserMessage`，所有运行、UI提交、子任务及恢复调用共用同一脱敏编码规则。
- `modelValidationFinal.txt` 记录 :agent-model 346 项全测、:agent-run 117、:core-store 103、:agent-approval 23 及 app 169 项定向回归全通过。`modelValidationCompile3.txt` 的架构、重复类、app 编译全部通过。22 份 Room schema 逐字节无变化。
- 仍未迁出 AgentModelClient 的 provider/run 装配、AgentLoop 的流式回合和具体 Runtime 事件适配。这些与 ToolBatchDispatch/AgentTurnDriver 的交界需要继续梳理并进行完整会话流程验证，不能以目前工具循环与压缩局部通过结束第一组。
- 工具轨迹格式化补入 :agent-model。原约 800 行 `AgentTraceFormatter` 的参数摘要、凭据/路径过滤、结果成功/失败/未确认判读、GUI 验证和终端命令展示迁到 `ModelToolTraceFormatter` 并含 26 项原格式化测试。`:agent-model` 核心只依赖模型工具定义/结果与工具 catalog。app `AgentTraceFormatter` 是 19 行适配层，提供当前 Subagent 快照编码、用户技能搜索标签和手机工具标签。Loop 改为接 formatter contract，会议活动、运行执行器及 SubagentExecutor 沿用原 app 入口。RuntimeWire 的旧 helper 检查已切到 formatter API，AgentModelClient 删除转发 helper。

### 第一组 · 工具追踪摘要 · 部分通过

- `ModelToolTraceFormatter` 与原有 26 项格式化单测进入 :agent-model，覆盖参数脱敏、公开网页主机名、终端命令单独展示、工具回执成功/失败/未确认、GUI 观测和工具输出摘要。应用 `AgentTraceFormatter` 缩为环境适配层，提供手机工具/个人检索标签、子 Agent schema 名称/默认类型和初始活动快照编码。AgentLoop 通过模型拥有的 `AgentToolTraceFormatter` 接口消费 formatter，会议记录等旧入口仍由 app adapter 提供。
- 原格式行为在 App runtime 与 subagent 集成路径验证：formatter 26、AgentCloud catalog 5、AgentModelClientLoop 48、SubagentTest 14、AgentRuntimeWire 94、NexoExecutionDetails 3、NexoEffectReview 8、VirtualDisplayEngineV2 4、MeetingDirectMedia 1 均通过。模型全测 372 项，app 本组定向套件 177 项零失败。`modelTraceArchitecture.txt` 的 checkNexoArchitecture、checkNexoRuntimeClasses 与 `:app:compileDebugKotlin` 通过。
- 模型 formatter 仅依赖模型消息/工具回执和纯文本方法，host 特有目录映射由适配层提供；不接触 UI、Room、身份、权限设置。真机 UI 实际显示、实时系统与 Subagent 长期验收未覆盖。

### 第一组 · 工具轨迹、共享 HTTP 依赖与上游流控风险 · 部分通过

- `ModelToolTraceFormatter`（842+ 行核心格式化规则）与原 26 项单测迁入 :agent-model。app 使用 19 行 `AgentTraceFormatter` 适配器补注 SubagentSnapshot、电话与个人搜索名称映射。工具参数摘要和结果凭据/正文脱敏规则未改变，Meeting/Run/Subagent 入口保持原类型。模型 formatter 26、AgentCloud catalog 5、AgentModelClient loop 48、Subagent 14、RuntimeWire 94、执行记录 3、效果复核 8、虚拟显示 4、会议直接媒体 1 项全通过。app 的 `AgentTraceFormatterHostAdapterTest` 2 项另过。架构、运行类、编译通过；证据 `modelTraceTests.txt`、`modelTraceArchitecture.txt`、`traceFormatterHostAdapterTest.txt`。
- 全仓共享依赖审查确认 OkHttp 版本目录 5.5.0 同时供 :agent-model、:agent-android、:app 与 okhttp-sse 使用。上游 5.5.1 加入 8 个已泄露 eMudhra 中间证书的拦截。统一升到 5.5.1。Nexo 没有 `CertificatePinner`，因此不受该版特定证书 pinning 旁路告警的触发条件影响。Maven Central 当前 `okhttp` 最新正式版本查询为 5.5.1，Gradle `dependencyInsight` 已确认 app 和 :agent-model 都实际解析到 5.5.1。上游 ChangeLog 将该修复列为 CVE-2026-111943，OkHttp 采用 Apache License 2.0。Coroutines 1.11.0 与 kotlinx Serialization 1.11.0 仍按原版本保留。Maven metadata 显示 Coroutines 当前稳定版本仍为 1.11.0；Serialization 新版没有本模块已复现的正确性/兼容性问题，升级收益未测，不因版本差距变更。Commons Compress 1.28.0 只作模型库 ZIP 导入单测依赖，不进入运行时。JUnit、JSON、Robolectric 都是测试范围。
- 共享依赖实测：:agent-model 全测 375 项，:agent-android 全测 70 项，app 的供应商、连接器、浏览器、OAuth、网络和请求集成定向 358 项均通过。编译与架构/运行类检查通过，验证记录 `sharedOkHttpTests.txt`、`okhttpInsightFinal.txt`。OkHttp 上游仍有一个单独 HTTP/2 flow-control 缺陷：复用连接接收带 PADDED DATA 帧后，填充字节不计入 16 MiB 接收窗口，Google Frontend 可使大响应连接停滞。上游 issue 的 GFE 复现及修复 PR 为 2026-11-14 合入，但 Maven 当前 5.5.1 尚未含该修复。Nexo 的 Google Gemini/Vertex 与潜在大文件下载路径会经过 GFE。当前对 HTTPS `*.googleapis.com` provider 和大响应使用的模型/媒体/交付下载 client 单独限制 HTTP/1.1，其余主机及一般 OkHttp client 仍保留协商协议。`ModelHttpTransportTest` 6 项验证 Google 主机选择 HTTP/1.1、近似后缀不匹配、其他 host 不受影响；Vertex、媒体协议、APK 安装、远程媒体、runtime wire 和模型循环回归通过，见 `okhttpGfeRegression.txt`。此 workaround 有意牺牲这些 Google endpoint 的 HTTP/2 多路复用，未做真网吞吐对照。上游发布含修复的稳定版本后应复核并删除 workaround。
- 上下文会话状态、消息请求构造、formatter、配置校验和提示词注入解析的完整运行链仍在拆分第一组。`AgentModelClient.completeSuspend` 的权限/能力、AgentLoop 生命周期和事务宿主仍在 app，完整域未结束。
- OkHttp 5.5.1 升级与 GFE 规避合并后重新跑了第一组完整门禁。`:agent-model` 375、`:agent-android` 70、`:agent-run` 117、`:core-store` 103、`:agent-approval` 23；模型/提示/循环/压缩/供应商/连接器/浏览器/MCP/会议/媒体等 app 定向 366 项全部通过。`:app:compileDebugKotlin`、checkNexoArchitecture、checkNexoRuntimeClasses 通过，22 份 schema 差异 0。最终统一记录为 `_safety/round2-run-20261217-1933/firstGroupFinal2.txt`。此为第一组受影响模块与指定 app 集成范围，不等于整个 :app 全量单测。
- 依赖审查补记：`agentModelRuntimeDeps.txt` 是单独执行的 `:agent-model:dependencies --configuration debugRuntimeClasspath`，实配依赖包含 application-api、agent-android、run-metrics、core-store、agent-approval，以及 coroutines 1.11.0、OkHttp/OkHttp Android 5.5.1、serialization-json 1.11.0；`commons-compress`、JUnit、org.json、Robolectric 仅测试范围。按解析 POM 的声明许可证，OkHttp、Coroutines、Serialization、Commons Compress 为 Apache-2.0，Robolectric 为 MIT，JUnit 4 为 EPL-1.0，JSON-java 声明 Public Domain。没有改原生库/So、Room 或备份依赖格式，也没有发现这组模块持有上游源码补丁。
- 当前合并基线（含上下文状态、持久用户消息、模型执行失败结果、工具 formatter、5.5.1 安全补丁及 GFE 协议规避）再验：:agent-model 全测 375，:agent-run 117，:core-store 103，:agent-approval 23，:agent-android 70；app 第一组相关集成 366，均为 0 failures/0 errors/0 skipped。checkNexoArchitecture、checkNexoRuntimeClasses、`:app:compileDebugKotlin` 全通过；schema 数量 22/22 且与开工前 hash 对照无变化。最终统一证据 `_safety/round2-run-20261217-1933/firstGroupCurrentFinal.txt`。注意这是覆盖此组合模块和指定 app 集成测试的完整批次，并非整个 app 的所有单元测试。第一组仍部分通过，AgentModelClient 的主请求编排和 AgentLoop 中业务决策/生命周期尚在 app。
- 当前工作树最终受影响域验收（OkHttp 5.5.1、AgentModelResponse、durableUserMessage、formatter adapter、context host 合并后）仍为全绿。`:agent-model` 375、`:agent-run` 117、`:core-store` 103、`:agent-approval` 23、`:agent-android` 70，app 定向集成 366，均无失败/错误/跳过。架构、重复类、应用编译及 schema 22/22 hash 对照通过。证据 `_safety/round2-run-20261217-1933/currentAffectedFinal.txt`。
- 监督审查的 UI 范围结论已记录。提示词编辑/预览页的新增页签和 `PromptCompositionEditor.kt` 在本轮开始时已存在于工作树，且 UI 文件已有未提交修改，本轮只调整了模型类型引用，未把 UI 视作第一组完成证据。UI 最终仍单列，未做视觉/交互验收。
- 当前最终回归还包含 `AgentModelResponse.Text` 从 Client 内部契约移到 :agent-model，所有 Runtime、Subagent、Breeno、Meeting 和 DirectMedia 调用改为共用模型输出类型。当前合并批次 `currentAffectedFinal.txt` 的模块/应用测试、架构门禁、运行类门禁、编译和 schema 对照均通过。一次同时运行的宽 UI 回归有既有 `MemoryVectorAndBreenoUiTest.memoryHomeDisplaysVectorIndexCardSkillEvolutionLabelAndLocalModelsShortcut` 失败，失败点是本轮开始前已存在的 Memory UI 工作差异，本轮没有修改该页面，也未将其作为模型域验收证据。
- 第一组的明确剩余边界：AgentModelClient.complete/completeSuspend 仍在 app，包含 ProviderClientFactory、Prefs/ProviderRepository 结果配置、AgentToolCatalog、AgentBoundaryStore、lazy discovery、能力/权限交集、插件 hooks、最终 outbox/事件归档和 AgentLoop 的审批/运行控制适配。AgentLoop 仍承载 RuntimeInvocationScope、RunDataBoundary、WorkflowPolicy、OnDeviceToolBoundary、Steering 和实际 ToolExecutor 组合。后续应先为这些入口定义 model-run host port，再迁真实调用编排，不能只搬 façade 或把 app 回调原样换名。

### 第一组 · 剩余调用链与下一步边界

| 现有入口 | 仍在 app 的真实职责 | 可迁到模型/运行域的单元 | 必须由 app/宿主提供 |
| --- | --- | --- | --- |
| `AgentModelClient.completeSuspend` | 历史隐私投影、供应商选择、运行配置、工具目录初始装配、PolicyEngine/能力过滤、插件 prepare/tools、Provider 请求发布、AgentLoop 创建与最终 outbox 结果 | 请求生命周期状态机、模型回合重试、工具批次继续条件、成功/失败结果数据合同 | Android Prefs、ProviderClientFactory、RunController、审批/能力门禁、工具执行器、数据边界、事件/检查点/归档 |
| `AgentLoop.requestTurn` | 当前回合目录和 lazy discovery、workflow 可见性、OnDeviceToolBoundary、模型请求回调、ProviderEvent→AgentEvent、拒答恢复 | 回合请求前后状态、上下文压缩触发、拒答/输出限制判定、模型请求重试合同 | 实际 provider、事件映射、RunController 取消/暂停、权限和当前工具 schema |
| `AgentLoop.executeTool` | RuntimeInvocationScope、工具门禁、能力否决、lazy catalog 执行、敏感/来源记录和工具执行 | 已授权调用结果转换、回执状态和重复检测 | PolicyEngine、工具执行、RunDataBoundary、插件/连接器资源生命周期 |
| `AgentModelClient.ModelConfig` | 已保留兼容序列化、认证和平台设置 | 无需再复制模型。仅通过 PromptModel、ModelConfigurationInput 等窄合同向模型模块提供读取面 | Prefs/ProviderRepository 写入、凭据清理和 OAuth 规则 |

下一小步应从 `AgentLoop.requestTurn` 的“模型请求 + 失败分类 + 重试 + 回合观察”切入，先定义不包含凭据与 Android 类的 `ModelTurnHost`。工具授权和执行仍留在 app，模型模块只接收已经装配的 provider/tool port。验收要求同一输入下事件顺序、取消、拒答恢复、输出截断和上下文快照一致，再考虑迁 `executeTool` 的结果状态部分。未满足前不进入会话/存储第二大域。
- 只读监督复核结论已合并。监督未发现新权限扩大、应用身份改变、反向 UI 依赖或 schema 变化。确认 `PromptTemplateStore` 仍直接使用 SharedPreferences，`PromptImportGateway` 接收 ContentResolver，这两项属于 Android 持久化/入口适配边界，当前通过 app 提供的调用方式使用，但还不是纯 JVM port。监督还确认提示词编辑 UI 的新增页签/编排文件在本轮开始前已有未提交或未跟踪工作，本轮没有做视觉验收。
- 当前第一组最终证据的工作区状态保持未提交和未发布，未执行 Git 状态变更命令、提交、推送、打包发布或设备安装。

### 第一组 · 模型重试决策 Host port · 部分通过

- `ModelRequestRetry` 的重试算法现在使用明确的 suspend 契约。模型模块负责 transport failure 分类、空 relay response、输出后禁止重放、Anthropic 自适应思考、重试上限、Retry-After 上限和 discard reasoning。app `AgentModelRetry` 保留为 Host 适配，负责 ProviderRequest 复制、真实 provider.completeSuspend、RunController 取消/总重试预算、RequestAttemptLog 和 AgentEvent 映射。
- 这是第一组剩余编排拆分的第一步，避免将重试规则留在 app 门面。`:agent-model` 的 ModelRequestRetryTest、app RelayCompatibilityTest、AgentModelClientLoopTest、上下文恢复和预算回归均通过。若后续迁 ProviderRequest/AgentProviderClient，当前 Host 适配可继续收窄。
- AgentLoop 中 `stat_file` 回执判定也开始收口。`ModelFileProgressEvidence` 进入 :agent-model，负责只对成功、含路径/版本和稳定参数摘要的文件回执产生进展证据。app Loop 只把模型证据映射为 `RunTurnContinuation.FileCheck`，循环终止/继续策略仍在运行域。新增 `ModelFileProgressEvidenceTest` 与 AgentModelClientLoop/ContextRecovery 回归均通过。
- AgentLoop 控制消息也开始收口。`ModelRunControlMessageBuilder` 在 :agent-model 生成 workflow 提示和 steering 用户消息，保留注入标记、operationId、补充序号和插件来源字段。app 仅读取 `AgentRunController.SteeringMessage` 并调用模型 builder，继续负责 workflowPolicy 更新、补充队列和 transcript 追加。`ModelFileProgressEvidence` 与控制消息回归后，AgentModelClientLoop、ContextRecovery、RuntimeWire 定向测试仍通过。
- `ModelToolRejection` 迁入 :agent-model，统一构造未公开工具、错误 stop reason 等拒绝回执，保留原错误码、消息和敏感工具标记。AgentLoop 仅负责启动/完成事件与结果收集。新增 `ModelToolRejectionTest`，并通过 AgentModelClientLoop、ContextRecovery 回归。
- 工具目录装配又收口一层。`ModelToolCatalogBuilder` 进入 :agent-model，负责工具 schema 的固定顺序、terminal/browser/memory/cloud/skill 等开关和 capability project 入口；app `AgentToolCatalog` 只提供各领域 catalog 的 append 回调及真实 `AgentToolCapabilities` 投影。新增 `ModelToolCatalogBuilderTest`，与原 `AgentToolCatalogTest` 通过。工具 schema 内容、权限投影和执行入口没有改变。
- `ChatHistoryPrivacy` 的本地/云端历史投影与 journal 恢复算法进入 :agent-model 的 `ModelChatHistoryPrivacy`。app 只提供旧格式用户消息的 legacy 本地限制判定。保留 runId/messageId 关联、云端过滤、端侧标记及压缩快照恢复语义。新增 `ModelChatHistoryPrivacyTest`，与 AgentModelClientLoop、ContextRecovery、AutomaticTitleGenerator 回归通过。

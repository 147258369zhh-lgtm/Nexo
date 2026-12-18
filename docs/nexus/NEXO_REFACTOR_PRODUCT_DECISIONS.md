# Nexo 重构中的产品待决事项

这里记录拆分模块时发现、需要用户决定的功能含义、交互或兼容性取舍。各条以决定和当前状态为准。已确认且有明确正确行为的缺陷和资源泄漏，在对应模块修复并留回归证据。技术优化可由测试或测量判断时，单独跟踪验证结果。

原始定位对应发现时的工作树，修复段链接对应当前源码。迁移后可按类名、函数名和查询条件搜索，更新位置时保留原始发现日期。用户决定后记录选择、日期和理由，完成实现与验证后再关闭。

| 编号 | 业务模块 | 需要决定的问题 | 建议 | 状态 |
| --- | --- | --- | --- | --- |
| MET-001 | 运行统计 | 选了历史时段，硬件汇总应包含哪些样本？ | 汇总覆盖筛选范围内仍保留的全部匹配样本，明细只显示最近 4 条 | 已修复，项目回归通过，未真机验证 |
| MET-002 | 运行统计 | 同一次运行调用多个模型时，选中一个模型后看谁的性能？ | 历史样本按请求所属的模型和供应商筛选 | 已修复，项目回归通过，未真机验证 |

## MET-001　选择历史时段后，本地推理样本的统计范围

发现于 2026-12-17。已修复，项目回归通过，未真机验证。

**场景和影响**　假设上月有一条本地推理样本，本月又产生了 1,000 条。用户筛选上月，运行记录仍在，但这条样本可能不参与请求数、速度和首字耗时统计。没有实时运行状态时，整张硬件卡片可能隐藏。

**原始原因和位置（行号对应发现时快照）**

1. [AgentMetricsOverviewScreen.kt 第 191–197、558–564 行](../../app/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/AgentMetricsOverviewScreen.kt#L191) 的 `AgentMetricsScreen` 先读取全局最近 1,000 条，再按运行 ID 筛选。[同文件第 688–720 行](../../app/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/AgentMetricsOverviewScreen.kt#L688) 的 `projectMetricScreen` 根据日期、来源、状态、供应商和模型生成运行 ID 集合。
2. [RunMetricsActions.kt 第 60–64 行](../../app/src/main/kotlin/io/github/mangi/nexo/application/metrics/RunMetricsActions.kt#L60) 的 `localModelSamples` 经 [LocalModelMetricsStore.samples](../../app/src/main/kotlin/io/github/mangi/nexo/agent/runtime/LocalModelMetricsRepository.kt#L21) 传递上限。[LocalModelMetricsDao.kt 第 68–80 行](../../metrics-store/src/main/kotlin/io/github/mangi/nexo/agent/runtime/LocalModelMetricsDao.kt#L68) 的 `samplesFlow` 按完成时间倒序取样。
3. [LocalModelMetricsPersistence.kt 第 41–53、75 行](../../metrics-store/src/main/kotlin/io/github/mangi/nexo/agent/runtime/LocalModelMetricsPersistence.kt#L41) 的存储上限为 50,000 条。现有 `samplesForRuns` 只取前 500 个运行 ID，直接换用该方法仍可能漏算。
4. [LocalModelMetricsCard.kt 第 56–79、122–125、197–200 行](../../app/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/LocalModelMetricsCard.kt#L56) 的 `LocalModelHardwareMetricsCard` 用输入样本计算汇总，明细已有 `take(4)` 限制。

**证据**　用内存 SQLite 执行源码中的 `samplesFlow` 查询，再模拟页面按运行 ID 筛选。保留一条旧样本，分别插入 999、1,000、1,001 条更新的样本，旧样本命中数依次为 1、0、0。三次检查旧样本均在库内。只验证了查询和过滤逻辑，尚未在 Android 页面复现。

**选项**

- A　保留全局最近 1,000 条的规则。读取量固定，历史统计会随之后的使用发生变化。若要注明取样范围，另行确认文案。
- B　按当前筛选范围汇总库内仍保留的匹配样本，明细继续显示最近 4 条。建议选 B，历史统计更容易解释。实现时可在数据库汇总，避免每次将全部样本加载到页面。

**验收**　覆盖以上三组样本、超过 500 个运行 ID、跨日、未知时间、无匹配数据和已过保留上限的数据。核对计数、各指标有效样本的均值、最近明细与实时状态。确认新写入的范围外样本对旧时段的影响符合选定规则。

**决定及日期**　2026-12-17 用户选择 B，按缺陷修复。

**当前实现**　[MetricScreenProjection.kt 第 40 行](../../ui-metrics/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/MetricScreenProjection.kt#L40) 的 `projectMetricScreen` 以运行起始日、来源、状态和所选模型确定记录集合。[AgentMetricsOverviewScreen.kt 第 187 行](../../app/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/AgentMetricsOverviewScreen.kt#L187) 在筛选就绪且打开模型效能时订阅 [RunMetricsActions.kt 第 78 行](../../app/src/main/kotlin/io/github/mangi/nexo/application/metrics/RunMetricsActions.kt#L78) 的 `hardwareHistory`。切换条件重新创建订阅，避免沿用前一条件的历史值。[LocalModelMetricsPersistence.kt 第 62 行](../../metrics-store/src/main/kotlin/io/github/mangi/nexo/agent/runtime/LocalModelMetricsPersistence.kt#L62) 的 `batches` 去重后每组 500 个 ID，全组参与，详情与导出共用的 `samplesForRuns` 也取消截断。[LocalModelMetricsDao.kt 第 114 行](../../metrics-store/src/main/kotlin/io/github/mangi/nexo/agent/runtime/LocalModelMetricsDao.kt#L114) 的 `hardwareFlow` 在 SQLite 取得各指标的有效值总和、有效数和最近 4 条。[HardwareHistory.kt 第 50 行](../../metrics-store/src/main/kotlin/io/github/mangi/nexo/agent/runtime/HardwareHistory.kt#L50) 的 `hardwareHistoryFromRows` 按各自有效数合并，保留全局最近 4 条，[LocalModelMetricsCard.kt 第 43 行](../../app/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/LocalModelMetricsCard.kt#L43) 单独接收实时状态。历史取值范围仍受原有运行记录和 50,000 条本地样本的保留规则约束。

**验证**　[HardwareHistoryTest.kt 第 40 行](../../metrics-store/src/test/kotlin/io/github/mangi/nexo/agent/runtime/HardwareHistoryTest.kt#L40) 的 Room 原生 SQLite 用例在原查询上得到 1、0、0，修复后三组均为 1。另验 1,101 个唯一 ID 与重复项、空集、分批有效均值、最近四条、满 50,000 后再写一条只淘汰最旧项。[MetricScreenProjectionTest.kt 第 14 行](../../ui-metrics/src/test/kotlin/io/github/mangi/nexo/ui/screens/metrics/MetricScreenProjectionTest.kt#L14) 核对跨午夜、未知起始时间和无效日期。[RuntimeUi1603PresentationTest.kt 第 105 行](../../app/src/test/kotlin/io/github/mangi/nexo/ui/RuntimeUi1603PresentationTest.kt#L105) 核对空历史下仍显示实时速度和首字耗时。硬件卡同输入明暗渲染与原版一致。

## MET-002　同一次运行中多个模型的历史性能归属

发现于 2026-12-17。已修复，项目回归通过，未真机验证。

**场景和影响**　一次任务先用模型 A，再用模型 B。用户只选 A 时，模型请求明细会筛掉 B，本地硬件汇总却可能仍含 B 的样本。两个区域的速度和请求次数可能难以对照。

**原始原因和位置（行号对应发现时快照）**

- [AgentMetricsOverviewScreen.kt 第 158–171 行](../../app/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/AgentMetricsOverviewScreen.kt#L158) 的 `modelRequestStatistics` 同时判断运行 ID、供应商和模型。[第 195–197 行](../../app/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/AgentMetricsOverviewScreen.kt#L195) 的 `filteredLocalSamples` 在筛选就绪后只判断运行 ID。
- [LocalModelMetricsPersistence.kt 第 14–19、117–125 行](../../metrics-store/src/main/kotlin/io/github/mangi/nexo/agent/runtime/LocalModelMetricsPersistence.kt#L14) 的 `LocalModelMetricSample` 保留 `providerId` 和 `metrics.modelId`。需要核对本地引擎写入的模型标识与页面模型标识是否一致。
- [现已迁入 MetricScreenProjectionTest.kt](../../ui-metrics/src/test/kotlin/io/github/mangi/nexo/ui/screens/metrics/MetricScreenProjectionTest.kt#L30) 的 `providerProjectionUsesItsLedgerWithoutLeakingAnotherProvidersUsage` 已覆盖同一运行的不同供应商用量，未验证这张硬件卡片。

**证据**　用内存 SQLite 构造同一运行下两条不同供应商和模型的样本。模拟按运行 ID 筛选会保留两条，追加供应商和模型条件后仅保留目标样本。尚未验证生产数据里模型标识的对应关系及真机显示。

**选项**

- A　显示命中该模型的整次运行的硬件表现。适合排查整个任务，需明确与请求明细的范围差异。
- B　历史汇总和明细只统计符合筛选条件的请求。建议选 B，便于比较模型性能。实时监测继续独立处理。

**验收**　覆盖同一次运行中同供应商不同模型、不同供应商同名模型、只选供应商、清空筛选和旧样本缺少标识的情况。分别检查历史计数、平均值、最近明细和实时监测。

**决定及日期**　2026-12-17 用户选择 B，按缺陷修复。

**当前实现**　[LocalModelMetricsPersistence.kt 第 79 行](../../metrics-store/src/main/kotlin/io/github/mangi/nexo/agent/runtime/LocalModelMetricsPersistence.kt#L79) 的 `recordSnapshot` 使用作用域内的 recordId 写入 runId，保存 requestId、请求 providerId 和引擎 modelId。[LocalModelMetricsDao.kt 第 89 行](../../metrics-store/src/main/kotlin/io/github/mangi/nexo/agent/runtime/LocalModelMetricsDao.kt#L89) 用记录和请求双键关联请求账本，优先采用账本供应商和模型，缺少值时回退到样本自身标识。不从同次运行的其他模型猜测归属。[AgentMetricsOverviewScreen.kt 第 152 行](../../app/src/main/kotlin/io/github/mangi/nexo/ui/screens/metrics/AgentMetricsOverviewScreen.kt#L152) 的请求统计与硬件查询接收同一组 ID、供应商和模型筛选值。汇总与最近列表在同一条查询中共享匹配集。无筛选时保留旧样本。

**验证**　[HardwareHistoryTest.kt 第 58 行](../../metrics-store/src/test/kotlin/io/github/mangi/nexo/agent/runtime/HardwareHistoryTest.kt#L58) 的原行为选 A 返回 legacy、C、B、A，修复后只返回 A。覆盖同供应商多个模型、跨供应商同名模型、只选供应商、无标识旧样本与清空筛选。[RunMetricsFlowTest.kt 第 120 行](../../metrics-store/src/test/kotlin/io/github/mangi/nexo/agent/runtime/RunMetricsFlowTest.kt#L120) 覆盖引擎 ID 与请求 ID 不同、runId 与 recordId 不同。[AgentRunMetricsStoreTest.kt 第 388 行](../../app/src/test/kotlin/io/github/mangi/nexo/agent/runtime/AgentRunMetricsStoreTest.kt#L388) 经真实队列写入两种模型，核对筛选、复位、跨日、预算、汇率与冻结价格。Robolectric 验证了空历史下的实时监测，尚未在物理设备或真实本地引擎上复测。

## RUN-001　计划审阅、暂停和完成证据的验收口径

**2026-12-17 用户决定，项目侧已验证。** 按现行产品规则验收，修正旧测试的调用顺序与前提，保留审批、拒绝、暂停恢复和完成证据约束。未修改操作审批策略、权限模式、存储格式或界面。

- 在隔离副本恢复此次 Agent 迁移前的 app 工作流、调用点和测试，前后各跑相同 58 项，均有 21 项失败，按用例名、异常类型及对应失败源码语句比对一致。证据在 `F:\NEXO\_safety\run-domain-20261217-0334` 的 baseline、combined-after、compare.txt 和 combined.txt。未覆盖真机。
- 本次独立笔记测试已迁到 core-store。现存 8 组 49 项再次复现同名同类型的 21 项失败。表中用例均保留并已逐名核对通过。
- 阶段与审批分别见 [WorkflowRunPolicy.isPlanReviewStage](../../app/src/main/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicy.kt#L119)、[WorkflowRunPolicy.allows](../../app/src/main/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicy.kt#L207)、[WorkflowToolExecutor.executeOwned](../../app/src/main/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowToolExecutor.kt#L54)。正常暂停保留进度，无法确认操作结果时仍由 [WorkflowRunPolicy.incompleteOutcome](../../app/src/main/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicy.kt#L293) 报告恢复错误。
- 清单与证据见 [WorkflowChecklist.apply](../../agent-run/src/main/kotlin/io/github/zhh_lgtm/nexo/run/workflow/WorkflowChecklist.kt#L39)、[WorkflowChecklist.checkRevision](../../agent-run/src/main/kotlin/io/github/zhh_lgtm/nexo/run/workflow/WorkflowChecklist.kt#L168)、[WorkflowEvidence.completion](../../agent-run/src/main/kotlin/io/github/zhh_lgtm/nexo/run/workflow/WorkflowEvidence.kt#L62)。修复已指定旧版本仍覆盖、缺失回执仍标记写入完成、无效回执回退到其他版本等问题。没有显式版本的普通清单继续可用。
- 收尾见 [GoalPlanNotepadStore.goalManage](../../app/src/main/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStore.kt#L158)、[GoalPlanNotepadStore.completeGoalDirectly](../../app/src/main/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStore.kt#L449)、[GoalPlanNotepadStore.pauseGoalDirectly](../../app/src/main/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStore.kt#L473) 和 [WorkflowCoordinator.finishGoal](../../app/src/main/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowCoordinator.kt#L277)。补测确认旧运行和暂停后的迟到回复不能结案，核验中的目标必须有本轮证据，正常纯文字目标仍可完成。

| 原失败用例，链接到当前测试 | 核对结论与修复 |
| --- | --- |
| [checklistCommitPrecedesDependentsAndEffectDispatch](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStoreTest.kt#L94) | 审阅期间只读，获批后按依赖推进。写步骤完成时核对已持久化的回执。 |
| [checklistConflictsReturnARecoverableRevisionAndRepeatedRunningIsANoOp](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStoreTest.kt#L338) | 提供旧版本时返回当前版本与重试提示。相同运行状态重复提交不增版。 |
| [effectStepAfterRecoveredAnswerIsVerifyOnlyEvenWithoutAMatchingOldCall](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStoreTest.kt#L129) | 恢复用户回答不等于写入成功。只读核对后凭本步成功回执完成。 |
| [independentProgressMergesButSameStepConflictAndUnverifiedWritesAreRejected](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStoreTest.kt#L320) | 仅合并同一运行中可证明未变化的独立步骤。拒绝同一步旧版本和缺证写入。 |
| [interruptedGoalIsAdoptedByRevisionAndNeverReplaysItsWrite](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStoreTest.kt#L358) | 中断写入接管前不得替换。接管后保留已完成步骤，只读核实未确认操作。 |
| [ownerRevisedGoalCompletesOnlyAfterNewPlanAndFreshVerification](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/GoalPlanNotepadStoreTest.kt#L151) | 修改目标后清除旧计划，拒绝旧版本凭据。新版本进入核验并取得新回执后才能结案。 |
| [chatAutoEscalationRevertsOnFailureAndSupportsStatusAndAdoptContinuation](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/PlanGoalAutoEscalationAuditTest.kt#L220) | 聊天清单不切换模式。目标创建失败回到聊天，接管清单核对版本与所属运行。 |
| [lazyCatalogInPlanModeExposesResearchBeforeAndDuringReadStepsWithoutGrantingWrites](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/PlanGoalAutoEscalationAuditTest.kt#L328) | 使用与运行入口一致的审阅参数。起草前后只读工具可用，委托保持只读。 |
| [stageDenialReasonGivesActionablePlanGuidance](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/PlanGoalAutoEscalationAuditTest.kt#L400) | 只读阶段拒绝写工具并提示等待确认，避免误入操作审批后等待超时。 |
| [disabledOrSimpleOrReviewOnlyNeverEscalates](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowAutoEscalationTest.kt#L46) | 关闭自动升级只约束模式切换。普通聊天可维护清单，简单及只读模式不能升级。 |
| [approvedScopeUnlocksPlanWithoutRunningRitual](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L99) | 展示草案不会解锁写入。显式授予本轮执行后才进入执行期，下一轮重新审阅。 |
| [blockedStepDoesNotFinishAPlanWithIndependentWorkRemaining](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L72) | 按依赖区分仍有可做步骤与等待状态，受阻不自动转成运行错误。 |
| [evidenceBelongsToTheRunningStepAndCannotSurviveARetry](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L123) | 步骤前的回执不能绑定到后续步骤，未知结果不算证据，重试清除旧回执。 |
| [existingGoalCannotBeStartedOrVerifiedWithoutCurrentRunDecision](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L138) | 区分阶段许可与实际所有权。子任务不得发起状态变更，目标变版后不能沿用所有权。 |
| [goalBeforeStepAndRecoveredWriteHaveReadOnlyBoundaries](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L159) | 恢复的写入只可核实，禁止写入及跳过核验。完成核实后才恢复执行。 |
| [goalCompletionRequiresDistinctVerifiedReceiptsFromItsOwnRevision](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L178) | 核验只接受当前目标版本的不同成功回执，拒绝旧阶段、重复和无效引用。 |
| [naturalRepliesContinueUnfinishedWorkButRepeatedNonProgressStops](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L200) | 继续提示由协调器负责。无新进展时不继续催促，未知结果不算进展。 |
| [researchBeforeDraftExposesReadsWithoutUnlockingWrites](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L29) | 允许展示调研正文，起草前后保持审阅只读，不隐藏正常回答。 |
| [reviewLockAppliesInOrdinaryChatAndSurvivesAutomaticPlanning](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L217) | 只读聊天不自动转计划或目标模式。显式计划模式默认先审阅。 |
| [suspendedGoalCanBeReportedButIsNotSuccessful](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowRunPolicyTest.kt#L85) | 预算暂停保留可报告、非终态的进度，不伪造运行错误或成功状态。 |
| [autoGoalFromOrdinaryChatStartsThroughApprovalAndVerifiesWithoutManualReceiptIds](../../app/src/test/kotlin/io/github/mangi/nexo/agent/workflow/WorkflowToolExecutorTest.kt#L61) | 旧版工作流在 start_running 发起真实本地审批，清单保存不触发。完成前要求核验，自动匹配本轮回执。 |

另核对相邻测试 3 组 18 项，其中 4 项旧前提在改生产代码之前已失败。改用真实目标启动批准、审批收件箱恢复、工具目录和步骤状态参数验证。首批收尾 4 项原来 3 项失败。随后再现接管后旧运行仍能更新目标，更新、暂停与完成现在核对指定的目标 ID、版本和已绑定运行归属。5 项收尾测试修复后全过。模块独立覆盖版本合并、重试、回执隔离和中断核验。

**验证证据**　`F:\NEXO\_safety\workflow-rules-domain-20261217-0745` 保留 before、red、extended、late-before、late-after、domain-check.txt、validated.txt、passed、stale-before、stale-after.txt、final-gate.txt 和 final-app。agent-run 106、agent-approval 23、application-api 39、app 12 组 74 项共 242 项通过。架构、重复类、app 编译及 22 份 schema 对照通过。使用 JVM 与 Robolectric，未覆盖物理设备、实际进程死亡或系统审批窗口。

## 后续条目

沿用模块编号，记录发现日期、状态、用户操作、现有行为和影响、源码路径与符号及行号、证据和未验证范围、可选方案与取舍、推荐理由、验收场景、用户决定及日期、实现和验证记录。已决定的条目保留，方便查询当时的依据。

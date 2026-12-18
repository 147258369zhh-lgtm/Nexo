---
name: nexo-doctor
description: Nexo built-in self-diagnostic skill. Use when the user asks to diagnose why Nexo failed, why a model request retried/stalled, why a gateway account or check-in errored, why a tool or Linux command is unavailable, or wants a full runtime health report.
---

# Nexo Doctor（运行态自检诊断技能）

当用户报告「任务失败」「模型重试卡死」「网关签到/路由异常」「工具无法调用」「Linux 环境异常」或要求全面体检时，按以下**只读优先、证据驱动**的顺序执行排查，输出结构化诊断报告与可执行修复建议。

## 诊断流程

用户主动提供「设置 → 关于 → 运行日志」导出的报告时，按 UTC 时间与报告内的运行序号关联进程退出、模型请求、工具结束和审批事件。报告只覆盖最近 24 小时的部分记录，缺失事件不能证明没有发生过。区分系统报告的退出原因和推测原因，不要求用户发送账号凭据、私密对话或完整数据库。

1. **检查应用与模型配置状态**
   - 优先使用 `nexo_control` 只读查询当前配置、活跃服务商、模型池、审批模式、工具边界开关与资源配额。
   - 若涉及内置 Magpie 网关（WorkBuddy 国内/国际、Qoder、Trae、CodeBuddy、ZCode 等），核对已登录账号数量、冷却状态、路由标签与配额。

2. **排查提示词注入与协议兼容冲突**
   - 检查是否启用了与当前模型不兼容的选项：
     - 思考模型（Thinking / Reasoning）开启了 `NATIVE_STRICT` 原生 Prefill 但未开启 `killReasoning` 或 `AUTO_DEGRADE`。
     - 模板块中混入残留控制 Token（`<|im_start|>`、`<|system|>` 等）。
     - 场景块关键词过于宽泛导致无关轮次被注入，拖慢或干扰工具调用。
     - 存在语法无效的正则规则。

3. **排查运行时错误与环境健康**
   - 若涉及终端/脚本/媒体任务，检查 Linux 容器就绪度、可用磁盘空间、`ffmpeg`/`python3`/`node` 等命令是否存在。
   - 若涉及浏览器登录/OAuth 问题，区分外置浏览器（Custom Tabs）与内置 WebView 限制，检查网络代理与 Cookie 隔离。
   - 若涉及模型连续重试失败，区分：网络超时/断流、上游 400（如 `thinking_signature_invalid` / 11159）、上下文超限（`CONTEXT_OVERFLOW`）、或空响应/配额耗尽。

4. **输出结构化体检报告**
   - 按 **✅ 正常项 / ⚠️ 风险警告 / ❌ 阻断故障** 分组呈现。
   - 每一项故障必须附带**实测证据**和**一步修复路径**（可直接使用 `nexo_control` 协助用户定位对应设置页或修复配置，修改前遵守审批红线）。
   - 严禁凭猜测编造未验证的状态；无法读取的私有目录或受限权限需如实说明。

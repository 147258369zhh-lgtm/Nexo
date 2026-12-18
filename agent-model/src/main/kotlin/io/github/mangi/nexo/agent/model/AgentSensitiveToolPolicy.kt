package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.approval.DataSensitivityClassifier

/**
 * 标记原始参数或结果不得进入持久会话的工具：
 * - 统一委托给 §1.4 [DataSensitivityClassifier] 定义的高敏只读工具；
 * - 以及承载原始文档、截屏 OCR 或私有文件引用的云端文档与媒体工具（[AgentCloudToolCatalog.names]），
 *   避免原始正文与私有引用写入持久会话（RL4 外发边界仍由 [DataSensitivityClassifier] 独立裁决）。
 */
object AgentSensitiveToolPolicy {
    fun isSensitive(toolName: String): Boolean =
        DataSensitivityClassifier.isPrivateReadOnly(toolName) ||
            toolName.trim().lowercase() in AgentCloudToolCatalog.names

    fun isSensitive(toolName: String, argumentsJson: String): Boolean =
        DataSensitivityClassifier.isPrivateReadOnly(toolName, argumentsJson) ||
            toolName.trim().lowercase() in AgentCloudToolCatalog.names
}

package io.github.mangi.nexo.data.db

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Ignore
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "model_providers")
data class ProviderEntity @Ignore constructor(
    @PrimaryKey val id: String,
    val type: String,
    val name: String,
    @ColumnInfo(name = "base_url") val baseUrl: String,
    @kotlinx.serialization.Transient
    @ColumnInfo(name = "api_key_ciphertext") val apiKeyCiphertext: String = "",
    @ColumnInfo(name = "is_enabled") val isEnabled: Boolean,
    @ColumnInfo(name = "is_built_in") val isBuiltIn: Boolean,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "system_prompt") val systemPrompt: String?,
    @ColumnInfo(name = "custom_headers_json") val customHeadersJson: String,
    @ColumnInfo(name = "custom_body_json") val customBodyJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "endpoint_mode") val endpointMode: String,
    @ColumnInfo(name = "hosted_web_search_enabled", defaultValue = "0")
    val hostedWebSearchEnabled: Boolean,
    @ColumnInfo(name = "anthropic_version") val anthropicVersion: String,
    @ColumnInfo(name = "auth_mode", defaultValue = "'api_key'")
    val authMode: String = "api_key",
    @ColumnInfo(name = "allow_insecure_http", defaultValue = "0")
    val allowInsecureHttp: Boolean = false,
    @Ignore val apiKey: String = "",
) {
    constructor(
        id: String, type: String, name: String, baseUrl: String, apiKeyCiphertext: String,
        isEnabled: Boolean, isBuiltIn: Boolean, sortOrder: Int, systemPrompt: String?,
        customHeadersJson: String, customBodyJson: String, createdAt: Long, endpointMode: String,
        hostedWebSearchEnabled: Boolean, anthropicVersion: String, authMode: String, allowInsecureHttp: Boolean = false,
    ) : this(
        id, type, name, baseUrl, apiKeyCiphertext, isEnabled, isBuiltIn, sortOrder, systemPrompt,
        customHeadersJson, customBodyJson, createdAt, endpointMode, hostedWebSearchEnabled,
        anthropicVersion, authMode, allowInsecureHttp, apiKey = "",
    )
}

@Serializable
@Entity(
    tableName = "provider_models",
    foreignKeys = [
        ForeignKey(
            entity = ProviderEntity::class,
            parentColumns = ["id"],
            childColumns = ["provider_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("provider_id"),
        Index(value = ["provider_id", "sort_order"]),
        Index(value = ["provider_id", "is_enabled", "sort_order"]),
        Index(value = ["provider_id", "model_id"]),
    ],
)
data class ProviderModelEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "provider_id") val providerId: String,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "is_enabled") val isEnabled: Boolean,
    @ColumnInfo(name = "is_built_in") val isBuiltIn: Boolean,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "owned_by") val ownedBy: String?,
    @ColumnInfo(name = "context_window") val contextWindow: Int?,
    @ColumnInfo(name = "context_window_override") val contextWindowOverride: Int?,
    @ColumnInfo(name = "input_modalities_json") val inputModalitiesJson: String,
    @ColumnInfo(name = "output_modalities_json") val outputModalitiesJson: String,
    @ColumnInfo(name = "attachment") val attachment: Boolean?,
    @ColumnInfo(name = "tool_call") val toolCall: Boolean?,
    @ColumnInfo(name = "try_unknown_capabilities", defaultValue = "0") val tryUnknownCapabilities: Boolean = false,
    @ColumnInfo(name = "reasoning") val reasoning: Boolean?,
    @ColumnInfo(name = "reasoning_capabilities_json", defaultValue = "'null'")
    val reasoningCapabilitiesJson: String = "null",
    @ColumnInfo(name = "reasoning_override") val reasoningOverride: Boolean?,
    @ColumnInfo(name = "reasoning_capabilities_override_json", defaultValue = "'null'")
    val reasoningCapabilitiesOverrideJson: String = "null",
    @ColumnInfo(name = "structured_output") val structuredOutput: Boolean?,
    @ColumnInfo(name = "supports_temperature") val supportsTemperature: Boolean?,
    @ColumnInfo(name = "custom_headers_json") val customHeadersJson: String,
    @ColumnInfo(name = "custom_body_json") val customBodyJson: String,
    val source: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "supports_image_editing") val supportsImageEditing: Boolean? = null,
    @ColumnInfo(name = "upstream_provider_name") val upstreamProviderName: String? = null,
    @ColumnInfo(name = "upstream_account_count") val upstreamAccountCount: Int? = null,
    @ColumnInfo(name = "upstream_account_pins_json", defaultValue = "'[]'")
    val upstreamAccountPinsJson: String = "[]",
)

data class ProviderWithModels(
    @Embedded val provider: ProviderEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "provider_id",
    )
    val models: List<ProviderModelEntity>,
)


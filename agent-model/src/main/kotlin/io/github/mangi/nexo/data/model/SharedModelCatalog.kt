package io.github.mangi.nexo.data.model

/** Catalog capabilities and (when requested) explicitly labeled runtime assumptions. */
enum class CatalogCapability(val label: String) {
    TEXT("文本"), TOOLS("工具调用"), VISION("看图"), IMAGE_GENERATION("生图"),
    ASR("语音识别"), TTS("语音合成"), MUSIC("音乐生成"), VIDEO("视频生成"), TOOLS_AUTO_TRY("工具调用：自动尝试"),
}

fun catalogCapabilities(
    input: List<String>, output: List<String>, text: Boolean,
    tools: Boolean = false, vision: Boolean = false, imageGeneration: Boolean = false,
): List<CatalogCapability> = buildList {
    if (text) add(CatalogCapability.TEXT)
    if (tools) add(CatalogCapability.TOOLS)
    if (vision || input.any { it.equals("image", true) }) add(CatalogCapability.VISION)
    if (imageGeneration || output.any { it.equals("image", true) }) add(CatalogCapability.IMAGE_GENERATION)
    if (input.any { it.equals("audio", true) } && output.any { it.equals("text", true) }) add(CatalogCapability.ASR)
    if (input.any { it.equals("text", true) } && output.any { it.equals("audio", true) }) add(CatalogCapability.TTS)
    if (output.any { it.equals("music", true) }) add(CatalogCapability.MUSIC)
    if (output.any { it.equals("video", true) }) add(CatalogCapability.VIDEO)
}

fun Model.catalogCapabilities(): List<CatalogCapability> = catalogCapabilities(includeAutoTryTools = false)

fun Model.catalogCapabilities(includeAutoTryTools: Boolean): List<CatalogCapability> = buildList {
    addAll(catalogCapabilities(
        input = inputModalities,
        output = outputModalities,
        text = catalogAcceptsChat(),
        tools = toolMode == ModelToolMode.SUPPORTED,
        vision = attachment == true,
        imageGeneration = modelId.isDedicatedOpenAiImageModel(),
    ).filterNot { it == CatalogCapability.VISION && attachment == false })
    val declaredKind = when (DedicatedMediaKind.fromId(modelId)) {
        DedicatedMediaKind.TRANSCRIPTION -> CatalogCapability.ASR
        DedicatedMediaKind.SPEECH -> CatalogCapability.TTS
        DedicatedMediaKind.MUSIC -> CatalogCapability.MUSIC
        DedicatedMediaKind.VIDEO -> CatalogCapability.VIDEO
        null -> null
    }
    if (declaredKind != null && declaredKind !in this) add(declaredKind)
    if (includeAutoTryTools && toolMode == ModelToolMode.AUTO_TRY) add(CatalogCapability.TOOLS_AUTO_TRY)
}

fun Model.catalogAcceptsChat(): Boolean = isChatModel() &&
    (inputModalities.isEmpty() || inputModalities.any { it.equals(Model.TEXT_MODALITY, true) })

fun ProviderSetting.chatSelectionIssue(model: Model): String? = when {
    !isEnabled -> "服务商已停用"
    !model.isEnabled -> "模型已停用"
    authMode != ProviderAuthModes.API_KEY && !ProviderAuthModes.isOAuth(authMode) -> "不支持的连接方式"
    !hasUsableConnection() -> "连接未配置"
    !isMagpieModelCompatible(model) -> "此模型的自定义请求头或请求体不受内置网关支持"
    !model.catalogAcceptsChat() -> "此处需要支持文本对话的模型"
    else -> null
}

fun ProviderSetting.modelCatalogSource(model: Model): String =
    if (model.source == ModelSource.LOCAL || ProviderEndpoint.isLocalOrPrivate(baseUrl)) "本地 / 局域网" else "在线"
